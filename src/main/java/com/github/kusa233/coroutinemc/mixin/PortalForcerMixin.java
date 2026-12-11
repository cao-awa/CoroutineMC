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

/**
 * Portal search and creation run SYNCHRONOUSLY ON THE REAL SERVER THREAD,
 * even when called from a tick worker (a MOB's dimension change runs
 * inside the entity phase; a player's runs on the server thread already
 * and passes straight through).
 *
 * createPortal is a single multi-block transaction — frame, portal face,
 * POI registration — whose mid-construction shape cascades only self-heal
 * when every block sees the blocks placed before it. On a worker every
 * setBlock defers and the per-write replay at the phase-end drain
 * dismantles the half-written gate: one lonely portal block survives
 * (the mob-only broken-portal bug — players are inline and unaffected).
 * Returning "empty" to abort-and-retry does NOT work either: vanilla's
 * handlePortal sets the 300-tick portal cooldown BEFORE resolving the
 * destination, so the aborted mob stands in the gate for 15 seconds
 * unable to retry. The round-trip is the only shape that gives the mob
 * its complete portal AND its rectangle in the same tick: the worker
 * submits the call and parks; the phase barrier (otherwise idle while
 * waiting for the phase's groups) pumps the round-trip queue; the portal
 * builds inline-vanilla on the server thread; the worker wakes with the
 * real rectangle and the dimension change completes normally.
 *
 * findClosestPortalPosition round-trips too: the search must see the
 * committed world view (a portal created by a previous worker this same
 * phase is still deferred; searching on the worker would miss it and
 * re-create a second gate on top).
 */
@Mixin(PortalForcer.class)
public abstract class PortalForcerMixin {

    @WrapMethod(method = "createPortal(Lnet/minecraft/core/BlockPos;Lnet/minecraft/core/Direction$Axis;)Ljava/util/Optional;")
    private Optional<BlockUtil.FoundRectangle> coroutinemc$serverOwnedCreatePortal(BlockPos pos, Direction.Axis axis, Operation<Optional<BlockUtil.FoundRectangle>> original) {
        if (TickScheduler.isOnServerThread()) {
            return original.call(pos, axis);
        }
        return TickScheduler.runOnServerThreadAndCall(() -> original.call(pos, axis));
    }

    @WrapMethod(method = "findClosestPortalPosition(Lnet/minecraft/core/BlockPos;ZLnet/minecraft/world/level/border/WorldBorder;)Ljava/util/Optional;")
    private Optional<BlockPos> coroutinemc$serverOwnedFindPortal(BlockPos pos, boolean near, WorldBorder border, Operation<Optional<BlockPos>> original) {
        if (TickScheduler.isOnServerThread()) {
            return original.call(pos, near, border);
        }
        return TickScheduler.runOnServerThreadAndCall(() -> original.call(pos, near, border));
    }
}
