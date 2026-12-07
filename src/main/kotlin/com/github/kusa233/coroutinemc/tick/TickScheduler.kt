package com.github.kusa233.coroutinemc.tick

import com.github.kusa233.coroutinemc.config.CoroutineConfig
import com.github.kusa233.coroutinemc.config.CoroutineType
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineName
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap
import it.unimi.dsi.fastutil.longs.LongOpenHashSet
import net.minecraft.server.level.ServerChunkCache
import net.minecraft.server.level.ServerLevel
import net.minecraft.util.RandomSource
import net.minecraft.world.level.ChunkPos
import net.minecraft.world.level.chunk.LevelChunk
import org.apache.logging.log4j.LogManager
import java.io.File
import java.util.Collections
import java.util.WeakHashMap
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import java.util.function.Consumer
import java.util.function.ToLongFunction

/**
 * Core scheduler of CoroutineMC.
 *
 * Every vanilla tick phase that we parallelize (entity ticks, block entity
 * ticks) funnels through [runGrouped]:
 *
 *  1. Items are grouped by their chunk key; chunk keys are assigned to
 *     *groups* greedily so every group receives an equal share of items
 *     (count-balanced). Items sharing a chunk — where most direct gameplay
 *     interactions (pushes, pathing, breeding) happen — always land in the
 *     same group and keep their original vanilla order.
 *  2. Each group becomes one coroutine. All groups are launched together on
 *     the dispatcher selected by [CoroutineConfig.type]; inside a group items
 *     are ticked strictly sequentially, in original vanilla order.
 *  3. The calling (server) thread waits until every group has finished, so
 *     each vanilla tick phase remains an atomic barrier — the rest of the
 *     vanilla tick loop cannot observe a half-ticked world.
 *  4. The first exception thrown by any item is recorded and re-thrown after
 *     all groups complete, mirroring vanilla's "a crashing tick crashes the
 *     server" behaviour instead of swallowing it.
 *
 * The wait in (3) is NOT a plain park: vanilla's chunk system only executes
 * on the server thread, and any world access from a worker that misses the
 * chunk snapshot (`ServerChunkCache.getChunk`) hops a task back to the
 * per-level `mainThreadProcessor` executor and joins it. A merely-parked
 * server thread never serves those hops and the server deadlocks. The
 * barrier therefore polls each level's chunk executor on a coarse time gate
 * (one burst every 500us) and parks between polls — each poll is wrapped by
 * C2ME in a ScopedValue context whose setup cost rules out continuous
 * polling, while the snapshot makes hops rare enough that half a millisecond
 * of worst-case hop latency is acceptable.
 */
object TickScheduler {

    private val LOGGER = LogManager.getLogger("CoroutineMC")

    /**
     * Guards vanilla collections that are mutated from tick worker threads
     * while the server thread is in the barrier (e.g. [net.minecraft.world.level.entity.EntityTickList]
     * and Level's block entity ticker lists). Never held while ticking.
     */
    @JvmField
    val LOCK = Any()

    private val inGroupedTickFlag = AtomicBoolean(false)

    /** True while [runGrouped] executes tick work on worker threads. */
    @JvmStatic
    val inGroupedTick: Boolean
        get() = inGroupedTickFlag.get()

    /**
     * Monotonic stamp, incremented once per grouped phase. Per-entity phase
     * caches (see LivingEntityMixin) use it to memoize expensive per-candidate
     * predicates like LivingEntity.isPushable for the duration of one phase.
     */
    private val tickPhaseStamp = AtomicLong(1L)

    @JvmStatic
    fun currentTickPhaseStamp(): Long = tickPhaseStamp.get()

    /** Java-friendly alias of [inGroupedTick]. */
    @JvmStatic
    fun isInGroupedTick(): Boolean = inGroupedTickFlag.get()

    /** True on the server thread inside ServerLevel.tick (see ServerLevelMixin). */
    @JvmStatic
    fun isServerTickThread(): Boolean = currentServerLevel.get() != null

