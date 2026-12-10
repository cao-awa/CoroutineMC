package com.github.kusa233.coroutinemc.mixin;

import net.minecraft.util.RandomSource;
import net.minecraft.world.level.BaseSpawner;
import net.minecraft.world.level.Level;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Redirect;

/**
 * BaseSpawner.delay reads the level's random FIELD directly (spawner delay
 * reroll). Spawner block entities tick on workers under async block entities
 * (and even under async entities a spawner's chunk tick can hop), and the
 * field's ThreadingDetector then fires on the cross-thread use. Redirect the
 * read through Level.getRandom() so the worker context receives its private
 * per-phase stream (see TickScheduler.getWorkerRandom).
 */
@Mixin(BaseSpawner.class)
public abstract class BaseSpawnerMixin {

    @Redirect(
        method = "delay",
        at = @At(
            value = "FIELD",
            target = "Lnet/minecraft/world/level/Level;random:Lnet/minecraft/util/RandomSource;"
        )
    )
    private RandomSource coroutinemc$delayRandom(Level level) {
        return level.getRandom();
    }
}
