package com.github.kusa233.coroutinemc.mixin.entity;

import com.github.kusa233.coroutinemc.tick.TickScheduler;
import com.github.kusa233.coroutinemc.util.EffectKeySnapshot;
import net.minecraft.core.Holder;
import net.minecraft.world.effect.MobEffect;
import net.minecraft.world.effect.MobEffectInstance;
import net.minecraft.world.entity.LivingEntity;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;

import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;

import java.util.ArrayList;
import java.util.Collection;
import java.util.ConcurrentModificationException;
import java.util.Map;
import java.util.Set;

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
 *
 * Effect map: entities in different chunk groups tick on different workers
 * concurrently, yet a worker may mutate ANOTHER group's entity — e.g. a
 * pufferfish running Pufferfish.aiStep -> touch(mob) on its own worker calls
 * mob.hurtServer(...) and then mob.addEffect(POISON). hurtServer iterates
 * getActiveEffects() (a live view of the plain HashMap activeEffects), so a
 * concurrent addEffect / removeEffect / tickEffects on the victim's own
 * worker throws ConcurrentModificationException. activeEffects is a final
 * field in vanilla, so the map implementation cannot be swapped; instead
 * every access to it is serialized on a per-entity monitor: readers get a
 * copy taken under the lock, and every structural modification holds the same
 * lock. All guarded sections are pure in-memory HashMap operations, so the
 * lock never wraps code that could hop to the server thread.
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

    // ------------------------------------------------------------------
    // Effect map serialization
    // ------------------------------------------------------------------

    @Shadow
    private Map<Holder<MobEffect>, MobEffectInstance> activeEffects;

    /** Lazily created per-entity monitor guarding {@link #activeEffects}. */
    @Unique
    private volatile Object coroutinemc$effectsLock;

    @Unique
    private Object coroutinemc$effectsLock() {
        Object lock = coroutinemc$effectsLock;
        if (lock == null) {
            synchronized (this) {
                lock = coroutinemc$effectsLock;
                if (lock == null) {
                    lock = new Object();
                    coroutinemc$effectsLock = lock;
                }
            }
        }
        return lock;
    }

    /**
     * Returns a copy of the live effect list. Vanilla callers only read the
     * result (hurtServer, triggerOnDeathMobEffects, addAdditionalSaveData,
     * commands, mob drops, ...), so a copy is semantically equivalent and
     * cannot throw ConcurrentModificationException.
     */
    @WrapMethod(method = "getActiveEffects()Ljava/util/Collection;")
    private Collection<MobEffectInstance> coroutinemc$effectSnapshot(Operation<Collection<MobEffectInstance>> original) {
        synchronized (coroutinemc$effectsLock()) {
            return new ArrayList<>(this.activeEffects.values());
        }
    }

    // ---- reads ----

    @WrapOperation(method = "hasEffect(Lnet/minecraft/core/Holder;)Z", at = @At(value = "INVOKE", target = "Ljava/util/Map;containsKey(Ljava/lang/Object;)Z"))
    private boolean coroutinemc$hasEffect(Map<Holder<MobEffect>, MobEffectInstance> map, Object key, Operation<Boolean> original) {
        synchronized (coroutinemc$effectsLock()) {
            return original.call(map, key);
        }
    }

    @WrapOperation(method = "getEffect(Lnet/minecraft/core/Holder;)Lnet/minecraft/world/effect/MobEffectInstance;", at = @At(value = "INVOKE", target = "Ljava/util/Map;get(Ljava/lang/Object;)Ljava/lang/Object;"))
    private Object coroutinemc$getEffect(Map<Holder<MobEffect>, MobEffectInstance> map, Object key, Operation<Object> original) {
        synchronized (coroutinemc$effectsLock()) {
            return original.call(map, key);
        }
    }

    // ---- writes ----

    @WrapOperation(method = "addEffect(Lnet/minecraft/world/effect/MobEffectInstance;Lnet/minecraft/world/entity/Entity;)Z", at = @At(value = "INVOKE", target = "Ljava/util/Map;get(Ljava/lang/Object;)Ljava/lang/Object;"))
    private Object coroutinemc$addEffectGet(Map<Holder<MobEffect>, MobEffectInstance> map, Object key, Operation<Object> original) {
        synchronized (coroutinemc$effectsLock()) {
            return original.call(map, key);
        }
    }

    @WrapOperation(method = "addEffect(Lnet/minecraft/world/effect/MobEffectInstance;Lnet/minecraft/world/entity/Entity;)Z", at = @At(value = "INVOKE", target = "Ljava/util/Map;put(Ljava/lang/Object;Ljava/lang/Object;)Ljava/lang/Object;"))
    private Object coroutinemc$addEffectPut(Map<Holder<MobEffect>, MobEffectInstance> map, Object key, Object value, Operation<Object> original) {
        synchronized (coroutinemc$effectsLock()) {
            return original.call(map, key, value);
        }
    }

    @WrapOperation(method = "forceAddEffect(Lnet/minecraft/world/effect/MobEffectInstance;Lnet/minecraft/world/entity/Entity;)V", at = @At(value = "INVOKE", target = "Ljava/util/Map;put(Ljava/lang/Object;Ljava/lang/Object;)Ljava/lang/Object;"))
    private Object coroutinemc$forceAddEffectPut(Map<Holder<MobEffect>, MobEffectInstance> map, Object key, Object value, Operation<Object> original) {
        synchronized (coroutinemc$effectsLock()) {
            return original.call(map, key, value);
        }
    }

    @WrapOperation(method = "removeEffectNoUpdate(Lnet/minecraft/core/Holder;)Lnet/minecraft/world/effect/MobEffectInstance;", at = @At(value = "INVOKE", target = "Ljava/util/Map;remove(Ljava/lang/Object;)Ljava/lang/Object;"))
    private Object coroutinemc$removeEffectNoUpdate(Map<Holder<MobEffect>, MobEffectInstance> map, Object key, Operation<Object> original) {
        synchronized (coroutinemc$effectsLock()) {
            return original.call(map, key);
        }
    }

    @WrapOperation(method = "removeAllEffects()Z", at = @At(value = "INVOKE", target = "Ljava/util/Map;isEmpty()Z"))
    private boolean coroutinemc$removeAllEffectsEmpty(Map<Holder<MobEffect>, MobEffectInstance> map, Operation<Boolean> original) {
        synchronized (coroutinemc$effectsLock()) {
            return original.call(map);
        }
    }

    @WrapOperation(method = "removeAllEffects()Z", at = @At(value = "INVOKE", target = "Ljava/util/Map;clear()V"))
    private void coroutinemc$removeAllEffectsClear(Map<Holder<MobEffect>, MobEffectInstance> map, Operation<Void> original) {
        synchronized (coroutinemc$effectsLock()) {
            original.call(map);
        }
    }

    @WrapOperation(method = "removeAllEffects()Z", at = @At(value = "INVOKE", target = "Ljava/util/Map;values()Ljava/util/Collection;"))
    private Collection<MobEffectInstance> coroutinemc$removeAllEffectsValues(Map<Holder<MobEffect>, MobEffectInstance> map, Operation<Collection<MobEffectInstance>> original) {
        synchronized (coroutinemc$effectsLock()) {
            return new ArrayList<>(original.call(map));
        }
    }

    @WrapOperation(method = "triggerOnDeathMobEffects(Lnet/minecraft/server/level/ServerLevel;Lnet/minecraft/world/entity/Entity$RemovalReason;)V", at = @At(value = "INVOKE", target = "Ljava/util/Map;clear()V"))
    private void coroutinemc$triggerOnDeathClear(Map<Holder<MobEffect>, MobEffectInstance> map, Operation<Void> original) {
        synchronized (coroutinemc$effectsLock()) {
            original.call(map);
        }
    }

    @WrapOperation(method = "readAdditionalSaveData(Lnet/minecraft/world/level/storage/ValueInput;)V", at = @At(value = "INVOKE", target = "Ljava/util/Map;clear()V"))
    private void coroutinemc$readClear(Map<Holder<MobEffect>, MobEffectInstance> map, Operation<Void> original) {
        synchronized (coroutinemc$effectsLock()) {
            original.call(map);
        }
    }

    @WrapOperation(method = "readAdditionalSaveData(Lnet/minecraft/world/level/storage/ValueInput;)V", at = @At(value = "INVOKE", target = "Ljava/util/Map;put(Ljava/lang/Object;Ljava/lang/Object;)Ljava/lang/Object;"))
    private Object coroutinemc$readPut(Map<Holder<MobEffect>, MobEffectInstance> map, Object key, Object value, Operation<Object> original) {
        synchronized (coroutinemc$effectsLock()) {
            return original.call(map, key, value);
        }
    }

    // ---- read-only iterations over live views ----

    @WrapOperation(method = "addAdditionalSaveData(Lnet/minecraft/world/level/storage/ValueOutput;)V", at = @At(value = "INVOKE", target = "Ljava/util/Map;isEmpty()Z"))
    private boolean coroutinemc$saveEmpty(Map<Holder<MobEffect>, MobEffectInstance> map, Operation<Boolean> original) {
        synchronized (coroutinemc$effectsLock()) {
            return original.call(map);
        }
    }

    @WrapOperation(method = "addAdditionalSaveData(Lnet/minecraft/world/level/storage/ValueOutput;)V", at = @At(value = "INVOKE", target = "Ljava/util/Map;values()Ljava/util/Collection;"))
    private Collection<MobEffectInstance> coroutinemc$saveValues(Map<Holder<MobEffect>, MobEffectInstance> map, Operation<Collection<MobEffectInstance>> original) {
        synchronized (coroutinemc$effectsLock()) {
            return new ArrayList<>(original.call(map));
        }
    }

    @WrapOperation(method = "updateInvisibilityStatus()V", at = @At(value = "INVOKE", target = "Ljava/util/Map;isEmpty()Z"))
    private boolean coroutinemc$invisibilityEmpty(Map<Holder<MobEffect>, MobEffectInstance> map, Operation<Boolean> original) {
        synchronized (coroutinemc$effectsLock()) {
            return original.call(map);
        }
    }

    @WrapOperation(method = "updateSynchronizedMobEffectParticles()V", at = @At(value = "INVOKE", target = "Ljava/util/Map;values()Ljava/util/Collection;"))
    private Collection<MobEffectInstance> coroutinemc$particlesValues(Map<Holder<MobEffect>, MobEffectInstance> map, Operation<Collection<MobEffectInstance>> original) {
        synchronized (coroutinemc$effectsLock()) {
            return new ArrayList<>(original.call(map));
        }
    }

    @WrapOperation(method = "tickEffects()V", at = @At(value = "INVOKE", target = "Ljava/util/Map;keySet()Ljava/util/Set;"))
    private Set<Holder<MobEffect>> coroutinemc$tickEffectsKeySet(Map<Holder<MobEffect>, MobEffectInstance> map, Operation<Set<Holder<MobEffect>>> original) {
        synchronized (coroutinemc$effectsLock()) {
            return new EffectKeySnapshot(new ArrayList<>(map.keySet()), map, coroutinemc$effectsLock());
        }
    }

    @WrapOperation(method = "tickEffects()V", at = @At(value = "INVOKE", target = "Ljava/util/Map;get(Ljava/lang/Object;)Ljava/lang/Object;"))
    private Object coroutinemc$tickEffectsGet(Map<Holder<MobEffect>, MobEffectInstance> map, Object key, Operation<Object> original) {
        Object value;
        synchronized (coroutinemc$effectsLock()) {
            value = original.call(map, key);
        }
        if (value == null) {
            throw new ConcurrentModificationException();
        }
        return value;
    }

    @WrapOperation(method = "tickEffects()V", at = @At(value = "INVOKE", target = "Ljava/util/Map;values()Ljava/util/Collection;"))
    private Collection<MobEffectInstance> coroutinemc$tickEffectsValues(Map<Holder<MobEffect>, MobEffectInstance> map, Operation<Collection<MobEffectInstance>> original) {
        synchronized (coroutinemc$effectsLock()) {
            return new ArrayList<>(original.call(map));
        }
    }
}
