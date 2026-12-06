package com.github.kusa233.coroutinemc.mixin;

import com.github.kusa233.coroutinemc.tick.TickScheduler;
import net.minecraft.core.BlockPos;
import net.minecraft.world.TickRateManager;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.entity.TickingBlockEntity;
import net.minecraft.util.RandomSource;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;

/**
 * Parallelizes the block entity tick loop ({@code Level.tickBlockEntities}).
 *
 * The vanilla loop is replicated exactly (pending-ticker flush, runsNormally
 * gate, iterator removal, shouldTickBlocksAt check) with one difference: the
 * surviving tickers are split into count-balanced coroutine groups and ticked
 * concurrently, the server thread joining all groups before the phase ends.
 * Client levels keep the vanilla loop.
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
}
