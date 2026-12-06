package com.github.kusa233.coroutinemc.tick

import it.unimi.dsi.fastutil.longs.Long2ObjectRBTreeMap
import it.unimi.dsi.fastutil.longs.LongOpenHashSet
import it.unimi.dsi.fastutil.longs.LongSet
import net.minecraft.core.SectionPos
import net.minecraft.util.AbortableIterationConsumer
import net.minecraft.util.Continuation
import net.minecraft.world.entity.Entity
import net.minecraft.world.level.ChunkPos
import net.minecraft.world.level.entity.EntitySection
import net.minecraft.world.level.entity.EntitySectionStorage
import net.minecraft.world.level.entity.EntityTypeTest
import net.minecraft.world.phys.AABB
import java.util.stream.LongStream

/**
 * Immutable per-phase copy of the level's entity spatial index.
 *
 * Every read of the live [EntitySectionStorage] from a tick worker would have
 * to take a lock (vanilla's fastutil trees are not thread-safe), and those
 * locks turned out to be the parallel entity phase's dominant cost — tens of
 * thousands of contended read acquisitions plus reader/writer stalls per
 * tick. Instead the index is copied once per phase on the server thread into
 * real [EntitySection] instances with copied entity arrays; workers (and the
 * barrier pump) read this snapshot without any synchronization, while entity
 * moves/removals during the phase keep updating the live structure under the
 * entity-index write lock so the next phase starts from a coherent index.
 *
 * Reads within a phase therefore see the phase-start positions — the same
 * one-tick-stale semantics the count-based grouping already implies for
 * cross-group interactions.
 */
