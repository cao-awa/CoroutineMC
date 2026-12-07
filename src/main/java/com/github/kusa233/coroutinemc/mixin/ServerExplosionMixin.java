package com.github.kusa233.coroutinemc.mixin;

import net.minecraft.server.level.ServerLevel;
import net.minecraft.util.RandomSource;
import net.minecraft.world.level.ServerExplosion;
import org.objectweb.asm.Opcodes;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Redirect;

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
 */
@Mixin(ServerExplosion.class)
public abstract class ServerExplosionMixin {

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
}
