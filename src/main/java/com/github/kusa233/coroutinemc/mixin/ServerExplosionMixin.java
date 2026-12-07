package com.github.kusa233.coroutinemc.mixin;

import com.github.kusa233.coroutinemc.tick.TickScheduler;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.util.RandomSource;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.level.Explosion;
import net.minecraft.world.level.ExplosionDamageCalculator;
import net.minecraft.world.level.ServerExplosion;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.material.FluidState;
import net.minecraft.world.phys.Vec3;
import org.objectweb.asm.Opcodes;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Redirect;

import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;

/**
 * ServerExplosion reads the level's RandomSource through the RAW FIELD
 * ({@code this.level.random}, three sites: calculateExplodedPositions,
 * interactWithBlocks, createFire) instead of calling
 * {@code level.getRandom()}. That bypasses LevelMixin's worker-random
 * inject — the only accessor this mod controls. A TNT entity ticking inside
 * a coroutine group therefore touches the server thread's checked random
 * (C2ME wraps it with an owner check: "ThreadLocalRandom accessed from a
 * different thread") and the explosion crashes the worker.
 *
 * A field read cannot be expressed with @Inject/@WrapMethod (they wrap
 * method invocations, not getfield instructions), so this is the case the
 * project rule reserves @Redirect for. The handler simply routes the read
 * through {@code getRandom()} — which already carries all the logic: worker
 * inside a grouped tick gets the per-(phase, group) random stream, the
 * server thread gets the untouched vanilla field. Explosion randomness
 * keeps vanilla distributions either way.
 *
 * The explode() wrap below is a rate-limited diagnostic for the reported
 * "TNT on workers breaks no blocks" bug: every value the block-breaking
 * chain computes has been verified thread-equal (game rules, interaction
 * switch, ray attenuation, shouldBlockExplode), so if the symptom persists
 * the log names the exact inputs of a failing explosion — center state and
 * fluid, radius, interaction, destroyed count — instead of another blind
 * fix round.
 */
@Mixin(ServerExplosion.class)
public abstract class ServerExplosionMixin {

    @Shadow @Final private ServerLevel level;

    @Shadow @Final private Vec3 center;

    @Shadow @Final private float radius;

    @Shadow @Final private Explosion.BlockInteraction blockInteraction;

    @Redirect(
        method = {
            "calculateExplodedPositions",
            "interactWithBlocks",
            "createFire"
        },
        at = @At(
            value = "FIELD",
            target = "Lnet/minecraft/server/level/ServerLevel;random:Lnet/minecraft/util/RandomSource;",
            opcode = Opcodes.GETFIELD
        )
    )
    private RandomSource coroutinemc$workerExplosionRandom(ServerLevel level) {
        // getRandom() on a worker inside a grouped tick returns the private
        // worker stream (see LevelMixin); everywhere else it is vanilla's own
        // accessor returning this.random — identical to the redirected read.
        return level.getRandom();
    }

    @WrapMethod(method = "explode()I")
    private int coroutinemc$diagnoseExplosion(Operation<Integer> original) {
        int destroyed = original.call();
        // Log BOTH sides (worker and main thread): the open question is whether
        // worker TNT detonates at a different position than vanilla (physics
        // divergence) — diffing the two log lines settles it in one run.
        BlockPos centerPos = BlockPos.containing(this.center);
        TickScheduler.noteExplosion(
            this.center,
            this.radius,
            this.blockInteraction,
            destroyed,
            this.level.getBlockState(centerPos),
            this.level.getFluidState(centerPos)
        );
        return destroyed;
    }
}

