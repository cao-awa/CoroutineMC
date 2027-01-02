package com.github.kusa233.coroutinemc.mixin.level;

import com.github.kusa233.coroutinemc.tick.TickScheduler;
import net.minecraft.core.BlockPos;
import net.minecraft.world.TickRateManager;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.entity.TickingBlockEntity;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.material.FluidState;
import net.minecraft.util.RandomSource;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;

import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;

/**
 * Parallelizes the block entity tick loop ({@code Level.tickBlockEntities}).
 *
 * The vanilla loop is replicated exactly (pending-ticker flush, runsNormally
 * gate, iterator removal, shouldTickBlocksAt check) with one difference: the
 * surviving tickers are split into cost-balanced coroutine groups (chunks are
 * atomic work units) and ticked concurrently, the server thread joining all
 * groups before the phase ends. Client levels keep the vanilla loop.
 */
@Mixin(Level.class)
public abstract class LevelMixin {

    @Shadow
    @Final
    protected List<TickingBlockEntity> blockEntityTickers;

    @Shadow
    @Final
    private List<TickingBlockEntity> pendingBlockEntityTickers;

    @Shadow
    private boolean tickingBlockEntities;

    @Shadow
    public abstract TickRateManager tickRateManager();

    @Shadow
    public abstract boolean shouldTickBlocksAt(BlockPos pos);

    /**
     * The level's own RandomSource is guarded by ThreadingDetector (weather
     * and spawning roll it on the server thread every tick), so a worker
     * rolling it races the guard and crashes. Workers ticking entities in
     * coroutine groups get a private, per-thread stream instead.
     *
     * The DRAIN context (server thread, outside any level tick) also must
     * not receive the guarded source: code there captures it into long-lived
     * structures (AcquirePoi's JitteredLinearRetry stores ServerLevel's
     * random inside a villager's brain) that later roll it on a WORKER — a
     * cross-thread use C2ME's async catcher reports. A plain source seeded
     * ad hoc is handed out there instead.
     */
    @Inject(method = "getRandom()Lnet/minecraft/util/RandomSource;", at = @At("HEAD"), cancellable = true)
    private void coroutinemc$threadLocalRandom(CallbackInfoReturnable<RandomSource> cir) {
        if (((Level) (Object) this).isClientSide()) {
            return; // client levels keep the vanilla random
        }
        RandomSource workerRandom = TickScheduler.getWorkerRandom();
        if (workerRandom != null) {
            cir.setReturnValue(workerRandom);
            return;
        }
        RandomSource replayRandom = TickScheduler.getReplayRandom();
        if (replayRandom != null) {
            cir.setReturnValue(replayRandom);
        }
    }

    @Inject(method = "tickBlockEntities()V", at = @At("HEAD"), cancellable = true)
    private void coroutinemc$tickBlockEntities(CallbackInfo cir) {
        Level self = (Level) (Object) this;
        if (self.isClientSide() || !TickScheduler.getAsyncBlockEntities()) {
            return; // client levels & disabled config: vanilla loop, untouched
        }
        cir.cancel();
        this.tickingBlockEntities = true;
        try {
            if (!this.pendingBlockEntityTickers.isEmpty()) {
                this.blockEntityTickers.addAll(this.pendingBlockEntityTickers);
                this.pendingBlockEntityTickers.clear();
            }
            boolean runsNormally = this.tickRateManager().runsNormally();
            List<TickingBlockEntity> toTick = new ArrayList<>();
            // Sequential first pass: exactly vanilla's iterator removal pass.
            Iterator<TickingBlockEntity> iterator = this.blockEntityTickers.iterator();
            while (iterator.hasNext()) {
                TickingBlockEntity ticker = iterator.next();
                if (ticker.isRemoved()) {
                    iterator.remove();
                } else if (runsNormally && this.shouldTickBlocksAt(ticker.getPos())) {
                    toTick.add(ticker);
                }
            }
            // Stays true while groups run, so newly added tickers keep routing
            // to the pending list (vanilla's tickingBlockEntities semantics),
            // protected by the shared lock in coroutinemc$addBlockEntityTicker.
            TickScheduler.runGrouped(toTick, ticker -> ChunkPos.pack(ticker.getPos()), TickingBlockEntity::tick);
        } finally {
            this.tickingBlockEntities = false;
        }
    }

