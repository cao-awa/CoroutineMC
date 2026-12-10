package com.github.kusa233.coroutinemc.mixin;

import net.minecraft.server.level.ServerLevel;
import net.minecraft.util.RandomSource;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.NaturalSpawner;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Redirect;

/**
 * NaturalSpawner reads the level's random FIELD directly (spawn rolls in
 * spawnCategoryForPosition, position rolls in getRandomPosWithin). The field
 * carries ThreadingDetector guarding; on a tick worker (chunk entity ticking
 * under async entities) that direct read both races the guard and shares
 * mutable state with the server thread's own weather/spawn rolls. Every read
 * is redirected through Level.getRandom(), which hands workers their
 * per-phase private stream instead (see TickScheduler.getWorkerRandom).
 *
 * @Redirect is the right tool: these are field reads, not invocations —
 * nothing for a @Wrap to wrap.
 */
@Mixin(NaturalSpawner.class)
public abstract class NaturalSpawnerMixin {

    @Redirect(
        method = {
            "spawnCategoryForPosition(Lnet/minecraft/world/entity/MobCategory;Lnet/minecraft/server/level/ServerLevel;Lnet/minecraft/world/level/chunk/ChunkAccess;Lnet/minecraft/core/BlockPos;Lnet/minecraft/world/level/NaturalSpawner$SpawnPredicate;Lnet/minecraft/world/level/NaturalSpawner$AfterSpawnCallback;)V"
        },
        at = @At(
            value = "FIELD",
            target = "Lnet/minecraft/server/level/ServerLevel;random:Lnet/minecraft/util/RandomSource;"
        )
    )
    private static RandomSource coroutinemc$spawnRandom(ServerLevel level) {
        return level.getRandom();
    }

    @Redirect(
        method = "getRandomPosWithin",
        at = @At(
            value = "FIELD",
            target = "Lnet/minecraft/world/level/Level;random:Lnet/minecraft/util/RandomSource;"
        )
    )
    private static RandomSource coroutinemc$positionRandom(Level level) {
        return level.getRandom();
    }

    @Redirect(
        method = "isValidSpawnPostitionForType",
        at = @At(
            value = "FIELD",
            target = "Lnet/minecraft/server/level/ServerLevel;random:Lnet/minecraft/util/RandomSource;"
        )
    )
    private static RandomSource coroutinemc$validSpawnRandom(ServerLevel level) {
        return level.getRandom();
    }
}