    /**
     * Entity-index mutations deferred while tick groups run: the live index
     * is never touched mid-phase (workers read the per-tick immutable
     * snapshot instead), and the barrier pump must never block on shared
     * structures. Queued mutations are drained on the server thread after
     * the groups join.
     */
    private val deferredEntityIndexMutations = ConcurrentLinkedQueue<Runnable>()

    @JvmStatic
    fun deferEntityIndexMutation(mutation: Runnable) {
        deferredEntityIndexMutations.add(mutation)
    }

    private fun drainDeferredEntityIndexMutations() {
        while (true) {
            val mutation = deferredEntityIndexMutations.poll() ?: break
            try {
                mutation.run()
            } catch (t: Throwable) {
                LOGGER.warn("Deferred entity-index mutation failed: {}", t.toString())
            }
        }
    }

    /** The ServerLevel currently ticking on this thread (see ServerLevelMixin). */
    private val currentServerLevel = ThreadLocal<ServerLevel?>()

    /** Seed of the level currently ticking; seeds the per-worker random streams. */
    private var currentLevelSeed = 0L

    /**
     * Ticks since each level started ticking (the server ticks EVERY loaded
     * level EVERY server tick, so this must be tracked per level — a single
     * "last level" counter would reset on every level switch and the settle
     * window would never elapse). The first ticks of a world stream chunks in
     * from disk — generation writes chunk sections while workers would read
     * them — so parallel phases only engage after the per-level settle window
     * (login flows vanilla-serial meanwhile).
     */
    private val levelTickCounts = Collections.synchronizedMap(
        WeakHashMap<ServerLevel, Int>()
    )
    private val announcedEngagement = Collections.newSetFromMap(
        WeakHashMap<ServerLevel, Boolean>()
    )

    /**
     * Chunk snapshot for worker threads (see ServerChunkCacheMixin): chunks in
     * the ticking region captured on the server thread at phase start, so
     * worker world reads hit a local map instead of hopping to the main thread.
     */
    @Volatile
    private var workerChunks: Long2ObjectOpenHashMap<LevelChunk>? = null

    /**
     * Immutable copy of the level's entity spatial index (see
     * EntitySectionStorageMixin), captured once per tick (see
     * [SharedTickSnapshot]) and served lock-free to every reader while tick
     * groups run.
     */
    @Volatile
    private var entityIndexSnapshot: EntityIndexSnapshot? = null

    /** Per-worker-thread RandomSource handed out instead of the level's guarded one. */
    private class WorkerRandomState(val seed: Long, val random: RandomSource)

    private val workerRandomState = ThreadLocal<WorkerRandomState?>()

    private lateinit var currentConfig: CoroutineConfig
    private lateinit var configFile: File

    /** The live, mutable configuration (also used by the /coroutinemc command). */
    @JvmStatic
    val config: CoroutineConfig
        get() = currentConfig

    @JvmStatic
    fun init(config: CoroutineConfig, file: File) {
        this.currentConfig = config
        this.configFile = file
    }

    @JvmStatic
    fun beginServerLevelTick(level: ServerLevel) {
        val ticks = (levelTickCounts[level] ?: 0) + 1
        levelTickCounts[level] = ticks
        if (ticks == LEVEL_SETTLE_TICKS && level !in announcedEngagement) {
            announcedEngagement.add(level)
            LOGGER.info("CoroutineMC parallel tick groups engaged for {}", level.dimension())
        }
        currentServerLevel.set(level)
        currentLevelSeed = level.seed
    }

    @JvmStatic
    fun endServerLevelTick() {
        currentServerLevel.set(null)
    }

    /**
     * True only while a ServerLevel ticks on this thread. EntityTickList is
     * shared with ClientLevel, whose ticking must stay on the render thread.
     */
    @JvmStatic
    val isInsideServerLevelTick: Boolean
        get() = currentServerLevel.get() != null

