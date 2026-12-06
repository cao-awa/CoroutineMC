package com.github.kusa233.coroutinemc.mixin;

import com.github.kusa233.coroutinemc.tick.TickScheduler;
import org.spongepowered.asm.mixin.Mixin;

import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;

/**
 * The per-entity section callback is the write side of the level's entity
 * spatial index: entity moves across section boundaries (onMove) and entity
 * removals (onRemove) mutate fastutil trees and maps that vanilla assumes are
 * single-threaded. With entity groups ticking on several workers these
 * mutations race each other and corrupt the index.
 *
 * Workers serialize with the entity-index write lock. The server thread must
 * NOT take that lock while tick groups run — a worker may currently hold it
 * while itself waiting for the barrier pump, which would deadlock. Server-
 * thread callbacks are deferred instead and drained after the groups join.
 */
@Mixin(targets = "net.minecraft.world.level.entity.PersistentEntitySectionManager$Callback")
public abstract class PersistentEntitySectionManagerCallbackMixin {

    @WrapMethod(method = "onMove()V")
    private void coroutinemc$lockedOnMove(Operation<Void> original) {
        if (!TickScheduler.isInGroupedTick()) {
            original.call();
            return;
        }
        if (TickScheduler.isServerTickThread()) {
            TickScheduler.deferEntityIndexMutation(original::call);
            return;
        }
        TickScheduler.withEntityIndexWrite(() -> {
            original.call();
            return null;
        });
    }

    @WrapMethod(method = "onRemove(Lnet/minecraft/world/entity/Entity$RemovalReason;)V")
    private void coroutinemc$lockedOnRemove(net.minecraft.world.entity.Entity.RemovalReason reason, Operation<Void> original) {
        if (!TickScheduler.isInGroupedTick()) {
            original.call(reason);
            return;
        }
        if (TickScheduler.isServerTickThread()) {
            TickScheduler.deferEntityIndexMutation(() -> original.call(reason));
            return;
        }
        TickScheduler.withEntityIndexWrite(() -> {
            original.call(reason);
            return null;
        });
    }
}
