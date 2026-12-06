package com.github.kusa233.coroutinemc.mixin;

import com.github.kusa233.coroutinemc.tick.TickScheduler;
import net.minecraft.world.level.entity.PersistentEntitySectionManager;
import org.spongepowered.asm.mixin.Mixin;

import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;

/**
 * Entity spawns from worker threads (mob reinforcement, splitting slimes) and
 * chunk-status changes both mutate the level's entity manager. All readers
 * during a grouped tick are served from the per-phase immutable snapshot, so
 * every mutation — from workers or the barrier pump — is deferred to the
 * phase-end drain, which runs them on the server thread in call order. The
 * hot path stays lock-free (a global write lock here serialized every moving
 * entity across all workers).
 */
@Mixin(PersistentEntitySectionManager.class)
public abstract class PersistentEntitySectionManagerMixin {

    @WrapMethod(method = "addNewEntity(Lnet/minecraft/world/level/entity/EntityAccess;)Z")
    private boolean coroutinemc$deferredAddNewEntity(net.minecraft.world.level.entity.EntityAccess entity, Operation<Boolean> original) {
        if (!TickScheduler.isInGroupedTick()) {
            return original.call(entity);
        }
        TickScheduler.deferEntityIndexMutation(() -> original.call(entity));
        return true; // optimistically accepted; drained after the groups join
    }

    @WrapMethod(method = "updateChunkStatus(Lnet/minecraft/world/level/ChunkPos;Lnet/minecraft/world/level/entity/Visibility;)V")
    private void coroutinemc$deferredUpdateChunkStatus(net.minecraft.world.level.ChunkPos pos, net.minecraft.world.level.entity.Visibility visibility, Operation<Void> original) {
        if (!TickScheduler.isInGroupedTick()) {
            original.call(pos, visibility);
            return;
        }
        TickScheduler.deferEntityIndexMutation(() -> original.call(pos, visibility));
    }
}
