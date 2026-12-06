package com.github.kusa233.coroutinemc.mixin;

import com.github.kusa233.coroutinemc.tick.TickScheduler;
import it.unimi.dsi.fastutil.ints.Int2ObjectMap;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.level.entity.EntityTickList;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

import java.util.ArrayList;
import java.util.List;
import java.util.function.Consumer;

/**
 * Parallelizes the server entity tick loop.
 *
 * Vanilla's {@code ServerLevel.tick} drives entity ticking through
 * {@link EntityTickList#forEach(Consumer)}; the consumer it passes performs
 * every vanilla check (frozen entity, despawn, ticking-range, vehicle
 * re-mounting, guardEntityTick crash handling) per entity.
 *
 * This mixin only intercepts the iteration itself: the entity set is snapshotted
 * under the vanilla "iterated" freeze protocol, split into count-balanced
 * coroutine groups, and the *unmodified vanilla consumer* is applied per entity
 * inside each group. The server thread joins all groups before the tick
 * continues.
 */
@Mixin(EntityTickList.class)
public abstract class EntityTickListMixin {

    @Shadow
    private Int2ObjectMap<Entity> active;

    @Shadow
    private Int2ObjectMap<Entity> passive;

    @Shadow
    private Int2ObjectMap<Entity> iterated;

    @Inject(method = "forEach(Ljava/util/function/Consumer;)V", at = @At("HEAD"), cancellable = true)
    private void coroutinemc$forEach(Consumer<Entity> vanilla, CallbackInfo cir) {
        // Only parallelize server levels mid-tick. EntityTickList is also used
        // by ClientLevel, whose ticking must stay on the render thread.
        if (!TickScheduler.getAsyncEntities() || !TickScheduler.isInsideServerLevelTick()) {
            return; // vanilla loop, untouched
        }
        cir.cancel();
        List<Entity> frozen;
        synchronized (TickScheduler.LOCK) {
            if (this.iterated != null) {
                throw new UnsupportedOperationException("Only one concurrent iteration supported");
            }
            // Vanilla protocol: mark the map under iteration so that add/remove
            // performed by entity ticks swap to a fresh map instead of mutating it.
            this.iterated = this.active;
            frozen = new ArrayList<>(this.active.values());
        }
        try {
            // Players stay on the server thread and take the untouched vanilla
            // path: their tick drives chunk/network state machines (packet
            // listener timers, game mode, spectator chunk move) that assume
            // main-thread access.
            List<Entity> grouped = new ArrayList<>(frozen.size());
            for (int i = 0; i < frozen.size(); i++) {
                Entity entity = frozen.get(i);
                if (entity instanceof ServerPlayer) {
                    vanilla.accept(entity);
                } else {
                    grouped.add(entity);
                }
            }
            if (!grouped.isEmpty()) {
                TickScheduler.runGrouped(grouped, entity -> entity.chunkPosition().pack(), vanilla::accept);
            }
        } finally {
            synchronized (TickScheduler.LOCK) {
                this.iterated = null;
            }
        }
    }

    /**
     * Entity add/remove/contains are driven from worker threads while entity
     * groups tick concurrently. During that window we replicate vanilla logic
     * under the shared lock; outside of it (single-threaded phases) the vanilla
     * method body runs unchanged.
     */
    @Inject(method = "add(Lnet/minecraft/world/entity/Entity;)V", at = @At("HEAD"), cancellable = true)
    private void coroutinemc$add(Entity entity, CallbackInfo cir) {
        if (!TickScheduler.getInGroupedTick()) {
            return;
        }
        cir.cancel();
        synchronized (TickScheduler.LOCK) {
            this.coroutinemc$swapIfIterating();
            this.active.put(entity.getId(), entity);
        }
    }

    @Inject(method = "remove(Lnet/minecraft/world/entity/Entity;)V", at = @At("HEAD"), cancellable = true)
    private void coroutinemc$remove(Entity entity, CallbackInfo cir) {
        if (!TickScheduler.getInGroupedTick()) {
            return;
        }
        cir.cancel();
        synchronized (TickScheduler.LOCK) {
            this.coroutinemc$swapIfIterating();
            this.active.remove(entity.getId());
        }
    }

    @Inject(method = "contains(Lnet/minecraft/world/entity/Entity;)Z", at = @At("HEAD"), cancellable = true)
    private void coroutinemc$contains(Entity entity, CallbackInfoReturnable<Boolean> cir) {
        if (!TickScheduler.getInGroupedTick()) {
            return;
        }
        cir.cancel();
        synchronized (TickScheduler.LOCK) {
            cir.setReturnValue(this.active.containsKey(entity.getId()));
        }
    }

    /** Verbatim replication of vanilla {@code ensureActiveIsNotIterated()}. */
    private void coroutinemc$swapIfIterating() {
        if (this.iterated == this.active) {
            Int2ObjectMap<Entity> activeMap = this.active;
            Int2ObjectMap<Entity> passiveMap = this.passive;
            passiveMap.clear();
            for (Int2ObjectMap.Entry<Entity> entry : activeMap.int2ObjectEntrySet()) {
                passiveMap.put(entry.getIntKey(), entry.getValue());
            }
            this.active = passiveMap;
            this.passive = activeMap;
        }
    }
}