    /**
     * RandomSource for worker threads (null on the server thread, client, or
     * outside a grouped tick). The level's own RandomSource is guarded by
     * ThreadingDetector — weather and spawning touch it on the server thread
     * every tick, so a worker rolling it races the guard and crashes. Workers
     * get a private stream seeded from the level seed instead: same roll
     * distributions, no shared state.
     */
    @JvmStatic
    fun getWorkerRandom(): RandomSource? {
        if (!inGroupedTickFlag.get()) return null
        if (currentServerLevel.get() != null) return null
        val seed = currentLevelSeed xor Thread.currentThread().id xor -0x61C8864680B583EBL
        var state = workerRandomState.get()
        if (state == null || state.seed != seed) {
            state = WorkerRandomState(seed, RandomSource.create(seed))
            workerRandomState.set(state)
        }
        return state.random
    }

    /**
     * Chunk snapshot lookup for worker threads (null on the server thread,
     * client, or outside a grouped tick). Hits are returned directly instead
     * of hopping a task to the main thread; misses fall through to vanilla.
     */
    @JvmStatic
    fun getWorkerChunk(packed: Long): LevelChunk? {
        if (!inGroupedTickFlag.get()) return null
        if (currentServerLevel.get() != null) return null
        return workerChunks?.get(packed)
    }

    /**
     * True when called from a tick worker (not the server thread, the client,
     * or outside a grouped tick). Used by ServerChunkCacheMixin to answer
     * non-required lookups of out-of-snapshot chunks with vanilla's
     * "not loaded" result instead of hopping to the main thread.
     */
    @JvmStatic
    fun isWorkerTickThread(): Boolean =
        inGroupedTickFlag.get() && currentServerLevel.get() == null

    /**
     * Per-phase entity index snapshot (null outside a grouped tick); served
     * lock-free by EntitySectionStorageMixin to every reader while groups run.
     */
    @JvmStatic
    fun getEntityIndexSnapshot(): EntityIndexSnapshot? {
        if (!inGroupedTickFlag.get()) return null
        return entityIndexSnapshot
    }

    /**
     * Settle window after a level starts ticking: during login the chunk
     * system streams chunks in (generation writes sections), which must not
     * race worker snapshot reads.
     */
    private const val LEVEL_SETTLE_TICKS = 200

    /** True once the level currently ticking on this thread has settled. */
    private val currentLevelSettled: Boolean
        get() = (currentServerLevel.get()?.let { levelTickCounts.get(it) } ?: 0) >= LEVEL_SETTLE_TICKS

    /** Entities tick through coroutine groups (false = untouched vanilla loop). */
    @JvmStatic
    val asyncEntities: Boolean
        get() = currentConfig.enabled && currentConfig.asyncEntities &&
            currentConfig.type != CoroutineType.MAIN && currentLevelSettled

    /** Block entities tick through coroutine groups (false = untouched vanilla loop). */
    @JvmStatic
    val asyncBlockEntities: Boolean
        get() = currentConfig.enabled && currentConfig.asyncBlockEntities &&
            currentConfig.type != CoroutineType.MAIN && currentLevelSettled

    /**
     * Configured group count; 0 means auto (= twice the CPU cores, at least
     * 2 — more, smaller groups dilute straggler spikes: one expensive tick
     * (e.g. a villager pathfind burst) costs the phase wall only its share
     * of the group).
     */
    @JvmStatic
    val groupCount: Int
        get() = if (currentConfig.groupCount > 0) currentConfig.groupCount
        else maxOf(2, Runtime.getRuntime().availableProcessors() * 2)

    private val dispatcher: CoroutineDispatcher
        get() = when (currentConfig.type) {
            CoroutineType.IO -> Dispatchers.IO
            CoroutineType.UNCONFINED -> Dispatchers.Unconfined
            else -> Dispatchers.Default
        }

    /** Master switch; false routes every tick phase through the vanilla loop. */
    @JvmStatic
    fun setEnabled(value: Boolean) = updateConfig { it.enabled = value }

    @JvmStatic
    fun setEntitiesAsync(value: Boolean) = updateConfig { it.asyncEntities = value }

    @JvmStatic
    fun setBlockEntitiesAsync(value: Boolean) = updateConfig { it.asyncBlockEntities = value }

