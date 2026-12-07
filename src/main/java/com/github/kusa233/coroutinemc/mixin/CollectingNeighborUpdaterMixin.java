package com.github.kusa233.coroutinemc.mixin;

import com.github.kusa233.coroutinemc.tick.TickScheduler;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.redstone.CollectingNeighborUpdater;
import net.minecraft.world.level.redstone.Orientation;
import org.spongepowered.asm.mixin.Mixin;

import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;

/**
 * The neighbor-update queue is a shared ArrayDeque that vanilla assumes is
 * single-threaded. Vanilla's protocol (26.3 bytecode) is airtight on ONE
 * thread: addAndRun only calls runUpdates at the outermost level (count==0),
 * runUpdates peeks the top, runs its step, and pops — so a pop can only hit an
 * empty deque if a SECOND thread interleaved between the peek and the pop
 * (vanilla's exception handler clears everything, so a thrown cascade leaves
 * clean state).
 *
 * This mod owns two windows where such a second thread can exist:
 *  - the grouped tick itself (worker cascades), and
 *  - the deferred drain, which replays worker setBlocks as fresh top-level
 *    cascades. The drain runs after the groups join — but it replays
 *    captured Update operations while late work (a still-draining worker
 *    path, a pumped executor task) can still touch the same updater.
 *    Uncovered, an interleaved entry corrupts the deque: the cascade peeks
 *    an entry, the foreign thread's exception path CLEARS the deque, and
 *    the pop throws NoSuchElementException — exactly the crash seen when a
 *    piston machine (stone generator) starts and replays dozens of block
 *    writes back-to-back.
 *
 * Both windows therefore serialize every entry point on the updater itself.
 * The drain is serial anyway, so its monitor is uncontended; nested cascades
 * re-enter on the same thread, which a plain synchronized handles. Outside
 * both windows the vanilla implementation runs untouched.
 *
 * A non-server thread entering during the drain window is additionally
 * reported once per window (rate-limited): in a correct world it never
 * happens, and if it does, the warn names the culprit instead of leaving a
 * bare NoSuchElementException.
 */
@Mixin(CollectingNeighborUpdater.class)
public abstract class CollectingNeighborUpdaterMixin {

    /** True while the updater must be serialized (grouped tick or drain window). */
    private static boolean coroutinemc$needsSerialization() {
        return TickScheduler.isInGroupedTick() || TickScheduler.isDrainingMainThreadWork();
    }

    /** During the drain window only the server thread may enter legitimately. */
    private static boolean coroutinemc$foreignDrainEntry() {
        return TickScheduler.isDrainingMainThreadWork() && !TickScheduler.isServerTickThread();
    }

    @WrapMethod(method = "shapeUpdate(Lnet/minecraft/core/Direction;Lnet/minecraft/world/level/block/state/BlockState;Lnet/minecraft/core/BlockPos;Lnet/minecraft/core/BlockPos;II)V")
    private void coroutinemc$lockedShapeUpdate(Direction direction, BlockState state, BlockPos pos, BlockPos offset, int flags, int left, Operation<Void> original) {
        if (!coroutinemc$needsSerialization()) {
            original.call(direction, state, pos, offset, flags, left);
            return;
        }
        if (coroutinemc$foreignDrainEntry()) {
            TickScheduler.warnForeignUpdaterEntry();
        }
        synchronized (this) {
            original.call(direction, state, pos, offset, flags, left);
        }
    }

    @WrapMethod(method = "neighborChanged(Lnet/minecraft/core/BlockPos;Lnet/minecraft/world/level/block/Block;Lnet/minecraft/world/level/redstone/Orientation;)V")
    private void coroutinemc$lockedNeighborChanged(BlockPos pos, Block block, Orientation orientation, Operation<Void> original) {
        if (!coroutinemc$needsSerialization()) {
            original.call(pos, block, orientation);
            return;
        }
        if (coroutinemc$foreignDrainEntry()) {
            TickScheduler.warnForeignUpdaterEntry();
        }
        synchronized (this) {
            original.call(pos, block, orientation);
        }
    }

    @WrapMethod(method = "neighborChanged(Lnet/minecraft/world/level/block/state/BlockState;Lnet/minecraft/core/BlockPos;Lnet/minecraft/world/level/block/Block;Lnet/minecraft/world/level/redstone/Orientation;Z)V")
    private void coroutinemc$lockedNeighborChangedState(BlockState state, BlockPos pos, Block block, Orientation orientation, boolean fromRestone, Operation<Void> original) {
        if (!coroutinemc$needsSerialization()) {
            original.call(state, pos, block, orientation, fromRestone);
            return;
        }
        if (coroutinemc$foreignDrainEntry()) {
            TickScheduler.warnForeignUpdaterEntry();
        }
        synchronized (this) {
            original.call(state, pos, block, orientation, fromRestone);
        }
    }

    @WrapMethod(method = "updateNeighborsAtExceptFromFacing(Lnet/minecraft/core/BlockPos;Lnet/minecraft/world/level/block/Block;Lnet/minecraft/core/Direction;Lnet/minecraft/world/level/redstone/Orientation;)V")
    private void coroutinemc$lockedUpdateNeighborsExcept(BlockPos pos, Block block, Direction direction, Orientation orientation, Operation<Void> original) {
        if (!coroutinemc$needsSerialization()) {
            original.call(pos, block, direction, orientation);
            return;
        }
        if (coroutinemc$foreignDrainEntry()) {
            TickScheduler.warnForeignUpdaterEntry();
        }
        synchronized (this) {
            original.call(pos, block, direction, orientation);
        }
    }
}