    /**
     * Block entities can be registered from worker threads while groups tick
     * concurrently; replicate vanilla routing under the shared lock then.
     */
    @Inject(
        method = "addBlockEntityTicker(Lnet/minecraft/world/level/block/entity/TickingBlockEntity;)V",
        at = @At("HEAD"),
        cancellable = true
    )
    private void coroutinemc$addBlockEntityTicker(TickingBlockEntity ticker, CallbackInfo cir) {
        if (!TickScheduler.getInGroupedTick()) {
            return;
        }
        cir.cancel();
        synchronized (TickScheduler.LOCK) {
            if (this.tickingBlockEntities) {
                this.pendingBlockEntityTickers.add(ticker);
            } else {
                this.blockEntityTickers.add(ticker);
            }
        }
    }

    /**
     * Chunk writes are main-thread-only (C2ME even throws "Async chunk
     * modification" on workers). Block changes triggered by worker entity
     * ticks (villagers farming, sheep eating grass) go through the phase-local
     * overlay FIRST — so every same-phase reader (getBlockState below) sees
     * the new state immediately — and are replayed onto the real chunks by
     * the phase-end drain on the server thread, in call order. Readers see
     * phase-consistent overlay state until the drain commits it: not vanilla
     * write-through, but no silent lost updates either.
     */
    @WrapMethod(method = "setBlock(Lnet/minecraft/core/BlockPos;Lnet/minecraft/world/level/block/state/BlockState;II)Z")
    private boolean coroutinemc$deferredSetBlock(BlockPos pos, BlockState state, int flags, int recursionDepth, Operation<Boolean> original) {
        if (!TickScheduler.isInGroupedTick() || TickScheduler.isServerTickThread()) {
            return original.call(pos, state, flags, recursionDepth);
        }
        // Vanilla returns false (and skips neighbour updates) when the new
        // state equals the current one — callers branch on that value
        // (villager farming, place blocks, /setblock). Lying "true" here
        // sends every caller down the success path. The overlay read already
        // unifies same-phase writes, so this comparison sees both earlier
        // writes this phase and the underlying chunk snapshot.
        if (state == ((Level) (Object) this).getBlockState(pos)) {
            return false;
        }
        // Callers routinely pass a REUSED MutableBlockPos (vanilla's random
        // tick / neighbour-update loops re-point one instance per step); the
        // deferred replay below runs at the phase-end drain, long after the
        // caller moved the pos on. Snapshot the position so the replay
        // targets the block that was actually written.
        Level self = (Level) (Object) this;
        BlockPos immutablePos = pos.immutable();
        TickScheduler.recordWorkerSetBlock(self, immutablePos, state);
        TickScheduler.deferMainThreadWork(() -> {
            // The replay must tell the truth too: a false here means vanilla
            // refused the write. Pass `self` explicitly because overlayLevel
            // is already cleared before the phase-end drain executes.
            if (!original.call(immutablePos, state, flags, recursionDepth)) {
                TickScheduler.warnOverlayWriteLost(self, immutablePos, state);
            }
        });
        return true;
    }

    @WrapMethod(method = "removeBlock(Lnet/minecraft/core/BlockPos;Z)Z")
    private boolean coroutinemc$deferredRemoveBlock(BlockPos pos, boolean includeFluids, Operation<Boolean> original) {
        if (!TickScheduler.isInGroupedTick() || TickScheduler.isServerTickThread()) {
            return original.call(pos, includeFluids);
        }
        // See coroutinemc$deferredSetBlock: the pos may be a REUSED
        // MutableBlockPos that the caller re-points before the phase-end
        // drain replays this — snapshot it.
        Level self = (Level) (Object) this;
        BlockPos immutablePos = pos.immutable();
        TickScheduler.recordWorkerRemoveBlock(self, immutablePos);
        TickScheduler.deferMainThreadWork(() -> original.call(immutablePos, includeFluids));
        return true;
    }

    /**
     * Worker-side getBlockState prefers the phase-local block overlay (the
     * writes deferred above) over the chunk snapshot, so a write made by one
     * worker is visible to every same-phase reader — the overlay is the
     * phase's linear view of pending block writes.
     */
    @Inject(method = "getBlockState(Lnet/minecraft/core/BlockPos;)Lnet/minecraft/world/level/block/state/BlockState;", at = @At("HEAD"), cancellable = true)
    private void coroutinemc$overlayGetBlockState(BlockPos pos, CallbackInfoReturnable<BlockState> cir) {
        if (!TickScheduler.isInGroupedTick() || TickScheduler.isServerTickThread()) {
            return;
        }
        BlockState overlay = TickScheduler.getWorkerOverlayBlockState((Level) (Object) this, pos);
        if (overlay != null) {
            cir.setReturnValue(overlay);
        }
    }

