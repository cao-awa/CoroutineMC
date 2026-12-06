package com.github.kusa233.coroutinemc.mixin;

import com.github.kusa233.coroutinemc.tick.TickScheduler;
import net.minecraft.world.entity.LivingEntity;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;

import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;

/**
 * Dense entity piles make the push path extremely hot: every candidate of
 * every push query re-runs LivingEntity.isPushable, which checks
 * isPositionEntityTicking, isAlive, isSpectator and — via onClimbable —
 * fetches a block state and runs a TypedInstance.is(tag) check. That adds up
 * to millions of calls per tick. The result is constant for the duration of
 * one tick phase, so it is memoized per entity with a phase stamp.
 */
@Mixin(LivingEntity.class)
public abstract class LivingEntityMixin {

    @Unique
    private long coroutinemc$pushablePhaseStamp;

    @Unique
    private boolean coroutinemc$pushableValue;

    @WrapMethod(method = "isPushable()Z")
    private boolean coroutinemc$cachedIsPushable(Operation<Boolean> original) {
        long stamp = TickScheduler.currentTickPhaseStamp();
        if (stamp == coroutinemc$pushablePhaseStamp) {
            return coroutinemc$pushableValue;
        }
        boolean value = original.call();
        coroutinemc$pushablePhaseStamp = stamp;
        coroutinemc$pushableValue = value;
        return value;
    }
}
