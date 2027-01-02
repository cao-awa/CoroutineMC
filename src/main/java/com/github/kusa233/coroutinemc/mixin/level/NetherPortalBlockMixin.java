package com.github.kusa233.coroutinemc.mixin.level;

import com.github.kusa233.coroutinemc.tick.TickScheduler;
import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.level.block.NetherPortalBlock;
import net.minecraft.world.level.portal.TeleportTransition;
import org.spongepowered.asm.mixin.Mixin;

/**
 * Make Nether portal destination lookup + creation a single atomic server-thread
 * round-trip. {@link PortalForcerMixin} alone wraps {@code findClosestPortalPosition}
 * and {@code createPortal} separately, so concurrent workers transiting the first
 * time can all observe "no portal" before any of them creates one, producing
 * duplicate destination portals.
 */
@Mixin(NetherPortalBlock.class)
public abstract class NetherPortalBlockMixin {

    @WrapMethod(method = "getPortalDestination(Lnet/minecraft/server/level/ServerLevel;Lnet/minecraft/world/entity/Entity;Lnet/minecraft/core/BlockPos;)Lnet/minecraft/world/level/portal/TeleportTransition;")
    private TeleportTransition coroutinemc$serverOwnedGetPortalDestination(
        ServerLevel level,
        Entity entity,
        BlockPos pos,
        Operation<TeleportTransition> original
    ) {
        if (TickScheduler.isOnServerThread() || !TickScheduler.isInGroupedTick()) {
            return original.call(level, entity, pos);
        }
        return TickScheduler.runOnServerThreadAndCall(() -> original.call(level, entity, pos));
    }
}
