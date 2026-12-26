package com.github.kusa233.coroutinemc.mixin;

import com.github.kusa233.coroutinemc.tick.TickScheduler;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.vehicle.boat.AbstractBoat;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;

/**
 * In {@link AbstractBoat#tick()}, boats pull nearby unmounted living entities
 * aboard by calling {@code entity.startRiding(this)}. When
 * {@code atomic_chunk_tick=false} splits overlapping boats and mobs across
 * workers, two boats can race past {@code !entity.isPassenger()} and steal the
 * same mob mid-tick — crashing either inside {@code addPassenger} or inside
 * the mob's own {@code rideTick -> getControlledVehicle} while its
 * {@code vehicle} field is temporarily cleared.
 *
 * Deferring worker-side boat pickup mounts to the phase-end drain runs them
 * sequentially on the server thread after all entity ticks complete, matching
 * vanilla's "first boat wins, second boat sees isPassenger()==true" semantics.
 */
@Mixin(AbstractBoat.class)
public abstract class AbstractBoatMixin {

    @Shadow
    protected abstract int getMaxPassengers();

    @Shadow
    public abstract boolean hasEnoughSpaceFor(Entity entity);

    @WrapOperation(
            method = "tick()V",
            at = @At(
                    value = "INVOKE",
                    target = "Lnet/minecraft/world/entity/Entity;startRiding(Lnet/minecraft/world/entity/Entity;)Z"
            )
    )
    private boolean coroutinemc$deferBoatPickup(Entity passenger, Entity vehicle, Operation<Boolean> original) {
        if (!TickScheduler.isInGroupedTick() || TickScheduler.isServerTickThread()) {
            return original.call(passenger, vehicle);
        }
        AbstractBoat self = (AbstractBoat) (Object) this;
        TickScheduler.deferMainThreadWork(() -> {
            if (passenger.isRemoved() || self.isRemoved()) {
                return;
            }
            if (passenger.isPassenger() || self.getPassengers().size() >= this.getMaxPassengers()) {
                return;
            }
            if (!this.hasEnoughSpaceFor(passenger)) {
                return;
            }
            original.call(passenger, vehicle);
        });
        return false;
    }
}
