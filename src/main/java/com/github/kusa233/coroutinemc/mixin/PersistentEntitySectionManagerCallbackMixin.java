package com.github.kusa233.coroutinemc.mixin;

import com.github.kusa233.coroutinemc.tick.TickScheduler;
import net.minecraft.world.entity.Entity;
import org.spongepowered.asm.mixin.Mixin;

import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;

/**
 * The per-entity section callback is the write side of the level's entity
 * spatial index: entity moves across section boundaries (onMove) and entity
 * removals (onRemove) mutate fastutil structures vanilla assumes are
 * single-threaded.
 *
 * All reads during a grouped tick are served from the per-phase immutable
 * snapshot, so the live index does not need to be updated mid-phase at all:
 * worker callbacks are deferred and drained on the server thread in call
 * order after the groups join (the server thread's own callbacks take the
 * same deferral path so the barrier pump never blocks on this queue's
 * consumers). This keeps the hot path completely lock-free — a global write
 * lock here would serialize every moving entity across all workers.
 */
@Mixin(targets = "net.minecraft.world.level.entity.PersistentEntitySectionManager$Callback")
public abstract class PersistentEntitySectionManagerCallbackMixin {

    @WrapMethod(method = "onMove()V")
    private void coroutinemc$deferredOnMove(Operation<Void> original) {
        if (!TickScheduler.isInGroupedTick()) {
            original.call();
            return;
        }
        TickScheduler.deferEntityIndexMutation(original::call);
    }

    @WrapMethod(method = "onRemove(Lnet/minecraft/world/entity/Entity$RemovalReason;)V")
    private void coroutinemc$deferredOnRemove(Entity.RemovalReason reason, Operation<Void> original) {
        if (!TickScheduler.isInGroupedTick()) {
            original.call(reason);
            return;
        }
        TickScheduler.deferEntityIndexMutation(() -> original.call(reason));
    }
}
