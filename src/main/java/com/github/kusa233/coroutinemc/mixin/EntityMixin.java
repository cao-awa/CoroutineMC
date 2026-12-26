package com.github.kusa233.coroutinemc.mixin;

import com.github.kusa233.coroutinemc.tick.TickScheduler;
import net.minecraft.util.RandomSource;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.level.block.state.BlockState;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;

import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;

/**
 * Entity.inBlockState is a lazily cached field that vanilla invalidates (sets
 * to null) while the entity moves. With entity groups ticking on several
 * workers, one worker can read the field during another worker's move — the
 * null window — and NPE (e.g. LivingEntity.onClimbable from a push check).
 * During grouped ticks a null result is recomputed directly instead of
 * returned.
 */
@Mixin(Entity.class)
public abstract class EntityMixin {

    @WrapMethod(method = "getInBlockState()Lnet/minecraft/world/level/block/state/BlockState;")
    private BlockState coroutinemc$stableInBlockState(Operation<BlockState> original) {
        BlockState state = original.call();
        if (state != null || !TickScheduler.isInGroupedTick()) {
            return state;
        }
        Entity self = (Entity) (Object) this;
        return self.level().getBlockState(self.blockPosition());
    }

    @WrapMethod(method = "getBlockStateOnLegacy()Lnet/minecraft/world/level/block/state/BlockState;")
    private BlockState coroutinemc$stableBlockStateOnLegacy(Operation<BlockState> original) {
        BlockState state = original.call();
        if (state != null || !TickScheduler.isInGroupedTick()) {
            return state;
        }
        Entity self = (Entity) (Object) this;
        return self.level().getBlockState(self.blockPosition());
    }

    /**
     * Entity.random is created by RandomSource.create(), a LegacyRandomSource
     * whose ThreadingDetector throws as soon as two threads advance it at the
     * same time (the CAS on the seed fails). Entities reach into each other's
     * random across group boundaries (Pufferfish.touch -> Zombie.hurtServer ->
     * playHurtSound -> getVoicePitch) while the victim's own group keeps
     * ticking it on another worker, so every entity gets a thread-safe source
     * instead. It is seeded the same way (generateUniqueSeed) and vanilla
     * already uses this implementation for Level.soundSeedGenerator.
     */
    @WrapOperation(
            method = "<init>(Lnet/minecraft/world/entity/EntityType;Lnet/minecraft/world/level/Level;)V",
            at = @At(
                    value = "INVOKE",
                    target = "Lnet/minecraft/util/RandomSource;create()Lnet/minecraft/util/RandomSource;"
            )
    )
    private static RandomSource coroutinemc$threadSafeEntityRandom(Operation<RandomSource> original) {
        return RandomSource.createThreadSafe();
    }

    /**
     * Riding mutations touch both the passenger's {@code vehicle} field and
     * the vehicle's {@code passengers} list with strict mutual-consistency
     * assertions in {@code addPassenger}/{@code removePassenger}. When
     * {@code atomic_chunk_tick=false} splits nearby boats/entities across
     * workers, two boats can race to call {@code sheep.startRiding(...)} and
     * crash with {@code IllegalStateException: Use x.startRiding(y)}.
     *
     * Serialize all riding-graph mutations on a dedicated monitor during
     * grouped ticks so {@code vehicle} and {@code passengers} always stay in
     * lockstep without risking lock-order cycles with {@code TickScheduler.LOCK}.
     */
    @WrapMethod(method = "startRiding(Lnet/minecraft/world/entity/Entity;ZZ)Z")
    private boolean coroutinemc$syncStartRiding(Entity vehicle, boolean force, boolean sendGameEvent, Operation<Boolean> original) {
        if (!TickScheduler.isInGroupedTick()) {
            return original.call(vehicle, force, sendGameEvent);
        }
        synchronized (TickScheduler.RIDING_LOCK) {
            return original.call(vehicle, force, sendGameEvent);
        }
    }

    @WrapMethod(method = "removeVehicle()V")
    private void coroutinemc$syncRemoveVehicle(Operation<Void> original) {
        if (!TickScheduler.isInGroupedTick()) {
            original.call();
            return;
        }
        synchronized (TickScheduler.RIDING_LOCK) {
            original.call();
        }
    }

    @WrapMethod(method = "ejectPassengers()V")
    private void coroutinemc$syncEjectPassengers(Operation<Void> original) {
        if (!TickScheduler.isInGroupedTick()) {
            original.call();
            return;
        }
        synchronized (TickScheduler.RIDING_LOCK) {
            original.call();
        }
    }

    @WrapMethod(method = "addPassenger(Lnet/minecraft/world/entity/Entity;)V")
    private void coroutinemc$syncAddPassenger(Entity passenger, Operation<Void> original) {
        if (!TickScheduler.isInGroupedTick()) {
            original.call(passenger);
            return;
        }
        synchronized (TickScheduler.RIDING_LOCK) {
            original.call(passenger);
        }
    }

    @WrapMethod(method = "removePassenger(Lnet/minecraft/world/entity/Entity;)V")
    private void coroutinemc$syncRemovePassenger(Entity passenger, Operation<Void> original) {
        if (!TickScheduler.isInGroupedTick()) {
            original.call(passenger);
            return;
        }
        synchronized (TickScheduler.RIDING_LOCK) {
            original.call(passenger);
        }
    }

    @WrapMethod(method = "getControlledVehicle()Lnet/minecraft/world/entity/Entity;")
    private Entity coroutinemc$safeGetControlledVehicle(Operation<Entity> original) {
        if (!TickScheduler.isInGroupedTick()) {
            return original.call();
        }
        synchronized (TickScheduler.RIDING_LOCK) {
            return original.call();
        }
    }
}
