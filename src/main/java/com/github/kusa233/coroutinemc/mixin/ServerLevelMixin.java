package com.github.kusa233.coroutinemc.mixin;

import com.github.kusa233.coroutinemc.tick.TickScheduler;
import net.minecraft.server.level.ServerLevel;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;

import java.util.function.BooleanSupplier;

/**
 * Publishes the level that is currently ticking on this thread, so
 * TickScheduler.runGrouped can find the chunk-system executors to pump while
 * its tick groups run on worker threads.
 */
@Mixin(ServerLevel.class)
public abstract class ServerLevelMixin {

    @Inject(method = "tick(Ljava/util/function/BooleanSupplier;)V", at = @At("HEAD"))
    private void coroutinemc$beginTick(BooleanSupplier hasTimeLeft, CallbackInfo cir) {
        TickScheduler.beginServerLevelTick((ServerLevel) (Object) this);
    }

    @Inject(method = "tick(Ljava/util/function/BooleanSupplier;)V", at = @At("RETURN"))
    private void coroutinemc$endTick(BooleanSupplier hasTimeLeft, CallbackInfo cir) {
        TickScheduler.endServerLevelTick();
    }

    /**
     * Lithium keeps a shared set of navigating mobs on the level and mutates
     * it from every path start/stop. Villager zombies starting navigation on
     * several workers at once corrupt that set; serialize the two mutators
     * while grouped ticks run. require = 0: silently skipped without lithium.
     */
    @WrapMethod(method = "lithium$setNavigationActive(Lnet/minecraft/world/entity/Mob;)V", require = 0)
    private void coroutinemc$atomicNavigationActive(net.minecraft.world.entity.Mob mob, Operation<Void> original) {
        if (!TickScheduler.isInGroupedTick()) {
            original.call(mob);
            return;
        }
        synchronized (this) {
            original.call(mob);
        }
    }

    @WrapMethod(method = "lithium$setNavigationInactive(Lnet/minecraft/world/entity/Mob;)V", require = 0)
    private void coroutinemc$atomicNavigationInactive(net.minecraft.world.entity.Mob mob, Operation<Void> original) {
        if (!TickScheduler.isInGroupedTick()) {
            original.call(mob);
            return;
        }
        synchronized (this) {
            original.call(mob);
        }
    }
}
