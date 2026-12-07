package com.github.kusa233.coroutinemc.mixin;

import com.github.kusa233.coroutinemc.tick.EntityIndexSnapshot;
import com.github.kusa233.coroutinemc.tick.TickScheduler;
import net.minecraft.util.AbortableIterationConsumer;
import net.minecraft.world.level.entity.EntitySection;
import net.minecraft.world.level.entity.EntitySectionStorage;
import net.minecraft.world.level.entity.EntityTypeTest;
import net.minecraft.world.phys.AABB;
import org.spongepowered.asm.mixin.Mixin;

import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;

import java.util.stream.LongStream;
import java.util.stream.Stream;

/**
 * The read side of the level's entity spatial index. Vanilla's fastutil
 * trees are not thread-safe; with entity groups ticking on several workers
 * a plain lock around these reads becomes the dominant cost of the whole
 * tick (tens of thousands of contended acquisitions per tick, plus reader/
 * writer stalls reaching 100ms+). Instead, TickScheduler captures an
 * immutable [EntityIndexSnapshot] on the server thread once per phase, and
 * all reads during a grouped tick — worker or barrier pump — are served
 * from that snapshot without any synchronization. Outside grouped ticks the
 * vanilla implementation runs untouched.
 *
 * Box queries whose AABB pokes OUT of the snapshot's capture ring fall back
 * to the vanilla path (a hop to the main thread): the ring only copied
 * sections inside it, so serving such a box from the snapshot would
 * silently drop every entity in the un-copied part — structure checks and
 * cross-chunk searches would get a wrong answer with no error and no log.
 * One hop costs microseconds; a wrong answer is invisible.
 */
@SuppressWarnings({"unchecked", "rawtypes"})
@Mixin(EntitySectionStorage.class)
public abstract class EntitySectionStorageMixin {

    @WrapMethod(method = "getEntities(Lnet/minecraft/world/phys/AABB;Lnet/minecraft/util/AbortableIterationConsumer;)V")
    private void coroutinemc$snapshotGetEntities(AABB box, AbortableIterationConsumer consumer, Operation<Void> original) {
        EntityIndexSnapshot snapshot = TickScheduler.getEntityIndexSnapshot();
        if (snapshot == null || !snapshot.isBoxFullyInsideRing(box)) {
            original.call(box, consumer);
            return;
        }
        snapshot.getEntities(box, consumer);
    }

    @WrapMethod(method = "getEntities(Lnet/minecraft/world/level/entity/EntityTypeTest;Lnet/minecraft/world/phys/AABB;Lnet/minecraft/util/AbortableIterationConsumer;)V")
    private void coroutinemc$snapshotGetEntitiesTyped(EntityTypeTest type, AABB box, AbortableIterationConsumer consumer, Operation<Void> original) {
        EntityIndexSnapshot snapshot = TickScheduler.getEntityIndexSnapshot();
        if (snapshot == null || !snapshot.isBoxFullyInsideRing(box)) {
            original.call(type, box, consumer);
            return;
        }
        snapshot.getEntities(type, box, consumer);
    }

    @WrapMethod(method = "forEachAccessibleNonEmptySection(Lnet/minecraft/world/phys/AABB;Lnet/minecraft/util/AbortableIterationConsumer;)V")
    private void coroutinemc$snapshotForEachSection(AABB box, AbortableIterationConsumer consumer, Operation<Void> original) {
        EntityIndexSnapshot snapshot = TickScheduler.getEntityIndexSnapshot();
        if (snapshot == null || !snapshot.isBoxFullyInsideRing(box)) {
            original.call(box, consumer);
            return;
        }
        snapshot.forEachAccessibleNonEmptySection(box, consumer);
    }

    @WrapMethod(method = "getSection(J)Lnet/minecraft/world/level/entity/EntitySection;")
    private EntitySection coroutinemc$snapshotGetSection(long key, Operation<EntitySection> original) {
        EntityIndexSnapshot snapshot = TickScheduler.getEntityIndexSnapshot();
        if (snapshot == null) {
            return original.call(key);
        }
        return snapshot.getSection(key);
    }

    @WrapMethod(method = "getExistingSectionsInChunk(J)Ljava/util/stream/Stream;")
    private Stream<EntitySection> coroutinemc$snapshotSectionsInChunk(long chunkKey, Operation<Stream<EntitySection>> original) {
        EntityIndexSnapshot snapshot = TickScheduler.getEntityIndexSnapshot();
        if (snapshot == null) {
            return original.call(chunkKey);
        }
        return (Stream<EntitySection>) (Stream<?>) snapshot.getExistingSectionsInChunk(chunkKey).stream();
    }

    @WrapMethod(method = "getExistingSectionPositionsInChunk(J)Ljava/util/stream/LongStream;")
    private LongStream coroutinemc$snapshotSectionPositions(long chunkKey, Operation<LongStream> original) {
        EntityIndexSnapshot snapshot = TickScheduler.getEntityIndexSnapshot();
        if (snapshot == null) {
            return original.call(chunkKey);
        }
        return snapshot.getExistingSectionPositionsInChunk(chunkKey);
    }

    @WrapMethod(method = "getAllChunksWithExistingSections()Lit/unimi/dsi/fastutil/longs/LongSet;")
    private it.unimi.dsi.fastutil.longs.LongSet coroutinemc$snapshotAllChunks(Operation<it.unimi.dsi.fastutil.longs.LongSet> original) {
        EntityIndexSnapshot snapshot = TickScheduler.getEntityIndexSnapshot();
        if (snapshot == null) {
            return original.call();
        }
        return snapshot.getAllChunksWithExistingSections();
    }

    @WrapMethod(method = "count()I")
    private int coroutinemc$snapshotCount(Operation<Integer> original) {
        EntityIndexSnapshot snapshot = TickScheduler.getEntityIndexSnapshot();
        if (snapshot == null) {
            return original.call();
        }
        return snapshot.count();
    }
}