class EntityIndexSnapshot private constructor(
    private val sections: Long2ObjectRBTreeMap<SectionEntry>
) {
    private class SectionEntry(
        val bounds: AABB,
        val section: EntitySection<Entity>,
        val entities: List<Entity>
    )

    private inline fun forEachIntersecting(box: AABB, visitor: (SectionEntry) -> Boolean) {
        for (entry in sections.values) {
            if (!entry.bounds.intersects(box)) continue
            if (!visitor(entry)) return
        }
    }

    fun getEntities(box: AABB, consumer: AbortableIterationConsumer<in Entity>) {
        forEachIntersecting(box) { entry ->
            for (entity in entry.entities) {
                if (entity.boundingBox.intersects(box) && consumer.accept(entity).shouldAbort()) {
                    return@forEachIntersecting false
                }
            }
            true
        }
    }

    /**
     * Serves the typed query from the immutable entity list: vanilla's
     * ClassInstanceMultiMap.find lazily mutates its bucket map (guarded by a
     * lock for the paths we cannot control), so going through it per query
     * would serialize workers on dense sections.
     */
    @Suppress("UNCHECKED_CAST")
    fun <U : Entity> getEntities(
        type: EntityTypeTest<Entity, U>,
        box: AABB,
        consumer: AbortableIterationConsumer<in U>
    ) {
        forEachIntersecting(box) { entry ->
            for (entity in entry.entities) {
                val cast = type.tryCast(entity) ?: continue
                if (entity.boundingBox.intersects(box) && consumer.accept(cast).shouldAbort()) {
                    return@forEachIntersecting false
                }
            }
            true
        }
    }

    fun forEachAccessibleNonEmptySection(
        box: AABB,
        consumer: AbortableIterationConsumer<EntitySection<Entity>>
    ): Continuation {
        for ((_, entry) in sections) {
            val section = entry.section
            if (section.isEmpty || !section.status.isAccessible) continue
            if (!entry.bounds.intersects(box)) continue
            if (consumer.accept(section).shouldAbort()) return Continuation.ABORT
        }
        return Continuation.CONTINUE
    }

    fun getSection(packed: Long): EntitySection<Entity>? = sections.get(packed)?.section

    fun getExistingSectionsInChunk(packedChunk: Long): List<EntitySection<Entity>> {
        val result = ArrayList<EntitySection<Entity>>()
        for ((key, entry) in sections) {
            if (chunkKeyOf(key) == packedChunk) result.add(entry.section)
        }
        return result
    }

    fun getExistingSectionPositionsInChunk(packedChunk: Long): LongStream {
        var builder = LongStream.builder()
        val iterator = sections.long2ObjectEntrySet().iterator()
        while (iterator.hasNext()) {
            val entry = iterator.next()
            if (chunkKeyOf(entry.longKey) == packedChunk) builder = builder.add(entry.longKey)
        }
        return builder.build()
    }

    fun getAllChunksWithExistingSections(): LongSet {
        val result = LongOpenHashSet()
        val iterator = sections.long2ObjectEntrySet().iterator()
        while (iterator.hasNext()) {
            result.add(chunkKeyOf(iterator.next().longKey))
        }
        return result
    }

    fun count(): Int {
        var total = 0
        for ((_, entry) in sections) {
            total += entry.section.size()
        }
        return total
    }

    companion object {
        private fun boundsOf(packedSection: Long): AABB {
            val pos = SectionPos.of(packedSection)
            val minX = pos.minBlockX().toDouble()
            val minY = pos.minBlockY().toDouble()
            val minZ = pos.minBlockZ().toDouble()
            return AABB(minX, minY, minZ, minX + 16.0, minY + 16.0, minZ + 16.0)
        }

        private fun chunkKeyOf(packedSection: Long): Long =
            ChunkPos.pack(SectionPos.x(packedSection) shr 4, SectionPos.z(packedSection) shr 4)

        /**
         * Copies the live index on the server thread, before workers start.
         * Only sections whose chunk lies inside [allowedChunks] (the chunk
         * snapshot ring) are copied: an out-of-ring entity reached through a
         * push query would make the worker fetch a chunk outside the ring,
         * which during login streaming forces mid-phase chunk generation on
         * the barrier pump — concurrent section writes that tear the palette
         * containers under worker reads.
         */
        fun capture(storage: EntitySectionStorage<Entity>, allowedChunks: LongSet): EntityIndexSnapshot? {
            val entries = Long2ObjectRBTreeMap<SectionEntry>()
            for (chunkKey in storage.allChunksWithExistingSections) {
                if (!allowedChunks.contains(chunkKey)) continue
                storage.getExistingSectionPositionsInChunk(chunkKey).forEach { packedSection ->
                    val live = storage.getSection(packedSection) ?: return@forEach
                    val entities = ArrayList<Entity>()
                    live.entities.forEach { entities.add(it) }
                    val copy = EntitySection(Entity::class.java, live.status)
                    entities.forEach { copy.add(it) }
                    warmLithiumBuckets(copy)
                    entries.put(packedSection, SectionEntry(boundsOf(packedSection), copy, entities))
                }
            }
            if (entries.isEmpty()) return null
            return EntityIndexSnapshot(entries)
        }

        /**
         * Lithium's ClassInstanceMultiMap features (entity class groups for
         * collision queries, ...) create their per-group buckets LAZILY on
         * first read — a hidden write that races when several workers query
         * the same section copy. Pre-warm every bucket here on the server
         * thread so workers only ever read. No-op without lithium.
         */
        private val lithiumWarmer by lazy {
            try {
                val storageField = EntitySection::class.java.getDeclaredField("storage").apply {
                    isAccessible = true
                }
                val getAll = storageField.type.methods.firstOrNull {
                    it.name == "lithium\$getAllOfGroupType" && it.parameterCount == 1
                }
                val groups = getAll?.parameterTypes?.get(0)?.enumConstants
                if (getAll != null && groups != null) {
                    @Suppress("UNCHECKED_CAST")
                    Warmer(storageField, getAll, groups as Array<Any?>)
                } else {
                    null
                }
            } catch (t: Throwable) {
                null
            }
        }

        private class Warmer(val storageField: java.lang.reflect.Field, val getAll: java.lang.reflect.Method, val groups: Array<Any?>) {
            fun warm(section: EntitySection<Entity>) {
                val multimap = storageField.get(section) ?: return
                for (group in groups) {
                    try {
                        getAll.invoke(multimap, group)
                    } catch (t: Throwable) {
                        return
                    }
                }
            }
        }

        private fun warmLithiumBuckets(copy: EntitySection<Entity>) {
            lithiumWarmer?.warm(copy)
        }
    }
}