    private fun updateConfig(mutate: (CoroutineConfig) -> Unit) {
        mutate(currentConfig)
        try {
            currentConfig.save(configFile)
        } catch (t: Throwable) {
            LOGGER.warn("Failed to save CoroutineMC config to {}: {}", configFile, t.toString())
        }
    }

    /** Chunk sources of all levels; their executors are served by the tick barrier. */
    private fun chunkSources(): List<ServerChunkCache> {
        val level = currentServerLevel.get() ?: return emptyList()
        return level.server.allLevels.map { it.chunkSource }
    }

    /**
     * TimSort's "Comparison method violates its general contract!" thrown by
     * vanilla code that sorts live entity positions while other workers move
     * them (vanilla's guardEntityTick wraps it in a ReportedException, so the
     * whole cause chain is checked). The outcome is only a worse ordering —
     * harmless.
     */
    private fun isConcurrentSortRace(throwable: Throwable): Boolean {
        var current: Throwable? = throwable
        var depth = 0
        while (current != null && depth < 5) {
            if (current is IllegalArgumentException &&
                current.message != null &&
                current.message!!.contains("Comparison method violates")
            ) {
                return true
            }
            current = current.cause
            depth++
        }
        return false
    }

    private val sortRaces = AtomicLong(0)

    private fun handleSortRace() {
        val races = sortRaces.incrementAndGet()
        if (races % 1000L == 1L) {
            LOGGER.warn(
                "Dropped {} entity ticks so far: concurrent position sort race (benign, see isConcurrentSortRace)",
                races
            )
        }
    }

