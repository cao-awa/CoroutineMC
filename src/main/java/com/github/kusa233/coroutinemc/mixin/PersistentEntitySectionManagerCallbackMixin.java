package com.github.kusa233.coroutinemc.mixin;

import com.github.kusa233.coroutinemc.tick.TickScheduler;
import net.minecraft.world.entity.Entity;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;

import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;

/**
 * The per-entity section callback is the write side of the level's entity
 * spatial index: entity moves across section boundaries (onMove) and entity
 * removals (onRemove) mutate fastutil structures vanilla assumes are
 * single-threaded.
 *
 * All reads during a grouped tick are served from the per-tick immutable
 * snapshot, so the live index does not need to be updated mid-phase at all:
 * every callback — from workers or the server thread alike — is deferred to
 * the phase-end drain, which runs them on the server thread in call order.
 * This keeps the hot path completely lock-free; a global write lock here
 * would serialize every moving entity across all workers.
 *
 * Because deferred {@code onRemove} has not yet replaced the entity's callback
 * with {@code EntityInLevelCallback.NULL}, subsequent {@code onMove} or
 * duplicate {@code onRemove} calls can still be queued against the same
 * callback instance. Track removal state so post-removal callbacks become
 * safe no-ops instead of logging "wasn't found in section" or re-adding a
 * removed entity to a section.
 */
@Mixin(targets = "net.minecraft.world.level.entity.PersistentEntitySectionManager$Callback")
public abstract class PersistentEntitySectionManagerCallbackMixin {

    @Unique
    private volatile boolean coroutinemc$removed;

    @WrapMethod(method = "onMove()V")
    private void coroutinemc$deferredOnMove(Operation<Void> original) {
        if (!TickScheduler.isInGroupedTick()) {
            if (this.coroutinemc$removed) {
                return;
            }
            original.call();
            return;
        }
        if (this.coroutinemc$removed) {
            return;
        }
        TickScheduler.deferMainThreadWork(() -> {
            if (this.coroutinemc$removed) {
                return;
            }
            original.call();
        });
    }

    @WrapMethod(method = "onRemove(Lnet/minecraft/world/entity/Entity$RemovalReason;)V")
    private void coroutinemc$deferredOnRemove(Entity.RemovalReason reason, Operation<Void> original) {
        if (!TickScheduler.isInGroupedTick()) {
            if (this.coroutinemc$removed) {
                return;
            }
            this.coroutinemc$removed = true;
            original.call(reason);
            return;
        }
        if (this.coroutinemc$removed) {
            return;
        }
        TickScheduler.deferMainThreadWork(() -> {
            if (this.coroutinemc$removed) {
                return;
            }
            this.coroutinemc$removed = true;
            original.call(reason);
        });
    }
}
