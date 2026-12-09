package com.github.kusa233.coroutinemc.mixin;

import com.github.kusa233.coroutinemc.tick.TickScheduler;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerChunkCache;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.chunk.status.ChunkStatus;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;

/**
 * Worker-thread world access against ServerChunkCache.
 *
 * <p><b>Chunk lookup fast path.</b> Vanilla routes every non-main-thread
 * chunk lookup ({@code getChunk}) through a task that hops back to the server
 * thread and joins it — even for already-loaded chunks. With tick groups
 * running on workers, every block read would pay that round trip. Instead,
 * TickScheduler captures a snapshot of the ticking region's chunks on the
 * server thread (captured once per phase — the entity and block entity
 * phases re-capture because entity positions moved in between; worker
 * lookups that hit the snapshot are served directly (a snapshot entry is a
 * fully-loaded LevelChunk, which satisfies any requested status at or below
 * FULL).</p>
 *
 * <p><b>Broadcast serialization.</b> {@code blockChanged} flips per-section
 * dirty bits on the chunk holder (a plain BitSet). Concurrent worker
 * setBlocks race those bits and can lose block-change broadcasts; the tiny
 * critical section is serialized while grouped ticks run.</p>
 */
@Mixin(ServerChunkCache.class)
public abstract class ServerChunkCacheMixin {

    @Inject(
        method = "getChunk(IILnet/minecraft/world/level/chunk/status/ChunkStatus;Z)Lnet/minecraft/world/level/chunk/ChunkAccess;",
        at = @At("HEAD"),
        cancellable = true
    )
    private void coroutinemc$workerGetChunk(int x, int z, ChunkStatus status, boolean required, CallbackInfoReturnable<net.minecraft.world.level.chunk.ChunkAccess> cir) {
        LevelChunk chunk = TickScheduler.getWorkerChunk(ChunkPos.pack(x, z));
        if (chunk != null) {
            cir.setReturnValue(chunk);
        }
        // Out-of-snapshot lookups (rare: queries beyond the ±4 ring) follow
        // the vanilla hop path — answering "not loaded" would feed structural
        // checks and cross-chunk logic silently wrong values. The barrier
        // pump serves the hop; the settle window keeps phases disengaged
        // while login streaming would make hops hit chunk generation.
    }

    @Inject(method = "getChunkNow(II)Lnet/minecraft/world/level/chunk/LevelChunk;", at = @At("HEAD"), cancellable = true)
    private void coroutinemc$workerGetChunkNow(int x, int z, CallbackInfoReturnable<LevelChunk> cir) {
        LevelChunk chunk = TickScheduler.getWorkerChunk(ChunkPos.pack(x, z));
        if (chunk != null) {
            cir.setReturnValue(chunk);
        }
    }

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

    /**
     * Chunk-system round-trip for parallel dimensions: the chunk cache's
     * tick (ticket purges, distance-manager updates, random/block ticks,
     * ChunkMap.tick) is the one part of a level's tick that vanilla and C2ME
     * hard-bind to the owning SERVER thread — a dimension thread running it
     * trips "Async update chunks"/"Async ticking server chunk manager" (the
     * field-based ownership cannot be split). Instead of taking the field
     * over, the dimension thread hands the whole call to the server thread
     * and waits: the server thread executes it while pumping (during its
     * own barrier or the dimension join), so the dimension's chunk-system
     * work serializes with the overworld's on the server thread — the
     * parallel win stays where it is big: each dimension's entity phases on
     * the worker pool, overlapping the other dimensions and the overworld.
     */
    @WrapMethod(method = "tick(Ljava/util/function/BooleanSupplier;Z)V")
    private void coroutinemc$serverOwnedChunkTick(java.util.function.BooleanSupplier hasTimeLeft, boolean tickChunks, Operation<Void> original) {
        // Thread-identity gate (not tick-context): the server thread runs its
        // own chunk ticks directly wherever it stands — the tick-context gate
        // deadlocked a post-tick caller against itself.
        if (TickScheduler.isOnServerThread()) {
            original.call(hasTimeLeft, tickChunks);
            return;
        }
        TickScheduler.runOnServerThreadAndWait(() -> original.call(hasTimeLeft, tickChunks));
    }
}
