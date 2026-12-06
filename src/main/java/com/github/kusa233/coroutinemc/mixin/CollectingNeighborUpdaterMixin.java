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
 * single-threaded. Block entity ticks (pistons!) run on several workers and
 * their setBlock/neighborChanged cascades mutate this queue concurrently —
 * a data race that corrupts the stack and silently drops neighbor updates
 * (stuck piston machines). While grouped ticks run, every entry point is
 * serialized on the updater itself; nested cascades re-enter on the same
 * thread, which a plain synchronized handles.
 */
@Mixin(CollectingNeighborUpdater.class)
public abstract class CollectingNeighborUpdaterMixin {

    @WrapMethod(method = "shapeUpdate(Lnet/minecraft/core/Direction;Lnet/minecraft/world/level/block/state/BlockState;Lnet/minecraft/core/BlockPos;Lnet/minecraft/core/BlockPos;II)V")
    private void coroutinemc$lockedShapeUpdate(Direction direction, BlockState state, BlockPos pos, BlockPos offset, int flags, int left, Operation<Void> original) {
        if (!TickScheduler.isInGroupedTick()) {
            original.call(direction, state, pos, offset, flags, left);
            return;
        }
        synchronized (this) {
            original.call(direction, state, pos, offset, flags, left);
        }
    }

    @WrapMethod(method = "neighborChanged(Lnet/minecraft/core/BlockPos;Lnet/minecraft/world/level/block/Block;Lnet/minecraft/world/level/redstone/Orientation;)V")
    private void coroutinemc$lockedNeighborChanged(BlockPos pos, Block block, Orientation orientation, Operation<Void> original) {
        if (!TickScheduler.isInGroupedTick()) {
            original.call(pos, block, orientation);
            return;
        }
        synchronized (this) {
            original.call(pos, block, orientation);
        }
    }

    @WrapMethod(method = "neighborChanged(Lnet/minecraft/world/level/block/state/BlockState;Lnet/minecraft/core/BlockPos;Lnet/minecraft/world/level/block/Block;Lnet/minecraft/world/level/redstone/Orientation;Z)V")
    private void coroutinemc$lockedNeighborChangedState(BlockState state, BlockPos pos, Block block, Orientation orientation, boolean fromRestone, Operation<Void> original) {
        if (!TickScheduler.isInGroupedTick()) {
            original.call(state, pos, block, orientation, fromRestone);
            return;
        }
        synchronized (this) {
            original.call(state, pos, block, orientation, fromRestone);
        }
    }

    @WrapMethod(method = "updateNeighborsAtExceptFromFacing(Lnet/minecraft/core/BlockPos;Lnet/minecraft/world/level/block/Block;Lnet/minecraft/core/Direction;Lnet/minecraft/world/level/redstone/Orientation;)V")
    private void coroutinemc$lockedUpdateNeighborsExcept(BlockPos pos, Block block, Direction direction, Orientation orientation, Operation<Void> original) {
        if (!TickScheduler.isInGroupedTick()) {
            original.call(pos, block, direction, orientation);
            return;
        }
        synchronized (this) {
            original.call(pos, block, direction, orientation);
        }
    }
}
