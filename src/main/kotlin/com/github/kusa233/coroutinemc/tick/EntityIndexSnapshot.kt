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
import java.lang.invoke.MethodHandle
import java.lang.invoke.MethodHandles
import java.util.concurrent.ConcurrentHashMap
import java.util.stream.LongStream

/**
 * Immutable per-phase copy of the level's entity spatial index.
 *
 * Every read of the live [EntitySectionStorage] from a tick worker would have
 * to take a lock (vanilla's fastutil trees are not thread-safe), and those
 * locks turned out to be the parallel entity phase's dominant cost. Instead
 * the index is copied once per phase on the server thread into real
 * [EntitySection] instances with copied entity lists; workers read this
 * snapshot without any synchronization, while entity moves/removals during
 * the tick are deferred to the phase-end drain.
 *
 * Sections are additionally indexed by chunk column — the same organization
 * vanilla uses — so a query visits only the columns overlapped by its AABB
 * instead of scanning every loaded section. Reads within a phase therefore
 * see the phase-start positions: the same one-tick-stale semantics the
 * grouping already implies for cross-group interactions.
 *
 * This class never "has no snapshot": an empty index is a real [EMPTY]
 * object, so the read mixin never falls back to the non-thread-safe vanilla
 * path while a grouped tick is in progress.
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
                // AABB first, cast second: the bounds check is cheap and skips
                // the tryCast for the vast majority of candidates.
                if (!entity.boundingBox.intersects(box)) continue
                val cast = type.tryCast(entity) ?: continue
                if (consumer.accept(cast).shouldAbort()) return@forEachIntersecting false
            }
            true
        }
    }

    fun forEachAccessibleNonEmptySection(box: AABB, consumer: AbortableIterationConsumer<EntitySection<Entity>>): Continuation {
        val completed = forEachIntersecting(box) { entry ->
            val section = entry.section
            if (section.isEmpty || !section.status.isAccessible) return@forEachIntersecting true
            !consumer.accept(section).shouldAbort()
        }
        return if (completed) Continuation.CONTINUE else Continuation.ABORT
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
        /** The empty snapshot: valid to serve, answers nothing. */
        @JvmField
        val EMPTY = EntityIndexSnapshot(Long2ObjectRBTreeMap(), Long2ObjectRBTreeMap())

        private fun boundsOf(packedSection: Long): AABB {
            val pos = SectionPos.of(packedSection)
            val minX = pos.minBlockX().toDouble()
            val minY = pos.minBlockY().toDouble()
            val minZ = pos.minBlockZ().toDouble()
            return AABB(minX, minY, minZ, minX + 16.0, minY + 16.0, minZ + 16.0)
        }

        /**
         * ClassInstanceMultiMap buckets warmed during the last capture. A
         * find(class) whose class is in this set never needs the lazy bucket
         * creation, so the read can run without the fallback lock (see
         * ClassInstanceMultiMapMixin). Classes NOT in the set take the
         * synchronized slow path — correct, just rarer.
         */
        private val warmedClasses = ConcurrentHashMap.newKeySet<Class<*>>()

        @JvmStatic
        fun isWarmedClass(type: Class<*>): Boolean = warmedClasses.contains(type)

        /** Lithium's entity-class-group buckets, pre-warmed per section copy. */
        private val lithiumWarmer by lazy {
            try {
                val field = EntitySection::class.java.getDeclaredField("storage").apply { isAccessible = true }
                val method = field.type.methods.firstOrNull { it.name == "lithium\$getAllOfGroupType" && it.parameterCount == 1 }
                val values = method?.parameterTypes?.get(0)?.enumConstants
                if (method != null && values != null) {
                    @Suppress("UNCHECKED_CAST")
                    Warmer(field, MethodHandles.lookup().unreflect(method), values as Array<Any?>)
                } else null
            } catch (_: Throwable) { null }
        }

        private class Warmer(
            private val field: java.lang.reflect.Field,
            private val getAll: MethodHandle,
            private val groups: Array<Any?>
        ) {
            fun warm(section: EntitySection<Entity>) {
                val storage = field.get(section) ?: return
                for (group in groups) try { getAll.invoke(storage, group) } catch (_: Throwable) { return }
            }
        }

        /** EntitySection.storage (ClassInstanceMultiMap) field handle. */
        private val storageField by lazy {
            try {
                EntitySection::class.java.getDeclaredField("storage").apply { isAccessible = true }
            } catch (_: Throwable) { null }
        }

        /** ClassInstanceMultiMap.find(Class) handle for bucket warming. */
        private val findHandle by lazy {
            try {
                storageField?.type?.methods
                    ?.firstOrNull { it.name == "find" && it.parameterCount == 1 && it.parameterTypes[0] == Class::class.java }
                    ?.let { MethodHandles.lookup().unreflect(it) }
            } catch (_: Throwable) { null }
        }

        /**
         * Copies the live index on the server thread, before workers start.
         * Only sections whose chunk lies inside [allowedChunks] (the chunk
         * snapshot ring) are copied: an out-of-ring entity reached through a
         * push query would make the worker fetch a chunk outside the ring,
         * which during login streaming forces mid-phase chunk generation on
         * the barrier pump — concurrent section writes that tear the palette
         * containers under worker reads.
         *
         * Always returns a snapshot object (EMPTY when nothing intersects the
         * ring) so grouped reads never fall back to the live, non-thread-safe
         * vanilla path. Section copies are rebuilt from scratch every phase —
         * EntitySection exposes no change signal, so a versioned reuse cannot
         * be proven correct and is deliberately not attempted.
         */
        fun capture(storage: EntitySectionStorage<Entity>, allowedChunks: LongSet): EntityIndexSnapshot? {
            val sections = Long2ObjectRBTreeMap<SectionEntry>()
            val columns = Long2ObjectRBTreeMap<Long2ObjectRBTreeMap<SectionEntry>>()
            val entityClasses = HashSet<Class<*>>()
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
            if (sections.isEmpty()) return EMPTY
            // Warm every section copy's find(class) buckets for every class
            // present in this snapshot (concrete classes + superclass chain),
            // then publish the set: find() for these classes is a pure read
            // on the worker side.
            for (entity in sections.values.asSequence().flatMap { it.entities.asSequence() }) {
                var type: Class<*>? = entity.javaClass
                while (type != null) {
                    entityClasses.add(type)
                    type = type.superclass
                }
            }
            if (entityClasses.isNotEmpty()) {
                val storageFieldHandle = storageField
                val find = findHandle
                if (storageFieldHandle != null && find != null) {
                    for (entry in sections.values) {
                        val storage = storageFieldHandle.get(entry.section) ?: continue
                        for (type in entityClasses) {
                            try {
                                find.invoke(storage, type)
                            } catch (_: Throwable) {
                                // Skip classes this multimap rejects.
                            }
                        }
                    }
                    warmedClasses.addAll(entityClasses)
                }
            }
            return EntityIndexSnapshot(sections, columns)
        }
    }
}
