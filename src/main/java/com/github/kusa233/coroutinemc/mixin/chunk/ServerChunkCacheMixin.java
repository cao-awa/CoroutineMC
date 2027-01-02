package com.github.kusa233.coroutinemc.mixin.chunk;

import com.github.kusa233.coroutinemc.tick.TickScheduler;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerChunkCache;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.Ticket;
import net.minecraft.server.level.TicketType;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.chunk.status.ChunkStatus;

import java.util.concurrent.CompletableFuture;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Shadow;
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

    @Shadow @Final private ServerLevel level;

    @Inject(
        method = "getChunk(IILnet/minecraft/world/level/chunk/status/ChunkStatus;Z)Lnet/minecraft/world/level/chunk/ChunkAccess;",
        at = @At("HEAD"),
        cancellable = true
    )
    private void coroutinemc$workerGetChunk(int x, int z, ChunkStatus status, boolean required, CallbackInfoReturnable<net.minecraft.world.level.chunk.ChunkAccess> cir) {
        LevelChunk chunk = TickScheduler.getWorkerChunk(this.level, ChunkPos.pack(x, z));
        if (chunk != null) {
            cir.setReturnValue(chunk);
        }
        // Cross-level and out-of-snapshot lookups (beyond the ±4 ring) follow
        // the vanilla hop path — answering "not loaded" would feed structural
        // checks and cross-chunk logic silently wrong values. The barrier
        // pump serves the hop; the settle window keeps phases disengaged
        // while login streaming would make hops hit chunk generation.
    }

    @Inject(method = "getChunkNow(II)Lnet/minecraft/world/level/chunk/LevelChunk;", at = @At("HEAD"), cancellable = true)
    private void coroutinemc$workerGetChunkNow(int x, int z, CallbackInfoReturnable<LevelChunk> cir) {
        LevelChunk chunk = TickScheduler.getWorkerChunk(this.level, ChunkPos.pack(x, z));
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
     * TicketStorage and DistanceManager use unsynchronized fastutil queues
     * (LongLinkedOpenHashSet / LeveledPriorityQueue / ObjectArrayList).
     * Concurrent worker portal transit (Entity.placePortalTicket) mutates
     * them while the barrier pump runs runAllUpdates / purgeStaleTickets on
     * the server thread, crashing with NoSuchElementException or null-ticket
     * NPE. Route all worker-thread ticket mutations through the server thread.
     */
    @WrapMethod(method = "addTicket(Lnet/minecraft/server/level/Ticket;Lnet/minecraft/world/level/ChunkPos;)V")
    private void coroutinemc$serverOwnedAddTicket(Ticket ticket, ChunkPos pos, Operation<Void> original) {
        if (TickScheduler.isOnServerThread() || !TickScheduler.isInGroupedTick()) {
            original.call(ticket, pos);
            return;
        }
        TickScheduler.runOnServerThreadAndCall(() -> {
            original.call(ticket, pos);
            return null;
        });
    }

    @WrapMethod(method = "addTicketWithRadius(Lnet/minecraft/server/level/TicketType;Lnet/minecraft/world/level/ChunkPos;I)V")
    private void coroutinemc$serverOwnedAddTicketWithRadius(TicketType type, ChunkPos pos, int radius, Operation<Void> original) {
        if (TickScheduler.isOnServerThread() || !TickScheduler.isInGroupedTick()) {
            original.call(type, pos, radius);
            return;
        }
        TickScheduler.runOnServerThreadAndCall(() -> {
            original.call(type, pos, radius);
            return null;
        });
    }

    @WrapMethod(method = "removeTicketWithRadius(Lnet/minecraft/server/level/TicketType;Lnet/minecraft/world/level/ChunkPos;I)V")
    private void coroutinemc$serverOwnedRemoveTicketWithRadius(TicketType type, ChunkPos pos, int radius, Operation<Void> original) {
        if (TickScheduler.isOnServerThread() || !TickScheduler.isInGroupedTick()) {
            original.call(type, pos, radius);
            return;
        }
        TickScheduler.runOnServerThreadAndCall(() -> {
            original.call(type, pos, radius);
            return null;
        });
    }

    @WrapMethod(method = "addTicketAndLoadWithRadius(Lnet/minecraft/server/level/TicketType;Lnet/minecraft/world/level/ChunkPos;I)Ljava/util/concurrent/CompletableFuture;")
    private CompletableFuture<?> coroutinemc$serverOwnedAddTicketAndLoad(TicketType type, ChunkPos pos, int radius, Operation<CompletableFuture<?>> original) {
        if (TickScheduler.isOnServerThread() || !TickScheduler.isInGroupedTick()) {
            return original.call(type, pos, radius);
        }
        return TickScheduler.runOnServerThreadAndCall(() -> original.call(type, pos, radius));
    }
}
