package com.github.kusa233.coroutinemc.mixin;

import com.github.kusa233.coroutinemc.tick.TickScheduler;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerChunkCache;
import org.spongepowered.asm.mixin.Mixin;

import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;

/**
 * blockChanged() flips per-section dirty bits on the chunk holder (a plain
 * BitSet). Concurrent worker setBlocks (piston farms) race those bits and can
 * lose block-change broadcasts; serialize the tiny critical section while
 * grouped ticks run.
 */
@Mixin(ServerChunkCache.class)
public abstract class ServerChunkCacheBroadcastMixin {

    @WrapMethod(method = "blockChanged(Lnet/minecraft/core/BlockPos;)V")
    private void coroutinemc$lockedBlockChanged(BlockPos pos, Operation<Void> original) {
        if (!TickScheduler.isInGroupedTick()) {
            original.call(pos);
            return;
        }
        synchronized (this) {
            original.call(pos);
        }
    }
}
