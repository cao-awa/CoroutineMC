package com.github.kusa233.coroutinemc.mixin;

import com.github.kusa233.coroutinemc.tick.TickScheduler;
import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import net.minecraft.core.BlockPos;
import net.minecraft.world.ticks.LevelTicks;
import net.minecraft.world.ticks.ScheduledTick;
import org.spongepowered.asm.mixin.Mixin;

/**
 * Scheduled block/fluid ticks are stored in non-thread-safe fastutil maps and
 * open-addressing sets inside {@link LevelTicks} and {@code LevelChunkTicks}.
 *
 * During grouped entity ticks (especially when {@code atomic_chunk_tick=false}
 * splits entities sharing a chunk across workers), concurrent calls to
 * {@code BasePressurePlateBlock.checkPressed} / {@code entityInside} / AI
 * schedule ticks into the same {@code LevelChunkTicks}, corrupting its
 * {@code ObjectOpenCustomHashSet} (crashing on {@code add}/{@code rehash} or
 * on the main thread's {@code poll} next tick) and dropping pressure-plate
 * reset ticks.
 *
 * Defer worker-side schedules to the phase-end drain on the server thread
 * (matching {@code LevelMixin.setBlock}), snapshotting any mutable
 * {@link BlockPos} before leaving the worker frame.
 */
@Mixin(LevelTicks.class)
public abstract class LevelTicksMixin<T> {

    @WrapMethod(method = "schedule(Lnet/minecraft/world/ticks/ScheduledTick;)V")
    private void coroutinemc$deferredSchedule(ScheduledTick<T> tick, Operation<Void> original) {
        if (!TickScheduler.isInGroupedTick() || TickScheduler.isServerTickThread()) {
            original.call(tick);
            return;
        }
        BlockPos pos = tick.pos();
        BlockPos immutablePos = pos.immutable();
        ScheduledTick<T> snapshot = immutablePos == pos
                ? tick
                : new ScheduledTick<>(tick.type(), immutablePos, tick.triggerTick(), tick.priority(), tick.subTickOrder());
        TickScheduler.deferMainThreadWork(() -> original.call(snapshot));
    }
}
