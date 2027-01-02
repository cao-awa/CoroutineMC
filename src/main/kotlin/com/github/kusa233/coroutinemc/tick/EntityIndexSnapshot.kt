package com.github.kusa233.coroutinemc.tick

import it.unimi.dsi.fastutil.longs.Long2ObjectRBTreeMap
import it.unimi.dsi.fastutil.longs.LongOpenHashSet
import it.unimi.dsi.fastutil.longs.LongSet
import net.minecraft.core.SectionPos
import net.minecraft.util.AbortableIterationConsumer
import net.minecraft.util.Continuation
import net.minecraft.util.Mth
import net.minecraft.world.entity.Entity
import net.minecraft.world.level.ChunkPos
import net.minecraft.world.level.LevelHeightAccessor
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
    private val columns: Long2ObjectRBTreeMap<Long2ObjectRBTreeMap<SectionEntry>>,
    /** AABB covering every chunk of the capture ring; queries outside it fall back to vanilla. */
    val ringBounds: AABB?
) {
    private class SectionEntry(
        val bounds: AABB,
        val section: EntitySection<Entity>,
        val entities: List<Entity>
    )

    /**
     * Isolated section copies handed out by [getSection] while lithium is
     * present: lithium's `onEntityModifiedCachedBlock` (called from entity
     * ticks via `getSection`) mutates the section's lazy `pushableEntities`
     * cache WITHOUT taking the consumer monitor. That write must not land on
     * the shared snapshot section other workers are iterating; a shadow copy
     * per section per phase absorbs it instead (see [buildShadow]).
     */
    private val sectionShadows = ConcurrentHashMap<Long, EntitySection<Entity>>()

    /**
     * A box fully inside the ring is served from the snapshot; anything that
     * pokes out would silently miss entities in the un-copied sections —
     * structure checks and cross-chunk searches would get a wrong answer
     * with no error and no log. The caller must fall back to vanilla (one
     * hop to the main thread) instead.
     */
    fun isBoxFullyInsideRing(box: AABB): Boolean {
        val ring = ringBounds ?: return false
        return box.minX >= ring.minX && box.maxX <= ring.maxX &&
            box.minY >= ring.minY && box.maxY <= ring.maxY &&
            box.minZ >= ring.minZ && box.maxZ <= ring.maxZ
    }

    /** Visits only chunk columns overlapped by the query, in section-key order. */
    private inline fun forEachIntersecting(box: AABB, visitor: (SectionEntry) -> Boolean): Boolean {
        // blockToSectionCoord already yields the chunk/section XZ coordinate
        // (blocks / 16). The old code shifted it RIGHT BY 4 AGAIN — the
        // double division matched the column keys only inside the origin
        // chunk (0..15), so every snapshot query further than 16 blocks
        // from origin addressed a nonexistent column and silently returned
        // NOTHING: mobs, AI target searches and cramming counts saw empty
        // piles on every worker while the live index (server-thread query)
        // saw them fine — invisible everywhere the dev repros ran near
        // (0,0).
        val minX = SectionPos.blockToSectionCoord(Mth.floor(box.minX))
        val maxX = SectionPos.blockToSectionCoord(Mth.floor(box.maxX))
        val minZ = SectionPos.blockToSectionCoord(Mth.floor(box.minZ))
        val maxZ = SectionPos.blockToSectionCoord(Mth.floor(box.maxZ))
        for (cx in minX..maxX) {
            for (cz in minZ..maxZ) {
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
        // Lithium section-cache guard: lithium's section consumers lazily
        // CREATE per-section caches on the shared snapshot copies — the
        // entity-class-group buckets (Reference2ReferenceArrayMap.put race)
        // AND the pushable-entity cache (ReferenceMaskedList built by
        // startFilteringPushableEntities). Concurrent worker queries on the
        // same section race on those unsynchronized structures: the group map
        // corrupts (ArrayIndexOutOfBoundsException), and the masked list's
        // iterator can read an element slot before its writer published it —
        // null entity -> Entity.getBoundingBox NPE inside
        // lithium$collectPushableEntities. Every lithium consumer therefore
        // runs under the section monitor (per section, so different sections
        // still run in parallel). The getSection() write path is isolated by
        // sectionShadows instead (it cannot take this monitor).
        val guard = lithiumSectionGuard
        val completed = forEachIntersecting(box) { entry ->
            val section = entry.section
            if (section.isEmpty || !section.status.isAccessible) return@forEachIntersecting true
            val continuation = if (guard) {
                synchronized(section) { consumer.accept(section) }
            } else {
                consumer.accept(section)
            }
            !continuation.shouldAbort()
        }
        return if (completed) Continuation.CONTINUE else Continuation.ABORT
    }

    fun getSection(packed: Long): EntitySection<Entity>? {
        val entry = sections.get(packed) ?: return null
        if (!lithiumSectionGuard) return entry.section
        return sectionShadows.computeIfAbsent(packed) { buildShadow(entry) }
    }

    /**
     * A private copy of [entry]'s section for the lithium mutation path
     * (EntitySectionStorage.getSection -> lithium$onEntityModifiedCachedBlock).
     * It has NO pushable-entity cache, so onEntityModifiedCachedBlock takes
     * the "cache absent" branch and never touches the shared snapshot copy.
     * Group buckets are warmed like the main copies so any read-side lazy
     * group lookup on a shadow stays a pure read.
     */
    private fun buildShadow(entry: SectionEntry): EntitySection<Entity> {
        val shadow = EntitySection(Entity::class.java, entry.section.status)
        for (entity in entry.entities) shadow.add(entity)
        lithiumWarmer?.warm(shadow)
        return shadow
    }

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
        val EMPTY = EntityIndexSnapshot(Long2ObjectRBTreeMap(), Long2ObjectRBTreeMap(), null)

        private fun boundsOf(packedSection: Long): AABB {
            val pos = SectionPos.of(packedSection)
            val minX = pos.minBlockX().toDouble()
            val minY = pos.minBlockY().toDouble()
            val minZ = pos.minBlockZ().toDouble()
            return AABB(minX, minY, minZ, minX + 16.0, minY + 16.0, minZ + 16.0)
        }

        /**
         * ClassInstanceMultiMap buckets warmed during the LAST capture. A
         * find(class) whose class is in this set never needs the lazy bucket
         * creation, so the read can run without the fallback lock (see
         * ClassInstanceMultiMapMixin). Classes NOT in the set take the
         * synchronized slow path — correct, just rarer.
         *
         * The set is cleared at the START of every capture and repopulated
         * from THIS capture's entities only. A class may never survive from
         * an earlier phase: once its last entity leaves the world the new
         * capture warms no bucket for it, and a stale entry would send
         * worker find() down the lock-free path straight into vanilla's
         * computeIfAbsent-style lazy put — the exact unguarded write this
         * warm-up exists to prevent. The invariant is: class in set ⇔ every
         * section of THIS snapshot has a real warmed bucket for it.
         */
        /**
         * True when lithium section consumers must be serialized per section.
         * Lithium keeps TWO lazy per-section caches on the shared snapshot
         * copies: the entity-class-group buckets AND the pushable-entity cache
         * (ReferenceMaskedList, populated lazily by
         * startFilteringPushableEntities inside collectPushableEntities).
         * Both are mutated by the consumer call itself, so whenever either
         * feature is present every consumer runs under the section monitor
         * (the getSection mutation path is isolated via sectionShadows, which
         * cannot take that monitor). Without lithium none of these writes
         * exist and consumers stay lock-free.
         */
        private val lithiumSectionGuard by lazy {
            lithiumGroupsPresent || lithiumPushableCachePresent
        }

        private val lithiumGroupsPresent by lazy {
            try {
                EntitySection::class.java.getDeclaredField("storage").apply { isAccessible = true }
                    .type.methods.any { it.name == "lithium\$getAllOfGroupType" }
            } catch (_: Throwable) { false }
        }

        /** Lithium's pushable-entity cache (mixin-added field/method on EntitySection). */
        private val lithiumPushableCachePresent by lazy {
            try {
                EntitySection::class.java.declaredFields.any { it.name == "pushableEntities" } ||
                    EntitySection::class.java.methods.any { it.name == "lithium\$collectPushableEntities" }
            } catch (_: Throwable) { false }
        }

        /** Lithium's entity-class-group buckets, pre-warmed per section copy. */
        private val lithiumWarmer by lazy {
            try {
                val field = EntitySection::class.java.getDeclaredField("storage").apply { isAccessible = true }
                val method = field.type.methods.firstOrNull { it.name == "lithium\$getAllOfGroupType" && it.parameterCount == 1 }
                val groups = method?.parameterTypes?.get(0)?.let(::collectLithiumGroupConstants)
                if (method != null && !groups.isNullOrEmpty()) {
                    Warmer(field, MethodHandles.lookup().unreflect(method), groups)
                } else null
            } catch (_: Throwable) { null }
        }

        /**
         * EntityClassGroup is a PLAIN class: its instances live as
         * static-final constants on dedicated holder classes, NOT as enum
         * constants. The original enumConstants-based warm-up always
         * returned null, so the warmer never ran and every section copy's
         * group map was cold for the workers — the exact concurrent
         * Reference2ReferenceArrayMap.put corruption that
         * ClassInstanceMultiMapMixin's lithium guard now backstops. The
         * holder list is best-effort: a future holder's unknown groups stay
         * cold and take the guarded slow path.
         */
        private fun collectLithiumGroupConstants(groupClass: Class<*>): Array<Any?>? {
            val holders = listOf(
                "net.caffeinemc.mods.lithium.common.entity.movement.CollisionEntityClassGroups",
                "net.caffeinemc.mods.lithium.common.entity.projectile.ProjectileEntityClassGroups",
                "net.caffeinemc.mods.lithium.common.entity.pushable.PushableEntityClassGroup",
            )
            val groups = ArrayList<Any?>()
            for (holderName in holders) {
                try {
                    for (f in Class.forName(holderName).declaredFields) {
                        if (java.lang.reflect.Modifier.isStatic(f.modifiers) && f.type == groupClass) {
                            f.isAccessible = true
                            f.get(null)?.let { groups.add(it) }
                        }
                    }
                } catch (_: Throwable) { /* holder absent in this lithium version */ }
            }
            return if (groups.isEmpty()) null else groups.toTypedArray()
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
         * ClassInstanceMultiMap's per-instance warmed-bucket set (see
         * ClassInstanceMultiMapMixin): capture records on every SNAPSHOT
         * copy's own map which classes it pre-warmed, so workers can take
         * the lock-free path there and nowhere else — the live maps keep
         * no instance set and stay fully guarded inside phases (the global
         * set previously leaked the lock-free path to live maps and crashed
         * them in HashMap.computeIfAbsent).
         */
        private val warmedTypesField by lazy {
            try {
                storageField?.type?.getDeclaredField("coroutinemc\$warmedTypes")?.apply { isAccessible = true }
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
        fun capture(storage: EntitySectionStorage<Entity>, allowedChunks: LongSet): EntityIndexSnapshot {
            // Section copies are rebuilt from scratch every phase; their
            // per-instance warmed sets (see ClassInstanceMultiMapMixin) are
            // fresh objects on the fresh copies, so there is nothing to
            // reset here.
            val sections = Long2ObjectRBTreeMap<SectionEntry>()
            val columns = Long2ObjectRBTreeMap<Long2ObjectRBTreeMap<SectionEntry>>()
            val entityClasses = HashSet<Class<*>>()
            var minChunkX = Int.MAX_VALUE
            var maxChunkX = Int.MIN_VALUE
            var minChunkZ = Int.MAX_VALUE
            var maxChunkZ = Int.MIN_VALUE
            for (chunkKey in storage.allChunksWithExistingSections) {
                if (!allowedChunks.contains(chunkKey)) continue
                val chunkX = ChunkPos.getX(chunkKey)
                val chunkZ = ChunkPos.getZ(chunkKey)
                if (chunkX < minChunkX) minChunkX = chunkX
                if (chunkX > maxChunkX) maxChunkX = chunkX
                if (chunkZ < minChunkZ) minChunkZ = chunkZ
                if (chunkZ > maxChunkZ) maxChunkZ = chunkZ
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
            // The ring AABB is the safety envelope for snapshot-served box
            // queries: a box poking outside it would read only part of the
            // entity set (sections beyond the ring were never copied), so the
            // read mixin must fall back to vanilla for those — the ring is
            // how it tells.
            val heightAccessor = levelHeightAccessor(storage)
            val ringBounds = AABB(
                (minChunkX shl 4).toDouble(),
                heightAccessor?.minY?.toDouble() ?: Double.NEGATIVE_INFINITY,
                (minChunkZ shl 4).toDouble(),
                ((maxChunkX + 1) shl 4).toDouble(),
                heightAccessor?.maxY?.toDouble() ?: Double.POSITIVE_INFINITY,
                ((maxChunkZ + 1) shl 4).toDouble()
            )
            // Warm every section copy's find(class) buckets for every class
            // present in this snapshot (concrete classes + superclass chain),
            // then record the accepted classes ON THE COPY'S OWN MAP: find()
            // for those classes is a pure read on the worker side — per
            // INSTANCE, never globally, so the live maps stay guarded.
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
                val warmedTypes = warmedTypesField
                if (storageFieldHandle != null && find != null) {
                    for (entry in sections.values) {
                        val storage = storageFieldHandle.get(entry.section) ?: continue
                        val accepted = HashSet<Class<*>>()
                        for (type in entityClasses) {
                            try {
                                find.invoke(storage, type)
                                accepted.add(type)
                            } catch (_: Throwable) {
                                // Skip classes this multimap rejects.
                            }
                        }
                        if (accepted.isNotEmpty() && warmedTypes != null) {
                            try {
                                @Suppress("UNCHECKED_CAST")
                                warmedTypes.set(storage, accepted as java.util.Set<Class<*>>)
                            } catch (_: Throwable) {
                                // Diagnostic-grade failure: fall back to guarded find.
                            }
                        }
                    }
                }
            }
            return EntityIndexSnapshot(sections, columns, ringBounds)
        }

        /**
         * Vertical envelope of the snapshot's ring: entity sections only
         * exist between the level's min and max build height, so any box
         * inside those Y bounds and the ring's X/Z rectangle is fully served.
         * Cached Field handle — reflection per capture would be waste on a
         * hot path.
         */
        private val heightAccessorField by lazy {
            try {
                EntitySectionStorage::class.java.getDeclaredField("levelHeightAccessor").apply { isAccessible = true }
            } catch (_: Throwable) { null }
        }

        private fun levelHeightAccessor(storage: EntitySectionStorage<Entity>): LevelHeightAccessor? {
            val field = heightAccessorField ?: return null
            return try {
                field.get(storage) as LevelHeightAccessor
            } catch (_: Throwable) { null }
        }
    }
}
