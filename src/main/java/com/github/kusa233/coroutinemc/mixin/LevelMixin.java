package com.github.kusa233.coroutinemc.mixin;

import com.github.kusa233.coroutinemc.tick.TickScheduler;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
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
     */
    @Inject(method = "getRandom()Lnet/minecraft/util/RandomSource;", at = @At("HEAD"), cancellable = true)
    private void coroutinemc$threadLocalRandom(CallbackInfoReturnable<RandomSource> cir) {
        if (((Level) (Object) this).isClientSide()) {
            return; // client levels keep the vanilla random
        }
        RandomSource workerRandom = TickScheduler.getWorkerRandom();
        if (workerRandom != null) {
            cir.setReturnValue(workerRandom);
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
     * Chunk writes run ONLY on the real owner thread (isServerTickThread:
     * inside ServerLevel.tick AND not the dimension thread — C2ME throws
     * "Async chunk modification" for anyone else touching LevelChunk). Every
     * other context — worker inside a grouped tick, the dimension thread
     * ANYWHERE (its fluid ticks run outside grouped phases) — writes through
     * the phase-local overlay FIRST (so every same-phase reader below sees
     * the new state immediately) and the write replays onto the real chunks
     * by the phase-end drain on the owning thread, in call order.
     */
    @WrapMethod(method = "setBlock(Lnet/minecraft/core/BlockPos;Lnet/minecraft/world/level/block/state/BlockState;II)Z")
    private boolean coroutinemc$deferredSetBlock(BlockPos pos, BlockState state, int flags, int recursionDepth, Operation<Boolean> original) {
        // Client levels (this base-class mixin also applies to ClientLevel):
        // the render thread's packet-driven writes must never defer — they
        // have no server-side owner to replay onto, and deferring them both
        // freezes the client view and pollutes the server's drain queue.
        if (((Level) (Object) this).isClientSide()) {
            return original.call(pos, state, flags, recursionDepth);
        }
        if (TickScheduler.isOnServerThread()) {
            // Direct server-thread write. It must WIN over any stale overlay
            // entry a dimension thread may still hold for this position: a
            // portal created here (PortalForcer on the server thread) while
            // the destination dimension ticks on its thread would otherwise
            // be clobbered by the dimension's later replay of an older
            // deferred state — and the dimension's reads would keep seeing
            // the stale overlay instead of this fresh write. Invalidate the
            // position in EVERY active overlay: the write is the newest
            // truth; readers fall through to the chunk.
            TickScheduler.invalidateOverlays(((Level) (Object) this), pos);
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
        TickScheduler.recordWorkerSetBlock(pos, state);
        // The replay's diagnostics need the level ON THE SERVER THREAD, where
        // no thread-local holds it. Captured here, at defer time. The cast is
        // guarded: this Level-mixin also applies to ClientLevel (the base
        // class is shared), and while the client never reaches this deferred
        // branch in practice, the capture must not turn a would-be-benign
        // path into a ClassCastException.
        ServerLevel level = ((Object) this instanceof ServerLevel) ? (ServerLevel) (Object) this : null;
        TickScheduler.deferMainThreadWork(() -> {
            // The replay must tell the truth too: a false here means the real
            // write failed (out-of-height, wrong chunk state) and vanilla
            // silently dropped it — warn with both states so the mismatch is
            // diagnosable instead of a silent lost write.
            //
            // Inside a replay BATCH (see TickScheduler.runReplayBatch), the
            // NEIGHBOR flag is stripped and the position recorded instead:
            // shape cascades must not run per-write — mid-batch a portal
            // block's neighbours are not yet written and
            // NetherPortalBlock.updateShape would dismantle the "incomplete"
            // gate (the one-lonely-portal-block breakage). The batch fires
            // all cascades once, after the last write committed.
            int replayFlags = flags;
            if (TickScheduler.isReplayingServerTask() && (flags & 1) != 0) {
                replayFlags = flags & ~1;
                TickScheduler.noteReplayedShapeUpdate(pos);
            }
            // STALE-WRITE ARBITRATION: a direct server-thread write (e.g. a
            // portal created by PortalForcer while the destination dimension
            // ticks on its thread) removes its position from the level's
            // active overlay — that direct write is the NEWEST truth. This
            // deferred replay is now STALE for this position: replaying it
            // would resurrect an older state over the newer one. Skip it.
            if (level != null && TickScheduler.isReplayingServerTask() &&
                TickScheduler.isOverlayInvalidated(level, pos)) {
                return;
            }
            if (!original.call(pos, state, replayFlags, recursionDepth)) {
                if (level != null) {
                    TickScheduler.warnOverlayWriteLost(level, pos, state);
                }
            }
        });
        return true;
    }

    @WrapMethod(method = "removeBlock(Lnet/minecraft/core/BlockPos;Z)Z")
    private boolean coroutinemc$deferredRemoveBlock(BlockPos pos, boolean includeFluids, Operation<Boolean> original) {
        if (((Level) (Object) this).isClientSide()) {
            return original.call(pos, includeFluids);
        }
        if (TickScheduler.isServerTickThread()) {
            return original.call(pos, includeFluids);
        }
        TickScheduler.recordWorkerRemoveBlock(pos);
        TickScheduler.deferMainThreadWork(() -> original.call(pos, includeFluids));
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
        if (((Level) (Object) this).isClientSide()) {
            return;
        }
        if (TickScheduler.isServerTickThread()) {
            return;
        }
        BlockState overlay = TickScheduler.getWorkerOverlayBlockState(pos);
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
        if (((Level) (Object) this).isClientSide()) {
            return;
        }
        if (TickScheduler.isServerTickThread()) {
            return;
        }
        FluidState overlay = TickScheduler.getWorkerOverlayFluidState(pos);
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
        if (((Level) (Object) this).isClientSide()) {
            original.call(pos);
            return;
        }
        if (TickScheduler.isServerTickThread()) {
            original.call(pos);
            return;
        }
        TickScheduler.deferMainThreadWork(() -> original.call(pos));
    }
}
