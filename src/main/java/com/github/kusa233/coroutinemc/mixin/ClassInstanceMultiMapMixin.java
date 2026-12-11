package com.github.kusa233.coroutinemc.mixin;

import com.github.kusa233.coroutinemc.tick.TickScheduler;
import net.minecraft.util.ClassInstanceMultiMap;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;

import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;

import java.util.Collection;
import java.util.Set;

/**
 * [ClassInstanceMultiMap.find] lazily CREATES the per-type bucket: a cold
 * query puts a new list into a fastutil map. Snapshot entity sections are
 * shared read-only by every tick worker, so this hidden write must not run
 * concurrently.
 *
 * <p>The warmed-bucket set is PER-INSTANCE: EntityIndexSnapshot.capture
 * pre-warms every bucket for every class present in the SNAPSHOT copies
 * and records them on that copy's own map (published before the phase
 * starts, so workers see it via the launch happens-before). find() for a
 * recorded class on a snapshot map is a pure read and runs lock-free.</p>
 *
 * <p>An earlier GLOBAL warmed-class set made workers take the lock-free
 * path on the LIVE section maps too (a query box outside the snapshot
 * ring falls back to the live index — e.g. NearestAttackableTargetGoal's
 * follow-range AABB): the live map's bucket was then lazily created
 * concurrently and HashMap.computeIfAbsent threw
 * ConcurrentModificationException. The live maps never get an instance
 * set, so their find() inside a phase is always guarded.</p>
 */
@Mixin(ClassInstanceMultiMap.class)
public abstract class ClassInstanceMultiMapMixin {

    @Unique
    private volatile Set<Class<?>> coroutinemc$warmedTypes;

    @WrapMethod(method = "find(Ljava/lang/Class;)Ljava/util/Collection;")
    private <S> Collection<S> coroutinemc$atomicFind(Class<S> type, Operation<Collection<S>> original) {
        Set<Class<?>> warmed = coroutinemc$warmedTypes;
        if (warmed != null && warmed.contains(type)) {
            // Snapshot map, warmed bucket: a pure read.
            return original.call(type);
        }
        if (!TickScheduler.isInGroupedTick()) {
            // Outside any phase (capture warm-up, server-thread segments):
            // single-threaded by construction.
            return original.call(type);
        }
        // Live map, or a cold class on a snapshot map: the lazy bucket
        // creation mutates shared state — guard it.
        synchronized (this) {
            return original.call(type);
        }
    }
}
