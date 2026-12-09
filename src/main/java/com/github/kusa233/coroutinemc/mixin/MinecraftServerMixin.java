package com.github.kusa233.coroutinemc.mixin;

import com.github.kusa233.coroutinemc.tick.TickScheduler;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Redirect;

import java.util.function.BooleanSupplier;

/**
 * Parallel dimensions: vanilla tickChildren runs level.tick() for every
 * loaded level sequentially on the server thread. Two redirects re-shape
 * that segment:
 *
 *  1. level.tick dispatch — the overworld still ticks synchronously ON the
 *     server thread (vanilla's main-world assumptions elsewhere keep
 *     holding), every other level is dispatched to its dedicated daemon
 *     thread and the call returns immediately. The loop body becomes
 *     non-blocking for non-overworld levels, so all dimensions overlap.
 *
 *  2. tickConnection anchor — the first statement after the levels loop.
 *     Redirecting it lets the server thread JOIN all dimension threads
 *     before the post-loop segment (connection, players, debugSubscribers…)
 *     runs, preserving tickChildren's sequential semantics from the outside:
 *     every level ticked exactly once, the whole segment an atomic barrier.
 *
 * Redirects (not @Inject/@WrapOperation) because both replacements change
 * WHERE/WHEN the work runs, not just wrap it — and the dimension driver
 * re-enters the same call sites, which a stateless wrap could not handle.
 *
 * Loader races (levels added/removed mid-tick): the driver snapshots the
 * pending-dispatch list when the first level arrives; a level created after
 * the first dispatch this tick is simply not in the list (it ticks from the
 * next tick), and an unloading level finishes its last submitted tick
 * normally — the server's removal path runs after tickChildren, under the
 * join, so no dimension thread ever touches a removed level. The per-level
 * thread map is only mutated on the server thread between joined passes.
 */
@Mixin(MinecraftServer.class)
public abstract class MinecraftServerMixin {

    @Shadow
    protected abstract void tickConnection();

    @Redirect(
        method = "tickChildren(Ljava/util/function/BooleanSupplier;)V",
        at = @At(
            value = "INVOKE",
            target = "Lnet/minecraft/server/level/ServerLevel;tick(Ljava/util/function/BooleanSupplier;)V"
        )
    )
    private void coroutinemc$dispatchLevelTick(ServerLevel level, BooleanSupplier hasTimeLeft) {
        TickScheduler.dispatchLevelTick(level, hasTimeLeft);
    }

    @Redirect(
        method = "tickChildren(Ljava/util/function/BooleanSupplier;)V",
        at = @At(
            value = "INVOKE",
            target = "Lnet/minecraft/server/MinecraftServer;tickConnection()V"
        )
    )
    private void coroutinemc$joinDimensionTicks(MinecraftServer server) {
        // Barrier: by the time the loop has walked every level, the overworld
        // has ticked (synchronously, inside the loop) and every other
        // dimension is running or finished on its thread. Join them all
        // HERE — before the post-loop segment — so tickChildren still
        // behaves like one atomic pass over all levels.
        TickScheduler.joinLevelTicks();
        this.tickConnection();
    }
}
