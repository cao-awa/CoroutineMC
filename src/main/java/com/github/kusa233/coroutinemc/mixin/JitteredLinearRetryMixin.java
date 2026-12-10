package com.github.kusa233.coroutinemc.mixin;

import com.github.kusa233.coroutinemc.tick.TickScheduler;
import net.minecraft.util.RandomSource;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;

import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;

/**
 * AcquirePoi's JitteredLinearRetry is created ONCE (the villager's first
 * brain run of the behavior) and stored in the brain's expiring memory; its
 * captured RandomSource is rolled on EVERY later retry attempt. The capture
 * context and the roll context are not the same thread: during the settle
 * window (or any serial mode) the first brain run happens on the SERVER
 * thread — the capture grabs the level's ThreadingDetector-guarded random —
 * and once entity phases parallelize, later retries roll it on a WORKER:
 * C2ME's async catcher fires ("ThreadLocalRandom accessed from a different
 * thread", AcquirePoi$JitteredLinearRetry.markAttempt).
 *
 * The fix is local to the roll: on a worker inside a grouped tick the
 * attempt uses the phase's private per-worker stream instead of the captured
 * field (same distribution: nextInt(40)); on the server thread the captured
 * field stays exactly vanilla. A defensive unguarded fallback covers a
 * worker outside any phase (should not happen for brains, but a crash is
 * worse than a distribution-identical substitution).
 */
@Mixin(targets = "net.minecraft.world.entity.ai.behavior.AcquirePoi$JitteredLinearRetry")
public abstract class JitteredLinearRetryMixin {

    @Shadow
    private RandomSource random;

    @Shadow
    private long previousAttemptTimestamp;

    @Shadow
    private long nextScheduledAttemptTimestamp;

    @Shadow
    private int currentDelay;

    @WrapMethod(method = "markAttempt(J)V")
    private void coroutinemc$workerSafeMarkAttempt(long gameTime, Operation<Void> original) {
        if (!TickScheduler.isWorkerTickThread()) {
            original.call(gameTime);
            return;
        }
        RandomSource phase = TickScheduler.getWorkerRandom();
        RandomSource roll = phase != null ? phase : this.random;
        // Vanilla markAttempt, verbatim:
        this.previousAttemptTimestamp = gameTime;
        this.currentDelay = Math.min(this.currentDelay + roll.nextInt(40) + 40, 400);
        this.nextScheduledAttemptTimestamp = gameTime + this.currentDelay;
    }
}
