package com.github.kusa233.coroutinemc.mixin;

import com.github.kusa233.coroutinemc.tick.TickScheduler;
import net.minecraft.server.level.ChunkMap;
import net.minecraft.world.entity.Entity;
import org.spongepowered.asm.mixin.Mixin;

import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;

/**
 * ChunkMap's entity add/remove create/destroy entity trackers and are
 * strictly main-thread-only (C2ME even throws "Async entity unload" on
 * workers). Entity spawns and removals triggered by worker ticks (items
 * expiring, mob reinforcement) — or by any non-owner context, including the
 * dimension thread's level-tick segments outside grouped phases — are
 * deferred to the end of the phase, where the drain runs them on the owning
 * thread in order.
 */
@Mixin(ChunkMap.class)
public abstract class ChunkMapEntityMixin {

    @WrapMethod(method = "addEntity(Lnet/minecraft/world/entity/Entity;)V")
    private void coroutinemc$deferredAddEntity(Entity entity, Operation<Void> original) {
        if (TickScheduler.isServerTickThread()) {
            original.call(entity);
            return;
        }
        TickScheduler.deferMainThreadWork(() -> original.call(entity));
    }

    @WrapMethod(method = "removeEntity(Lnet/minecraft/world/entity/Entity;)V")
    private void coroutinemc$deferredRemoveEntity(Entity entity, Operation<Void> original) {
        if (TickScheduler.isServerTickThread()) {
            original.call(entity);
            return;
        }
        TickScheduler.deferMainThreadWork(() -> original.call(entity));
    }
}
