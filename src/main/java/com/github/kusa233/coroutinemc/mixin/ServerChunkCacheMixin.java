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
 * server thread (per tick, shared by both phases); worker lookups that hit
 * the snapshot are served directly (a snapshot entry is a fully-loaded
 * LevelChunk, which satisfies any requested status at or below FULL).
 * A non-required out-of-snapshot lookup from a worker is answered with
 * vanilla's "not loaded" result instead of hopping — hopping would drag
 * chunk generation into the barrier pump, whose section writes race the
 * workers' snapshot reads.</p>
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
}