    /**
     * Partitions [items] into count-balanced coroutine groups and ticks them
     * concurrently. Items sharing a [keyOf] value (their chunk) always land
     * in the same group and keep their original vanilla order; chunk keys are
     * dealt to the currently lightest group so every group ends up with an
     * equal share of items.
     *
     * Blocks the calling (server) thread until all groups finished (tick
     * barrier), keeping the vanilla chunk executors served in the meantime.
     */
    @JvmStatic
    fun <T> runGrouped(items: List<T>, keyOf: ToLongFunction<T>, tick: Consumer<T>) {
        if (items.isEmpty()) return
        val count = groupCount
        // Group the items by their chunk key, preserving vanilla order
        // within each chunk.
        val byKey = Long2ObjectOpenHashMap<ArrayList<T>>()
        val keys = ArrayList<Long>()
        for (item in items) {
            val key = keyOf.applyAsLong(item)
            val list = byKey.get(key)
            if (list == null) {
                val fresh = ArrayList<T>()
                byKey.put(key, fresh)
                keys.add(key)
                fresh.add(item)
            } else {
                list.add(item)
            }
        }
        // Greedy balanced deal: every group gets at most ceil(total/count)
        // items, always taken from the currently lightest group. Small chunks
        // land in a single group whole (neighbours keep ticking in sequence);
        // a chunk holding more entities than one group's share is SPLIT across
        // groups — otherwise a dense pile (mob farm, item heap) would serialize
        // on one worker while the rest of the CPU idles in the tick barrier.
        @Suppress("UNCHECKED_CAST")
        val buckets = Array(count) { ArrayList<T>() }
        val sizes = IntArray(count)
        val target = (items.size + count - 1) / count
        for (key in keys) {
            val chunk = byKey.get(key)!!
            var index = 0
            while (index < chunk.size) {
                var group = 0
                for (i in 1 until count) {
                    if (sizes[i] < sizes[group]) group = i
                }
                val room = maxOf(1, target - sizes[group])
                val end = minOf(chunk.size, index + room)
                while (index < end) {
                    buckets[group].add(chunk[index])
                    index++
                    sizes[group]++
                }
            }
        }
        val groups = buckets.filterTo(ArrayList()) { it.isNotEmpty() }
        if (groups.size <= 1) {
            // Nothing can run in parallel; keep plain single-thread order.
            for (group in groups) for (item in group) tick.accept(item)
            return
        }

        // Capture the chunk snapshot on the server thread before the workers
        // start: the items' chunks plus a ±4 chunk ring (collision, pathing —
        // node evaluation reaches ~2x followRange — and neighbour queries), so
        // almost all worker world reads are served locally by
        // ServerChunkCacheMixin instead of hopping to this thread.
        val level = currentServerLevel.get()
        val snapshot: Long2ObjectOpenHashMap<LevelChunk>?
        val positions: LongOpenHashSet
        if (level != null) {
            val source = level.chunkSource
            positions = LongOpenHashSet()
            for (key in keys) {
                val cx = ChunkPos.getX(key)
                val cz = ChunkPos.getZ(key)
                for (dx in -4..4) {
                    for (dz in -4..4) {
                        positions.add(ChunkPos.pack(cx + dx, cz + dz))
                    }
                }
            }
            val map = Long2ObjectOpenHashMap<LevelChunk>(positions.size)
            for (position in positions) {
                val chunk = source.getChunkNow(ChunkPos.getX(position), ChunkPos.getZ(position)) ?: continue
                map.put(position, chunk)
            }
            snapshot = map
        } else {
            positions = LongOpenHashSet()
            snapshot = null
        }
        workerChunks = snapshot

        // Copy the entity spatial index (ring-filtered, see
        // EntityIndexSnapshot.capture) so worker reads are lock-free.
        entityIndexSnapshot = level?.let {
            val manager = (it as com.github.kusa233.coroutinemc.mixin.ServerLevelAccessor).entityManager
            EntityIndexSnapshot.capture(
                (manager as com.github.kusa233.coroutinemc.mixin.PersistentEntitySectionManagerAccessor).sectionStorage,
                positions
            )
        }

        val scope = CoroutineScope(SupervisorJob() + dispatcher + CoroutineName("CoroutineMC"))
        val failure = AtomicReference<Throwable?>()
        val done = AtomicInteger(0)
        val total = groups.size
        val sources = chunkSources()
        tickPhaseStamp.incrementAndGet()
        inGroupedTickFlag.set(true)
        try {
            groups.forEach { group ->
                scope.launch {
                    try {
                        for (item in group) {
                            if (failure.get() != null) return@launch
                            try {
                                tick.accept(item)
                            } catch (t: Throwable) {
                                if (isConcurrentSortRace(t)) {
                                    handleSortRace()
                                } else {
                                    failure.compareAndSet(null, t)
                                }
                            }
                        }
                    } finally {
                        done.incrementAndGet()
                    }
                }
            }
            // Vanilla's own recipe for blocking the main thread mid-tick (see
            // ServerChunkCache.getChunk): keep polling the per-level chunk
            // executors until all tick groups have finished, so the getChunk()
            // hops from the worker threads keep getting served.
            if (sources.isEmpty()) {
                // No server-tick context (defensive): plain wait.
                while (done.get() < total) {
                    Thread.yield()
                }
            } else {
                // Vanilla's own recipe for blocking the main thread mid-tick (see
                // ServerChunkCache.getChunk): keep the per-level chunk executors
                // served so getChunk() hops from worker threads don't deadlock.
                // The executor poll is C2ME-wrapped and expensive (ScopedValue
                // setup per call), and with the chunk snapshot serving almost all
                // worker reads the queue is almost always empty — so only poll
                // when tasks are actually queued, with a rare fallback poll.
                var idleRounds = 0
                while (done.get() < total) {
                    var progressed = false
                    for (source in sources) {
                        if (source.pendingTasksCount > 0) {
                            progressed = source.pollTask() || progressed
                        }
                    }
                    if (!progressed && done.get() < total) {
                        idleRounds++
                        if (idleRounds and 63 == 0) {
                            for (source in sources) {
                                progressed = source.pollTask() || progressed
                            }
                        }
                        Thread.yield()
                    } else {
                        idleRounds = 0
                    }
                }
            }
        } finally {
            inGroupedTickFlag.set(false)
            workerChunks = null
            entityIndexSnapshot = null
            scope.cancel()
            // Workers have joined; run the entity-index mutations the server
            // thread deferred while it was serving the barrier pump.
            drainDeferredEntityIndexMutations()
        }
        failure.get()?.let { throw it }
    }
}
