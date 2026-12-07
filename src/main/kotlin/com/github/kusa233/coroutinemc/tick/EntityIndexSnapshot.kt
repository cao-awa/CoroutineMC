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
 * Immutable per-tick copy of the level's entity spatial index.
 *
 * Every read of the live [EntitySectionStorage] from a tick worker would have
 * to take a lock (vanilla's fastutil trees are not thread-safe), and those
 * locks turned out to be the parallel entity phase's dominant cost. Instead
 * the index is copied once per tick on the server thread (shared by the
 * entity and block entity phases, see SharedTickSnapshot) into real
 * [EntitySection] instances with copied entity lists; workers read this
 * snapshot without any synchronization, while entity moves/removals during
 * the tick are deferred to the phase-end drain.
 *
 * Sections are additionally indexed by chunk column — the same organization
 * vanilla uses — so a query visits only the columns overlapped by its AABB
 * instead of scanning every loaded section. Reads within a tick therefore
 * see the tick-start positions: the same one-tick-stale semantics the
 * count-based grouping already implies for cross-group interactions.
 */
class EntityIndexSnapshot private constructor(
    private val sections: Long2ObjectRBTreeMap<SectionEntry>,
    private val columns: Long2ObjectRBTreeMap<Long2ObjectRBTreeMap<SectionEntry>>
) {
    private class SectionEntry(
        val bounds: AABB,
        val section: EntitySection<Entity>,
        val entities: List<Entity>
    )

    /** Visits only chunk columns overlapped by the query, in section-key order. */
    private inline fun forEachIntersecting(box: AABB, visitor: (SectionEntry) -> Boolean): Boolean {
        val minX = SectionPos.blockToSectionCoord(box.minX.toInt())
        val maxX = SectionPos.blockToSectionCoord(box.maxX.toInt())
        val minZ = SectionPos.blockToSectionCoord(box.minZ.toInt())
        val maxZ = SectionPos.blockToSectionCoord(box.maxZ.toInt())
        for (cx in (minX shr 4)..(maxX shr 4)) {
            for (cz in (minZ shr 4)..(maxZ shr 4)) {
                val column = columns.get(ChunkPos.pack(cx, cz)) ?: continue
                for (entry in column.values) {
                    if (entry.bounds.intersects(box) && !visitor(entry)) return false
                }
            }
        }
        return true
    }

    fun getEntities(box: AABB, consumer: AbortableIterationConsumer<in Entity>) {
        forEachIntersecting(box) { entry ->
            for (entity in entry.entities) {
                if (entity.boundingBox.intersects(box) && consumer.accept(entity).shouldAbort()) return@forEachIntersecting false
            }
            true
        }
    }

    @Suppress("UNCHECKED_CAST")
    fun <U : Entity> getEntities(type: EntityTypeTest<Entity, U>, box: AABB, consumer: AbortableIterationConsumer<in U>) {
        forEachIntersecting(box) { entry ->
            for (entity in entry.entities) {
                val cast = type.tryCast(entity) ?: continue
                if (entity.boundingBox.intersects(box) && consumer.accept(cast).shouldAbort()) return@forEachIntersecting false
            }
            true
        }
    }

    fun forEachAccessibleNonEmptySection(box: AABB, consumer: AbortableIterationConsumer<EntitySection<Entity>>): Continuation {
        forEachIntersecting(box) { entry ->
            val section = entry.section
            if (section.isEmpty || !section.status.isAccessible) return@forEachIntersecting true
            !consumer.accept(section).shouldAbort()
        }
        return Continuation.CONTINUE
    }

    fun getSection(packed: Long): EntitySection<Entity>? = sections.get(packed)?.section

    fun getExistingSectionsInChunk(packedChunk: Long): List<EntitySection<Entity>> =
        columns.get(packedChunk)?.values?.map { it.section } ?: emptyList()

    fun getExistingSectionPositionsInChunk(packedChunk: Long): LongStream {
        val column = columns.get(packedChunk) ?: return LongStream.empty()
        val builder = LongStream.builder()
        val iterator = column.long2ObjectEntrySet().iterator()
        while (iterator.hasNext()) builder.add(iterator.next().longKey)
        return builder.build()
    }

    fun getAllChunksWithExistingSections(): LongSet {
        val result = LongOpenHashSet()
        val iterator = columns.long2ObjectEntrySet().iterator()
        while (iterator.hasNext()) result.add(iterator.next().longKey)
        return result
    }

    fun count(): Int = sections.values.sumOf { it.section.size() }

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

        private val lithiumWarmer by lazy {
            try {
                val field = EntitySection::class.java.getDeclaredField("storage").apply { isAccessible = true }
                val method = field.type.methods.firstOrNull { it.name == "lithium\$getAllOfGroupType" && it.parameterCount == 1 }
                val values = method?.parameterTypes?.get(0)?.enumConstants
                if (method != null && values != null) {
                    @Suppress("UNCHECKED_CAST")
                    Warmer(field, method, values as Array<Any?>)
                } else null
            } catch (_: Throwable) { null }
        }

        private class Warmer(private val field: java.lang.reflect.Field, private val method: java.lang.reflect.Method, private val groups: Array<Any?>) {
            fun warm(section: EntitySection<Entity>) {
                val storage = field.get(section) ?: return
                for (group in groups) try { method.invoke(storage, group) } catch (_: Throwable) { return }
            }
        }

        fun capture(storage: EntitySectionStorage<Entity>, allowedChunks: LongSet): EntityIndexSnapshot? {
            val sections = Long2ObjectRBTreeMap<SectionEntry>()
            val columns = Long2ObjectRBTreeMap<Long2ObjectRBTreeMap<SectionEntry>>()
            for (chunkKey in storage.allChunksWithExistingSections) {
                if (!allowedChunks.contains(chunkKey)) continue
                storage.getExistingSectionPositionsInChunk(chunkKey).forEach { packed ->
                    val live = storage.getSection(packed) ?: return@forEach
                    val entities = ArrayList<Entity>()
                    live.entities.forEach { entities.add(it) }
                    val copy = EntitySection(Entity::class.java, live.status)
                    entities.forEach { copy.add(it) }
                    lithiumWarmer?.warm(copy)
                    val entry = SectionEntry(boundsOf(packed), copy, entities)
                    sections.put(packed, entry)
                    val column = columns.get(chunkKey) ?: Long2ObjectRBTreeMap<SectionEntry>().also { columns.put(chunkKey, it) }
                    column.put(packed, entry)
                }
            }
            return if (sections.isEmpty()) null else EntityIndexSnapshot(sections, columns)
        }
    }
}