    /**
     * Workers must see the chunk's REAL block entities. Lithium's block
     * entity retrieval gate (block_entity_retrieval.LevelMixin) hard-returns
     * null for any non-main-thread caller on the server — its single-thread
     * assumption. With entity groups on workers that broke every
     * BE-dependent read silently: the moving-piston collision shape comes
     * from PistonMovingBlockEntity (progress-based); a null BE yields an
     * EMPTY shape, turning piston heads into phantoms that precision-timed
     * TNT machines depend on — the traced machine launched its TNT through
     * phantom heads, lost ~8 ticks of channel drift per cycle, and
     * detonated inside the lava instead of at the cobble. Routing the
     * worker's lookup straight to the chunk's own BE map (CHECK variant —
     * a worker must never CREATE a block entity) restores the data; the
     * phase launch provides the happens-before edge for every main-thread
     * BE-map write that ran before the phase (block events precede the
     * entity phase, BE ticks follow it).
     */
    @Inject(method = "getBlockEntity(Lnet/minecraft/core/BlockPos;)Lnet/minecraft/world/level/block/entity/BlockEntity;", at = @At("HEAD"), cancellable = true)
    private void coroutinemc$workerBlockEntity(BlockPos pos, CallbackInfoReturnable<BlockEntity> cir) {
        if (!TickScheduler.isWorkerTickThread()) {
            return;
        }
        LevelChunk chunk = ((Level) (Object) this).getChunkSource().getChunkNow(pos.getX() >> 4, pos.getZ() >> 4);
        if (chunk == null) {
            return; // outside the loaded area: let vanilla decide
        }
        cir.setReturnValue(chunk.getBlockEntity(pos, LevelChunk.EntityCreationType.CHECK));
    }

    /**
     * Worker-side getFluidState must agree with the overlay-aware
     * getBlockState, or the two readers see DIFFERENT worlds:
     * calculateExplodedPositions samples block state AND fluid state per ray
     * step and attenuates by max(block, fluid) explosion resistance. With
     * deferred writes, a position destroyed by an earlier TNT in the SAME
     * phase answers getBlockState as AIR (overlay) but getFluidState as its
     * real-chunk water (the removal has not been drained yet) — resistance
     * max(0, 100) kills every subsequent blast's rays in their tracks, which
     * is exactly the "the water that protects the drops also protects the
     * blocks" breakage in TNT stone generators. Serving the overlay's fluid
     * here (AIR -> empty, water block -> water) restores vanilla's
     * synchronous post-blast view.
     */
    @Inject(method = "getFluidState(Lnet/minecraft/core/BlockPos;)Lnet/minecraft/world/level/material/FluidState;", at = @At("HEAD"), cancellable = true)
    private void coroutinemc$overlayGetFluidState(BlockPos pos, CallbackInfoReturnable<FluidState> cir) {
        if (!TickScheduler.isInGroupedTick() || TickScheduler.isServerTickThread()) {
            return;
        }
        FluidState overlay = TickScheduler.getWorkerOverlayFluidState((Level) (Object) this, pos);
        if (overlay != null) {
            cir.setReturnValue(overlay);
        }
    }

    /**
     * blockEntityChanged marks the chunk save-dirty (ChunkMap.setChunkUnsaved
     * — main-thread-only, C2ME throws on workers). Block entities ticking on
     * workers call it constantly via setChanged(); defer the mark to the
     * phase-end drain, where it runs on the server thread.
     */
    @WrapMethod(method = "blockEntityChanged(Lnet/minecraft/core/BlockPos;)V")
    private void coroutinemc$deferredBlockEntityChanged(BlockPos pos, Operation<Void> original) {
        if (!TickScheduler.isInGroupedTick() || TickScheduler.isServerTickThread()) {
            original.call(pos);
            return;
        }
        // See coroutinemc$deferredSetBlock: snapshot against a reused
        // MutableBlockPos the caller re-points before the drain runs.
        BlockPos immutablePos = pos.immutable();
        TickScheduler.deferMainThreadWork(() -> original.call(immutablePos));
    }

    /**
     * Removing a block entity mutates the chunk's fastutil blockEntities map,
     * which is not thread-safe (concurrent ChunkMap.processUnloads saves call
     * getBlockEntitiesPos and throw NPE when a worker removes e.g. a
     * PistonMovingBlockEntity). Defer worker removals to the phase-end drain.
     */
    @WrapMethod(method = "removeBlockEntity(Lnet/minecraft/core/BlockPos;)V")
    private void coroutinemc$deferredRemoveBlockEntity(BlockPos pos, Operation<Void> original) {
        if (!TickScheduler.isInGroupedTick() || TickScheduler.isServerTickThread()) {
            original.call(pos);
            return;
        }
        BlockPos immutablePos = pos.immutable();
        TickScheduler.deferMainThreadWork(() -> original.call(immutablePos));
    }
}
