package com.github.kusa233.coroutinemc.mixin;

import com.github.kusa233.coroutinemc.tick.TickScheduler;
import net.minecraft.util.ClassInstanceMultiMap;
import org.spongepowered.asm.mixin.Mixin;

import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;

import java.util.Collection;

/**
 * [ClassInstanceMultiMap.find] lazily CREATES the per-type bucket: a cold
 * query puts a new list into a fastutil map. Snapshot entity sections are
 * shared read-only by every tick worker, but this hidden write would race
 * across workers and corrupt the map. While grouped ticks run, find() is
 * therefore atomic per multimap instance; once buckets are warmed the
 * synchronized section is uncontended and costs ~100ns.
 */
@Mixin(ClassInstanceMultiMap.class)
public abstract class ClassInstanceMultiMapMixin {

    @WrapMethod(method = "find(Ljava/lang/Class;)Ljava/util/Collection;")
    private <S> Collection<S> coroutinemc$atomicFind(Class<S> type, Operation<Collection<S>> original) {
        if (!TickScheduler.isInGroupedTick()) {
            return original.call(type);
        }
        synchronized (this) {
            return original.call(type);
        }
    }
}
