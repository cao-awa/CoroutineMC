package com.github.kusa233.coroutinemc.mixin;

import com.github.kusa233.coroutinemc.tick.EntityIndexSnapshot;
import com.github.kusa233.coroutinemc.tick.TickScheduler;
import net.minecraft.util.ClassInstanceMultiMap;
import org.spongepowered.asm.mixin.Mixin;

import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;

import java.util.Collection;

/**
 * [ClassInstanceMultiMap.find] lazily CREATES the per-type bucket: a cold
 * query puts a new list into a fastutil map. Snapshot entity sections are
 * shared read-only by every tick worker, so this hidden write must not run
 * concurrently. During capture (EntityIndexSnapshot.capture) every bucket for
 * every class present in the snapshot is pre-warmed on the server thread and
 * published in the warmed-class set; find() for those classes is a pure read
 * and runs without any lock here. A class outside the set (no entity of that
 * type existed at capture time — its bucket would be empty anyway) takes the
 * synchronized slow path, which stays correct for the rare cold query.
 */
@Mixin(ClassInstanceMultiMap.class)
public abstract class ClassInstanceMultiMapMixin {

    @WrapMethod(method = "find(Ljava/lang/Class;)Ljava/util/Collection;")
    private <S> Collection<S> coroutinemc$atomicFind(Class<S> type, Operation<Collection<S>> original) {
        if (!TickScheduler.isInGroupedTick() || EntityIndexSnapshot.isWarmedClass(type)) {
            return original.call(type);
        }
        synchronized (this) {
            return original.call(type);
        }
    }
}
