package com.github.kusa233.coroutinemc.mixin;

import com.github.kusa233.coroutinemc.tick.TickScheduler;
import net.minecraft.server.level.ServerChunkCache;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.chunk.status.ChunkStatus;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/**
 * Fast path for worker-thread world access.
 *
 * Vanilla routes every non-main-thread chunk lookup
 * ({@code ServerChunkCache.getChunk}) through a task that hops back to the
 * server thread and joins it — even for already-loaded chunks. With tick
 * groups running on workers, every block read would pay that round trip and
 * the parallel phase ends up far slower than vanilla.
 *
 * Instead, TickScheduler captures a snapshot of the ticking region's chunks
 * on the server thread at phase start; worker lookups that hit the snapshot
 * are served directly (a chunk snapshot entry is a fully-loaded LevelChunk,
 * which satisfies any requested status at or below FULL). Misses fall through
 * to the vanilla hop, which the tick barrier keeps served.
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
            return;
        }
        // Out-of-snapshot lookup from a worker: a non-required query gets
        // vanilla's "not loaded" answer directly — hopping to the main thread
        // would drag chunk generation into the barrier pump, whose section
        // writes race the workers' snapshot reads.
        if (!required && TickScheduler.isWorkerTickThread()) {
            cir.setReturnValue(null);
        }
    }

    @Inject(method = "getChunkNow(II)Lnet/minecraft/world/level/chunk/LevelChunk;", at = @At("HEAD"), cancellable = true)
    private void coroutinemc$workerGetChunkNow(int x, int z, CallbackInfoReturnable<LevelChunk> cir) {
        LevelChunk chunk = TickScheduler.getWorkerChunk(ChunkPos.pack(x, z));
        if (chunk != null) {
            cir.setReturnValue(chunk);
        }
    }
}
