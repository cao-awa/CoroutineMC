package com.github.kusa233.coroutinemc.mixin;

import com.github.kusa233.coroutinemc.tick.TickScheduler;
import net.minecraft.world.level.entity.PersistentEntitySectionManager;
import org.spongepowered.asm.mixin.Mixin;

import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;

/**
 * Entity spawns from worker threads (mob reinforcement, splitting slimes) and
 * chunk-status changes pumped by the tick barrier both mutate the level's
 * entity manager concurrently with worker reads.
 *
 * Workers serialize with the entity-index write lock. The server thread must
 * NOT take that lock while tick groups run — a worker may currently hold it
 * while itself waiting for the barrier pump, which would deadlock. Server-
 * thread mutations are deferred instead and drained after the groups join.
 */
@Mixin(PersistentEntitySectionManager.class)
public abstract class PersistentEntitySectionManagerMixin {

    @WrapMethod(method = "addNewEntity(Lnet/minecraft/world/level/entity/EntityAccess;)Z")
    private boolean coroutinemc$lockedAddNewEntity(net.minecraft.world.level.entity.EntityAccess entity, Operation<Boolean> original) {
        if (!TickScheduler.isInGroupedTick()) {
            return original.call(entity);
        }
        if (TickScheduler.isServerTickThread()) {
            TickScheduler.deferEntityIndexMutation(() -> original.call(entity));
            return true; // optimistically accepted; drained after the groups join
        }
        Boolean result = TickScheduler.withEntityIndexWrite(() -> original.call(entity));
        return result != null && result;
    }

    @WrapMethod(method = "updateChunkStatus(Lnet/minecraft/world/level/ChunkPos;Lnet/minecraft/world/level/entity/Visibility;)V")
    private void coroutinemc$lockedUpdateChunkStatus(net.minecraft.world.level.ChunkPos pos, net.minecraft.world.level.entity.Visibility visibility, Operation<Void> original) {
        if (!TickScheduler.isInGroupedTick()) {
            original.call(pos, visibility);
            return;
        }
        if (TickScheduler.isServerTickThread()) {
            TickScheduler.deferEntityIndexMutation(() -> original.call(pos, visibility));
            return;
        }
        TickScheduler.withEntityIndexWrite(() -> {
            original.call(pos, visibility);
            return null;
        });
    }
}
