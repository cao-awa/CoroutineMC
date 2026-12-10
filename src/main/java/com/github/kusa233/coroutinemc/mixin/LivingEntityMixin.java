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
 *
 * Stamp and value are packed into ONE volatile long (stamp in the high bits,
 * the boolean in bit 0), so a reader can never see a new stamp paired with a
 * stale value — or vice versa.
 */
@Mixin(LivingEntity.class)
public abstract class LivingEntityMixin {

    /** Packed memo: 0 = unset, otherwise (stamp << 1) | (value ? 1 : 0). */
    @Unique
    private volatile long coroutinemc$pushableMemo;

    @WrapMethod(method = "isPushable()Z")
    private boolean coroutinemc$cachedIsPushable(Operation<Boolean> original) {
        if (!TickScheduler.isWorkerTickThread()) {
            return original.call();
        }
        long memo = coroutinemc$pushableMemo;
        long stamp = TickScheduler.currentTickPhaseStamp();
        if ((memo >>> 1) == stamp && memo != 0L) {
            return (memo & 1L) != 0L;
        }
        boolean value = original.call();
        coroutinemc$pushableMemo = (stamp << 1) | (value ? 1L : 0L);
        return value;
    }
}
