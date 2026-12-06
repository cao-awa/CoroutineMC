package com.github.kusa233.coroutinemc.mixin;

import com.github.kusa233.coroutinemc.tick.TickScheduler;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.level.block.state.BlockState;
import org.spongepowered.asm.mixin.Mixin;

import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;

/**
 * Entity.inBlockState is a lazily cached field that vanilla invalidates (sets
 * to null) while the entity moves. With entity groups ticking on several
 * workers, one worker can read the field during another worker's move — the
 * null window — and NPE (e.g. LivingEntity.onClimbable from a push check).
 * During grouped ticks a null result is recomputed directly instead of
 * returned.
 */
@Mixin(Entity.class)
public abstract class EntityMixin {

    @WrapMethod(method = "getInBlockState()Lnet/minecraft/world/level/block/state/BlockState;")
    private BlockState coroutinemc$stableInBlockState(Operation<BlockState> original) {
        BlockState state = original.call();
        if (state != null || !TickScheduler.isInGroupedTick()) {
            return state;
        }
        Entity self = (Entity) (Object) this;
        return self.level().getBlockState(self.blockPosition());
    }

    @WrapMethod(method = "getBlockStateOnLegacy()Lnet/minecraft/world/level/block/state/BlockState;")
    private BlockState coroutinemc$stableBlockStateOnLegacy(Operation<BlockState> original) {
        BlockState state = original.call();
        if (state != null || !TickScheduler.isInGroupedTick()) {
            return state;
        }
        Entity self = (Entity) (Object) this;
        return self.level().getBlockState(self.blockPosition());
    }
}
