package com.github.kusa233.coroutinemc.mixin;

import com.github.kusa233.coroutinemc.tick.TickScheduler;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.item.PrimedTnt;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.phys.Vec3;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Movement trace for worker-side primed TNT (first three ticks of each
 * entity): the explosion diagnostics proved worker TNT detonates at its
 * SPAWN height inside the lava (Y identical to 14 decimals across entities)
 * while vanilla's falls seven blocks to the dry working spot — so the
 * entity's per-tick movement is the divergence. Head and tail of tick()
 * are logged with position, delta movement, collision flags, and the block
 * state at the entity's own position in BOTH views (Level.getBlockState —
 * what our overlay inject serves — and the raw chunk section read — what
 * lithium's collision sweeper consumes). One machine run with async
 * entities on then shows whether move() clamps (stateHere solid in one
 * view?), gravity never applies (delta zero at head?), or the sink is
 * merely slower.
 */
@Mixin(PrimedTnt.class)
public abstract class PrimedTntMixin {

    @Inject(method = "tick()V", at = @At("HEAD"))
    private void coroutinemc$traceTickHead(CallbackInfo ci) {
        coroutinemc$trace(true);
    }

    @Inject(method = "tick()V", at = @At("TAIL"))
    private void coroutinemc$traceTickTail(CallbackInfo ci) {
        coroutinemc$trace(false);
    }

    private void coroutinemc$trace(boolean head) {
        Entity self = (Entity) (Object) this;
        if (!TickScheduler.isWorkerTickThread()) {
            return;
        }
        // First three ticks (spawn pop + fall start) and every eighth tick
        // after that: the earlier trace proved movement starts normally, so
        // the stall — worker TNT detonates at spawn height — happens
        // somewhere along the descent. This window covers the whole fall.
        if (self.tickCount > 2 && (self.tickCount & 7) != 0) {
            return;
        }
        PrimedTnt tnt = (PrimedTnt) (Object) this;
        ServerLevel level = (ServerLevel) self.level();
        BlockPos here = BlockPos.containing(self.getX(), self.getY(), self.getZ());
        // Level view (goes through our overlay inject) …
        BlockState levelView = level.getBlockState(here);
        // … and the raw chunk view (what block collision actually consumes).
        BlockState rawView;
        LevelChunk chunk = level.getChunkSource().getChunkNow(here.getX() >> 4, here.getZ() >> 4);
        rawView = chunk != null ? chunk.getBlockState(here) : null;
        Vec3 delta = self.getDeltaMovement();
        TickScheduler.notePrimedTntTrace(
            tnt.getFuse(),
            self.tickCount,
            head,
            self.getX(), self.getY(), self.getZ(),
            delta.x, delta.y, delta.z,
            self.onGround(),
            self.verticalCollision,
            levelView,
            rawView
        );
    }
}
