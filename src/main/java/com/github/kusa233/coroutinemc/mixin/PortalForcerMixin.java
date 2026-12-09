package com.github.kusa233.coroutinemc.mixin;

import com.github.kusa233.coroutinemc.tick.TickScheduler;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.util.BlockUtil;
import net.minecraft.world.level.border.WorldBorder;
import net.minecraft.world.level.portal.PortalForcer;
import org.spongepowered.asm.mixin.Mixin;

import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;

import java.util.Optional;
import java.util.concurrent.Callable;

/**
 * Portal search and creation run SYNCHRONOUSLY ON THE REAL SERVER THREAD,
 * even when called from a worker (player tick inside an entity phase) or
 * the dimension thread. These two operations need three things at once
 * that only the owning thread provides:
 *
 *  1. the COMPLETE world view — a previous portal's deferred writes may
 *     still be queued; a worker reading through the overlay would not see
 *     the POI entry or the exact frame the replay is about to commit,
 *     decide "no portal here", and build a SECOND gate overlapping the
 *     first (the traced one-portal-block breakage: the second build's
 *     portal blocks landed on the first build's obsidian);
 *  2. the POI index (PoiManager is a live main-thread structure — the
 *     portal POI registration only exists after the first build's replay);
 *  3. un-deferred writes — createPortal's own multi-block placement must
 *     not interleave with a dimension thread's tick-end replay batch.
 *
 * Both calls are player-entry-frequency events; the round-trip cost is
 * irrelevant next to a world teleport.
 */
@Mixin(PortalForcer.class)
public abstract class PortalForcerMixin {

    @WrapMethod(method = "createPortal(Lnet/minecraft/core/BlockPos;Lnet/minecraft/core/Direction$Axis;)Ljava/util/Optional;")
    private Optional<BlockUtil.FoundRectangle> coroutinemc$serverOwnedCreatePortal(BlockPos pos, Direction.Axis axis, Operation<Optional<BlockUtil.FoundRectangle>> original) {
        // Thread-identity gate (not the tick-context gate): a dimension
        // change fired from a post-tick path runs on the server thread with
        // currentServerLevel already null — the tick-context gate routed it
        // into a round-trip that only the (blocked) caller could serve:
        // self-deadlock, 10s-diagnosed.
        if (TickScheduler.isOnServerThread()) {
            return original.call(pos, axis);
        }
        return coroutinemc$roundTrip(() -> original.call(pos, axis));
    }

    @WrapMethod(method = "findClosestPortalPosition(Lnet/minecraft/core/BlockPos;ZLnet/minecraft/world/level/border/WorldBorder;)Ljava/util/Optional;")
    private Optional<BlockPos> coroutinemc$serverOwnedFindPortal(BlockPos pos, boolean near, WorldBorder border, Operation<Optional<BlockPos>> original) {
        if (TickScheduler.isOnServerThread()) {
            return original.call(pos, near, border);
        }
        return coroutinemc$roundTrip(() -> original.call(pos, near, border));
    }

    /**
     * Synchronous round-trip to the server thread (result included): the
     * phase barrier's pump (server thread polls while waiting for the
     * phase's groups) serves it, so a worker blocked here does NOT
     * deadlock — the earlier variant queued into the phase-end deferred
     * queue, which only drains after the join, while the join waits for the
     * blocked worker itself: instant deadlock.
     */
    private static <T> T coroutinemc$roundTrip(Callable<T> call) {
        return TickScheduler.runOnServerThreadAndCall(call);
    }
}
