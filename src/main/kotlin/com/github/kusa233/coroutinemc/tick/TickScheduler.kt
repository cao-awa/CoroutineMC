package com.github.kusa233.coroutinemc.tick

import com.github.kusa233.coroutinemc.config.CoroutineConfig
import com.github.kusa233.coroutinemc.config.CoroutineType
import com.github.kusa233.coroutinemc.mixin.accessor.PersistentEntitySectionManagerAccessor
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineName
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap
import it.unimi.dsi.fastutil.longs.LongOpenHashSet
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerTickEvents
import net.minecraft.core.BlockPos
import net.minecraft.server.level.ServerChunkCache
import net.minecraft.server.level.ServerLevel
import net.minecraft.util.RandomSource
import net.minecraft.world.level.ChunkPos
import net.minecraft.world.level.Level
import net.minecraft.world.level.block.state.BlockState
import net.minecraft.world.level.chunk.LevelChunk
import net.minecraft.world.level.entity.EntityTickList
import net.minecraft.world.level.material.FluidState
import net.minecraft.world.level.material.Fluids
import org.apache.logging.log4j.LogManager
import java.io.File
import java.util.Collections
import java.util.WeakHashMap
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import java.util.concurrent.locks.LockSupport
import java.util.function.Consumer
import java.util.function.ToLongFunction

/**
 * Core scheduler of CoroutineMC.
 *
 * Every vanilla tick phase that we parallelize (entity ticks, block entity
 * ticks) funnels through [runGrouped]:
 *
 *  1. Items are grouped by their chunk key. With
 *     [CoroutineConfig.atomicChunkTick] = true a chunk is an ATOMIC work
 *     unit — every item of a chunk lands in the same group and keeps its
 *     original vanilla order (interactions inside one chunk — pushes,
 *     breeding, pathing starts — stay sequential), and a chunk heavier than
 *     one group's share simply becomes an oversized group. With the default
 *     atomicChunkTick = false dense chunks are split across groups for
 *     maximum worker utilization at the cost of intra-chunk ordering (see
 *     runGrouped's KDoc for the full trade-off).
 *  2. Each group becomes one coroutine. All groups are launched together on
 *     the dispatcher selected by [CoroutineConfig.type]; inside a group items
 *     are ticked strictly sequentially, in original vanilla order.
 *  3. The calling (server) thread waits until every group has finished, so
 *     each vanilla tick phase remains an atomic barrier — the rest of the
 *     vanilla tick loop cannot observe a half-ticked world. A watchdog dumps
 *     all worker stacks and fails the tick if a phase does not complete
 *     within [PHASE_WATCHDOG_NANOS] (a silent infinite spin is worse than a
 *     crash report).
 *  4. The first exception thrown by any item is recorded and re-thrown after
 *     all groups complete, mirroring vanilla's "a crashing tick crashes the
 *     server" behaviour instead of swallowing it.
 *
 * The wait in (3) is NOT a plain park: vanilla's chunk system only executes
 * on the server thread, and any world access from a worker that misses the
 * chunk snapshot (`ServerChunkCache.getChunk`) hops a task back to the
 * per-level `mainThreadProcessor` executor and joins it. A merely-parked
 * server thread never serves those hops and the server deadlocks. The
 * barrier therefore keeps polling each level's chunk executor while the
 * groups run, parking for 50us between polls. Continuous polling is ruled
 * out because each poll is wrapped by C2ME in a ScopedValue context whose
 * per-call setup cost dominates the whole phase; the snapshot makes hops
 * rare, so the queue-gated pump (poll only while work is actually queued,
 * with a rare fallback poll for uncounted work) bounds both sides.
 */
object TickScheduler {

    private val LOGGER = LogManager.getLogger("TickScheduler")

    /**
     * Guards vanilla collections that are mutated from tick worker threads
     * while the server thread is in the barrier (e.g. [EntityTickList]
     * and Level's block entity ticker lists). Never held while ticking.
     *
     * CONSTRAINT — code inside a LOCK critical section must never call
     * anything that can hop back to the main thread (getChunk on a worker
     * misses the snapshot, Level.getBlockState beyond the ring, …). A worker
     * holding LOCK while parked on a hop means the main thread's pump can
     * serve that hop only after acquiring LOCK — which the worker still
     * holds — classic deadlock. Every current user (add/remove/contains on
     * EntityTickList, addBlockEntityTicker routing) is a pure in-memory
     * operation; keep it that way.
     */
    @JvmField
    val LOCK = Any()

    /**
     * Dedicated monitor for Entity riding-graph mutations (startRiding,
     * removeVehicle/stopRiding, ejectPassengers, addPassenger,
     * removePassenger) during grouped ticks. Kept separate from [LOCK] so
     * riding callbacks (e.g. game events / pose updates) cannot form a
     * lock-order cycle with entity-list locks.
     */
    @JvmField
    val RIDING_LOCK = Any()

    /**
     * Phase context, THREAD-SCOPED: true only on the server thread while it
     * runs [runGrouped] and on each group's worker thread for the coroutine's
     * lifetime. Deliberately NOT a global flag: on an integrated server the
     * client render thread shares the JVM, and a wall-clock-true global makes
     * every "worker branch" in our mixins match on the RENDER thread too —
     * its ClientLevel.setBlock would be deferred into the server's drain
     * queue and replayed later on the server thread, mutating client chunk
     * maps under the renderer's feet (seen as "null key in entry: null=null"
     * from SectionCopy's ImmutableMap.copyOf mid-iteration). The render
     * thread never sets this, so it always takes every mixin's vanilla path.
     */
    private val inGroupedTickLocal = ThreadLocal.withInitial<Boolean> { false }

    /** True while [runGrouped] executes tick work on this thread. */
    @JvmStatic
    val inGroupedTick: Boolean
        get() = inGroupedTickLocal.get()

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
    fun isInGroupedTick(): Boolean = inGroupedTickLocal.get()

    /** True on the server thread inside ServerLevel.tick (see ServerLevelMixin). */
    @JvmStatic
    fun isServerTickThread(): Boolean = currentServerLevel.get() != null

    /**
     * Main-thread work deferred while tick groups run: the live world (block
     * writes, block-entity dirty marks, chunk-status changes, ChunkMap entity
     * trackers, the entity spatial index's move/remove callbacks, entity
     * spawns) is never touched mid-phase — workers read the per-phase
     * immutable snapshots and the phase-local block overlay instead, and the
     * barrier pump must never block on shared structures. Queued work is
     * drained on the server thread, in call order, after the groups join;
     * failures are re-thrown as tick exceptions (a silently dropped write is
     * a corrupted world).
     */
    private val deferredMainThreadWork = ConcurrentLinkedQueue<Runnable>()

    @JvmStatic
    fun deferMainThreadWork(work: Runnable) {
        deferredMainThreadWork.add(work)
    }

    /** First failure of the last drain, re-thrown by the owning phase. */
    private val drainFailure = AtomicReference<Throwable?>()

    private fun drainDeferredMainThreadWork() {
        // Drain window flag, THREAD-SCOPED (server thread only): the neighbor
        // updater is serialized against this window (see CollectingNeighborUp-
        // dateMixin). ThreadLocal — not global — so the integrated server's
        // render thread never matches the window and never trips the
        // foreign-entry warn or needlessly locks the client level's own
        // updater instance.
        foreignUpdaterEntries.set(0)
        drainingMainThreadWorkLocal.set(true)
        try {
            while (true) {
                val work = deferredMainThreadWork.poll() ?: break
                try {
                    work.run()
                } catch (t: Throwable) {
                    LOGGER.error("Deferred main-thread work failed (re-thrown as tick exception)", t)
                    drainFailure.compareAndSet(null, t)
                }
            }
        } finally {
            drainingMainThreadWorkLocal.set(false)
        }
    }

    /** True while deferred setBlock replays run on the server thread (drain window). */
    private val drainingMainThreadWorkLocal = ThreadLocal.withInitial<Boolean> { false }

    @JvmStatic
    fun isDrainingMainThreadWork(): Boolean = drainingMainThreadWorkLocal.get()

    /**
     * A non-server thread entered the neighbor updater during the drain
     * window — the exact interleaving that corrupts its unsynchronized
     * ArrayDeque (NoSuchElementException at pop). Rate-limited to the first
     * occurrence per window: every extra one is counted, not logged.
     */
    @JvmStatic
    fun warnForeignUpdaterEntry() {
        val count = foreignUpdaterEntries.incrementAndGet()
        if (count == 1L) {
            LOGGER.warn(
                "Non-server thread touched the neighbor updater during the deferred drain (count so far: {}); " +
                    "this interleaving corrupts vanilla's update queue",
                count,
                RuntimeException("foreign updater entry (first in this drain)")
            )
        }
    }

    private val foreignUpdaterEntries = AtomicLong(0)

    /**
     * Phase-local block overlay (see LevelMixin): worker setBlock/removeBlock
     * writes land here first so every same-phase reader sees them; the drain
     * replays them onto the real chunks on the server thread in call order.
     * Values are [BlockState]s plus the [BLOCK_REMOVED] marker for removes.
     *
     * ConcurrentHashMap, NOT fastutil: workers call recordWorkerSetBlock and
     * getWorkerOverlayBlockState concurrently, and a fastutil open-addressing
     * table has no concurrency story — one thread rehashing while another
     * writes drops entries silently (no crash, just a lost block write the
     * overlay read and the drained chunk then disagree on). The boxing cost
     * of Long keys is acceptable because writes are the low-frequency path.
     *
     * The overlay's lifecycle is exactly ONE phase: created before the
     * groups launch, drained and cleared after they join. It must never
     * survive into the next phase — stale overlay entries would mask real
     * chunk states for every worker read.
     */
    @Volatile
    private var blockOverlay: ConcurrentHashMap<Long, Any>? = null

    /** Marker overlay value: "removeBlock was called here, fluid-or-air applies". */
    @JvmStatic
    val BLOCK_REMOVED = Any()

    /** Level whose phase the overlay belongs to (workers read it read-only). */
    @Volatile
    private var overlayLevel: ServerLevel? = null

    @JvmStatic
    fun recordWorkerSetBlock(level: Level, pos: BlockPos, state: BlockState) {
        if (level !== overlayLevel) return
        blockOverlay?.put(pos.asLong(), state)
    }

    /** Replay of a worker's overlay write failed at drain time — diagnose it. */
    @JvmStatic
    fun warnOverlayWriteLost(level: Level, pos: BlockPos, expected: BlockState) {
        val actual = level.getBlockState(pos)
        if (actual == expected) {
            return
        }
        LOGGER.warn(
            "Overlay write lost at {}: expected {}, chunk holds {} — vanilla dropped the setBlock replay",
            pos.toShortString(),
            expected,
            actual
        )
    }

    @JvmStatic
    fun recordWorkerRemoveBlock(level: Level, pos: BlockPos) {
        if (level !== overlayLevel) return
        blockOverlay?.put(pos.asLong(), BLOCK_REMOVED)
    }

    /**
     * Overlay answer for a worker getBlockState: null when the position was
     * not written this phase (caller falls through to the chunk snapshot).
     */
    @JvmStatic
    fun getWorkerOverlayBlockState(level: Level, pos: BlockPos): BlockState? {
        if (!inGroupedTick) return null
        if (currentServerLevel.get() != null) return null
        if (level !== overlayLevel) return null
        val overlay = blockOverlay ?: return null
        val value = overlay[pos.asLong()] ?: return null
        if (value !== BLOCK_REMOVED) {
            @Suppress("UNCHECKED_CAST")
            return value as BlockState
        }
        // removeBlock semantics: fluid state if present, else air. The fluid
        // read itself goes through the chunk snapshot (read-only, safe).
        val fluid = overlayLevel?.getFluidState(pos) ?: Fluids.EMPTY.defaultFluidState()
        return fluid.createLegacyBlock()
    }

    /**
     * Overlay answer for a worker getFluidState: null when the position was
     * not written this phase (caller falls through to the chunk snapshot).
     *
     * MUST agree with [getWorkerOverlayBlockState]: the explosion ray walk
     * (ServerExplosion.calculateExplodedPositions) attenuates by
     * max(block, fluid) explosion resistance — answering overlay-AIR for
     * the block while the real chunk still holds water would make every
     * subsequent same-phase blast die in "watered air" (resistance 100),
     * i.e. the stone-generator breakage where the drops-protecting water
     * also protects the blocks. A plain setBlock defers the STATE, so its
     * fluid follows the deferred state (AIR -> empty fluid, water block ->
     * water); removeBlock preserves the real fluid, so the marker defers
     * here.
     */
    @JvmStatic
    fun getWorkerOverlayFluidState(level: Level, pos: BlockPos): FluidState? {
        if (!inGroupedTick) return null
        if (currentServerLevel.get() != null) return null
        if (level !== overlayLevel) return null
        val overlay = blockOverlay ?: return null
        val value = overlay[pos.asLong()] ?: return null
        if (value === BLOCK_REMOVED) return null // fluid preserved: vanilla answer
        @Suppress("UNCHECKED_CAST")
        return (value as BlockState).fluidState
    }

    /** The ServerLevel currently ticking on this thread (see ServerLevelMixin). */
    private val currentServerLevel = ThreadLocal<ServerLevel?>()

    /** Seed of the level currently ticking; seeds the per-worker random streams. */
    @Volatile
    private var currentLevelSeed = 0L

    // ─── cmcInfo HUD stats (optional Carpet integration) ──────────────────
    // Per-server-tick load accounting for the Carpet HUD logger "cmcInfo":
    // total wall time of runGrouped phases, per-worker-thread tick time, and
    // the maximum group count among the tick's phases. finishHudTick()
    // publishes an immutable snapshot and resets the accumulators at
    // END_SERVER_TICK; the HUD reads only the snapshot, so it never observes
    // mid-tick state.
    private val hudTotalNanos = AtomicLong()
    private val hudWorkerNanos = ConcurrentHashMap<Thread, AtomicLong>()

    @Volatile
    private var hudGroups = 0

    @Volatile
    private var hudSnapshot = HudSnapshot.EMPTY

    /** Latest completed server-tick HUD snapshot (see cmcInfo). */
    @JvmStatic
    fun hudSnapshot(): HudSnapshot = hudSnapshot

    private fun recordHudPhase(startNanos: Long, groups: Int) {
        hudTotalNanos.addAndGet(System.nanoTime() - startNanos)
        if (groups > hudGroups) hudGroups = groups
    }

    private fun recordHudWorker(thread: Thread, nanos: Long) {
        if (nanos <= 0L) return
        hudWorkerNanos.computeIfAbsent(thread) { AtomicLong() }.addAndGet(nanos)
    }

    /** Snapshot and reset the per-tick HUD accumulators (END_SERVER_TICK). */
    @JvmStatic
    fun finishHudTick() {
        val workers = hudWorkerNanos.entries
            .sortedBy { it.key.id }
            .map { it.value.get() }
        hudSnapshot = HudSnapshot(hudTotalNanos.get(), workers, hudGroups)
        hudTotalNanos.set(0L)
        hudWorkerNanos.clear()
        hudGroups = 0
    }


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
     * EntitySectionStorageMixin), captured per phase on the server thread and
     * served lock-free to every reader while tick groups run.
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
        ServerTickEvents.END_SERVER_TICK.register { _ -> finishHudTick() }
    }

    @JvmStatic
    fun beginServerLevelTick(level: ServerLevel) {
        if (serverThread == null) {
            serverThread = Thread.currentThread()
        }
        val ticks = (levelTickCounts[level] ?: 0) + 1
        levelTickCounts[level] = ticks
        if (ticks == LEVEL_SETTLE_TICKS && level !in announcedEngagement &&
            currentConfig.enabled && currentConfig.type != CoroutineType.MAIN
        ) {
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
     * get a private stream instead: same roll distributions, no shared state.
     *
     * The seed derives from (level seed, phase stamp, group index) — NOT from
     * the thread id — so a given world state and group assignment replays the
     * same random sequence, keeping runs reproducible.
     */
    @JvmStatic
    fun getWorkerRandom(): RandomSource? {
        if (!inGroupedTick) return null
        if (currentServerLevel.get() != null) return null
        val seed = workerPhaseSeed.get() ?: return null
        var state = workerRandomState.get()
        if (state == null || state.seed != seed) {
            state = WorkerRandomState(seed, RandomSource.create(seed))
            workerRandomState.set(state)
        }
        return state.random
    }

    /**
     * RandomSource for code running on the server thread OUTSIDE a level
     * tick — chiefly the DRAIN/replay of deferred work: entities spawned
     * there capture a random into their brain (AcquirePoi's
     * JitteredLinearRetry grabs ServerLevel.getRandom at capture time), and
     * that captured source is later rolled on a WORKER during the entity
     * phase. Handing out the level's ThreadingDetector-guarded random here
     * means a cross-thread use later — C2ME's async catcher fires. A plain
     * unguarded source (seeded ad hoc, for variance) is safe to roll from
     * any thread.
     */
    @JvmStatic
    fun getReplayRandom(): RandomSource? {
        if (!isDrainingMainThreadWork()) return null
        return replayRandom ?: RandomSource.create(System.nanoTime()).also { replayRandom = it }
    }

    @Volatile
    private var replayRandom: RandomSource? = null

    /**
     * Per-worker phase seed (see [getWorkerRandom]); set by each group
     * coroutine before it starts ticking items, cleared afterwards.
     */
    private val workerPhaseSeed = ThreadLocal<Long?>()

    /**
     * Chunk snapshot lookup for worker threads (null on the server thread,
     * client, or outside a grouped tick). Hits are returned directly instead
     * of hopping a task to the main thread; misses fall through to vanilla.
     * Chunk coordinates are only unique within a level: a portal lookup in
     * another dimension must not reuse the ticking level's chunk.
     */
    @JvmStatic
    fun getWorkerChunk(level: ServerLevel, packed: Long): LevelChunk? {
        if (!inGroupedTick) return null
        if (currentServerLevel.get() != null) return null
        val chunk = workerChunks?.get(packed) ?: return null
        return if (chunk.level === level) chunk else null
    }

    /**
     * True when called from a tick worker (not the server thread, the client
     * render thread, or outside a grouped tick — the phase flag is
     * thread-scoped, so the render thread never matches). Out-of-snapshot
     * chunk lookups from workers still follow the vanilla hop path —
     * answering "not loaded" would feed structural checks silently wrong
     * values.
     */
    @JvmStatic
    fun isWorkerTickThread(): Boolean =
        inGroupedTick && currentServerLevel.get() == null

    // ─── Server-thread round-trips (worker → owner execution) ────────────

    /**
     * The server's own main thread, recorded at level-tick begin. Round-trip
     * routing keys on THREAD IDENTITY (not tick context): the server thread
     * is the executor of everything server-side and must never wait on the
     * round-trip queue for itself.
     */
    @Volatile
    private var serverThread: Thread? = null

    /** Thread-identity check: true on the server's main thread, tick or not. */
    @JvmStatic
    fun isOnServerThread(): Boolean = Thread.currentThread() == serverThread

    private class ServerTask(val run: Runnable)

    /** Work handed from tick workers to the real server thread. */
    private val serverTasks = java.util.concurrent.ConcurrentLinkedQueue<ServerTask>()

    /**
     * Submit [call] for execution on the server thread and block the caller
     * until it returns the result. Serves worker contexts inside a grouped
     * tick: the phase barrier pumps this queue while the server thread waits
     * for the phase's groups, so a blocked worker's round-trip is served
     * WITHOUT the phase ever finishing — the worker is one of the groups
     * the barrier is waiting on. The server thread itself executes inline
     * (identity, never waits for itself).
     */
    @JvmStatic
    fun <T> runOnServerThreadAndCall(call: java.util.concurrent.Callable<T>): T {
        if (Thread.currentThread() == serverThread) {
            return call.call()
        }
        val future = java.util.concurrent.CompletableFuture<T>()
        val caller = Thread.currentThread()
        serverTasks.add(ServerTask {
            try {
                future.complete(call.call())
            } catch (t: Throwable) {
                future.completeExceptionally(t)
            } finally {
                // Event-driven wakeup: the worker is parked below waiting for
                // this future, and a timed park can oversleep massively (the
                // OS timer quantum dwarfs the nominal 50us — measured avg
                // 1.9ms on Windows, spikes to tens of ms). Hand it the permit
                // so it returns immediately.
                LockSupport.unpark(caller)
            }
        })
        // Same on the barrier side: the server thread may be mid-heartbeat-park
        // — hand it a permit so it wakes NOW and pumps this task instead of
        // sleeping the rest of its quantum.
        serverThread?.let(LockSupport::unpark)
        while (!future.isDone) {
            LockSupport.parkNanos(50_000L)
        }
        return future.join()
    }

    /** Server-thread-only: run every queued worker round-trip. */
    private fun pumpServerTasks() {
        while (true) {
            val task = serverTasks.poll() ?: break
            try {
                task.run.run()
            } catch (t: Throwable) {
                LOGGER.error("Server-thread round-trip failed", t)
            }
        }
    }

    /**
     * Per-phase entity index snapshot (null outside a grouped tick); served
     * lock-free by EntitySectionStorageMixin to every reader while groups
     * run. Never null while a grouped tick is in progress — even an empty
     * index is a real snapshot object, so the mixin never falls back to the
     * non-thread-safe vanilla path mid-phase.
     */
    @JvmStatic
    fun getEntityIndexSnapshot(): EntityIndexSnapshot? {
        if (!inGroupedTick) return null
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

    /**
     * Entities tick through coroutine groups (false = untouched vanilla
     * loop). MID-TICK CONTRACT: folds in the per-level settle window, which
     * is decided from the server-tick ThreadLocal — this value is only
     * meaningful when queried inside ServerLevel.tick (the mixin gates are);
     * outside a tick (e.g. a command) it reads false regardless of reality.
     */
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

    /** Only Dispatchers.Default is supported for CPU-bound tick work. */
    private val dispatcher: CoroutineDispatcher
        get() = Dispatchers.Default

    /** Master switch; false routes every tick phase through the vanilla loop. */
    @JvmStatic
    fun setEnabled(value: Boolean) = updateConfig { it.enabled = value }

    @JvmStatic
    fun setEntitiesAsync(value: Boolean) = updateConfig { it.asyncEntities = value }

    @JvmStatic
    fun setBlockEntitiesAsync(value: Boolean) = updateConfig { it.asyncBlockEntities = value }

    /**
     * Runtime toggle for neighbor_entity_tick (effective only while
     * atomic_chunk_tick is on — see [CoroutineConfig.neighborEntityTick]).
     */
    @JvmStatic
    fun setNeighborEntityTick(value: Boolean) = updateConfig { it.neighborEntityTick = value }

    /** Runtime toggle for race_entity_retry (see [CoroutineConfig.raceEntityRetry]). */
    @JvmStatic
    fun setRaceEntityRetry(value: Boolean) = updateConfig { it.raceEntityRetry = value }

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

    /**
     * Entity ticks DROPPED to concurrent position sort races. With
     * [CoroutineConfig.raceEntityRetry] on (the default) a raced tick is
     * retried first and a recovered retry is not a drop — only a retry that
     * races again (or a race with retry disabled) reaches this counter.
     */
    @JvmStatic
    val sortRaceCount: Long
        get() = sortRaces.get()

    private fun handleSortRace() {
        val races = sortRaces.incrementAndGet()
        if (races % 1000L == 1L) {
            LOGGER.warn(
                "Dropped {} entity ticks to sort races so far (each retried once while race_entity_retry is on; a counted drop means the retry raced again or retry is off — see isConcurrentSortRace)",
                races
            )
        }
    }

    /** Watchdog budget for one parallel phase before it is treated as hung. */
    private const val PHASE_WATCHDOG_NANOS = 2_500_000_000L

    /**
     * ±4 chunk ring around [keys] — the coverage set of the worker snapshots
     * (chunk map and entity index): worker lookups inside it are served
     * locally; outside it they take the vanilla main-thread hop.
     */
    private fun ringOf(keys: List<Long>): LongOpenHashSet {
        val positions = LongOpenHashSet()
        for (key in keys) {
            val cx = ChunkPos.getX(key)
            val cz = ChunkPos.getZ(key)
            for (dx in -4..4) {
                for (dz in -4..4) {
                    positions.add(ChunkPos.pack(cx + dx, cz + dz))
                }
            }
        }
        return positions
    }

    /**
     * Captures the entity spatial index for [positions] on the server thread
     * — the phase's lock-free copy shared by the neighbor merge (early) and
     * the worker reads (late).
     */
    private fun captureEntityIndex(level: ServerLevel, positions: LongOpenHashSet): EntityIndexSnapshot {
        return EntityIndexSnapshot.capture(
            (level.entityManager as PersistentEntitySectionManagerAccessor).sectionStorage,
            positions
        )
    }

    /**
     * Partitions [items] into cost-balanced coroutine groups and ticks them
     * concurrently, according to [CoroutineConfig.atomicChunkTick]:
     *
     *  - `true`: a chunk (the [keyOf] value) is an ATOMIC work
     *    unit — all items of a chunk land in one group and keep their
     *    original vanilla order. Cross-item interactions inside a chunk
     *    (pushes, breeding, same-tile inventories) stay sequential. Chunks
     *    are dealt whole to the currently lightest group, weighted by entity
     *    count; a chunk heavier than one group's fair share simply forms an
     *    oversized group, which is acceptable (it serializes that chunk,
     *    like vanilla would).
     *  - `false`: dense chunks are SPLIT across groups up to each group's
     *    fair share (round-robin on the chunk's item list). Every worker
     *    stays busy even when one chunk holds most entities — but entities
     *    in the SAME chunk then tick concurrently on different threads:
     *    same-chunk interaction order is no longer vanilla, and reads of a
     *    neighbour mid-tick can observe its half-updated state. Choose this
     *    only for farms where throughput matters more than intra-chunk
     *    ordering.
     *
     * Blocks the calling (server) thread until all groups finished (tick
     * barrier), keeping the vanilla chunk executors served in the meantime.
     * A phase that exceeds [PHASE_WATCHDOG_NANOS] dumps every worker's stack
     * and fails the tick instead of spinning silently forever.
     */
    @JvmStatic
    fun <T> runGrouped(items: List<T>, keyOf: ToLongFunction<T>, tick: Consumer<T>) {
        if (items.isEmpty()) return
        val hudPhaseStart = System.nanoTime()
        val count = groupCount
        // Group the items by their chunk key (grouping policy lives in
        // ChunkGrouper/NeighborEntityMerger, decoupled from the deal below),
        // preserving vanilla order within each chunk.
        val grouped = groupByChunk(items, keyOf)
        // Chunk keys BEFORE any merging: the worker snapshot ring below must
        // cover EVERY ticking chunk, even ones a merge folds into a root.
        val originalKeys = ArrayList(grouped.keys)
        val atomicChunks = currentConfig.atomicChunkTick
        // neighbor_entity_tick pre-deal pass: no-ops for non-entity phases and
        // single-chunk phases. The pass probes the phase's own lock-free
        // entity index, so that index is captured EARLY (from the pre-merge
        // keys) and reused for the workers below.
        var mergeIndex: EntityIndexSnapshot? = null
        var mergeRing: LongOpenHashSet? = null
        if (currentConfig.neighborEntityTick && atomicChunks && originalKeys.size >= 2) {
            val mergeLevel = currentServerLevel.get()
            if (mergeLevel != null) {
                mergeRing = ringOf(originalKeys)
                mergeIndex = captureEntityIndex(mergeLevel, mergeRing)
                NeighborEntityMerger.merge(grouped, items, mergeIndex)
            }
        }
        val byKey = grouped.byKey
        val keys = grouped.keys
        @Suppress("UNCHECKED_CAST")
        val buckets = Array(count) { ArrayList<T>() }
        val sizes = IntArray(count)
        if (atomicChunks) {
            // Greedy weighted deal of WHOLE chunks: every chunk goes to the
            // currently lightest group by accumulated entity count. Chunks are
            // considered largest-first so a dense chunk claims a fresh group
            // instead of piling onto a half-full one.
            keys.sortByDescending { byKey.get(it)!!.size }
            for (key in keys) {
                var group = 0
                for (i in 1 until count) {
                    if (sizes[i] < sizes[group]) group = i
                }
                val chunk = byKey.get(key)!!
                buckets[group].addAll(chunk)
                sizes[group] += chunk.size
            }
        } else {
            // Count-balanced deal that SPLITS oversized chunks: each chunk's
            // items are dealt round-robin onto the currently lightest group,
            // capped at the group's fair share (ceil(total/groups)). Small
            // chunks still land whole in one group; only chunks exceeding one
            // group's share are spread across several workers.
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
        }
        val groups = buckets.filterTo(ArrayList()) { it.isNotEmpty() }
        if (groups.size <= 1) {
            // Nothing can run in parallel; keep plain single-thread order.
            for (group in groups) for (item in group) tick.accept(item)
            recordHudPhase(hudPhaseStart, groups.size)
            return
        }

        // Capture the chunk snapshot on the server thread before the workers
        // start: the items' chunks plus a ±4 chunk ring (collision, pathing —
        // node evaluation reaches ~2x followRange — and neighbour queries), so
        // almost all worker world reads are served locally by
        // ServerChunkCacheMixin instead of hopping to this thread. The ring is
        // computed from the PRE-MERGE keys so merged-in chunks keep their
        // full coverage.
        val level = currentServerLevel.get()
        val snapshot: Long2ObjectOpenHashMap<LevelChunk>?
        val positions: LongOpenHashSet
        if (level != null) {
            val source = level.chunkSource
            positions = mergeRing ?: ringOf(originalKeys)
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
        // EntityIndexSnapshot.capture) so worker reads are lock-free. capture
        // never returns null — an empty index is a real (empty) snapshot, so
        // the read mixin never falls back to the non-thread-safe vanilla path
        // mid-phase. The neighbor merge already captured this phase's index
        // (from the same pre-merge ring); reuse it.
        entityIndexSnapshot = level?.let {
            mergeIndex ?: captureEntityIndex(it, positions)
        }

        val scope = CoroutineScope(SupervisorJob() + dispatcher + CoroutineName("CoroutineMC"))
        val failure = AtomicReference<Throwable?>()
        val done = AtomicInteger(0)
        val total = groups.size
        val sources = chunkSources()
        val stamp = tickPhaseStamp.incrementAndGet()
        blockOverlay = ConcurrentHashMap()
        overlayLevel = level
        drainFailure.set(null)
        val phaseStartNanos = System.nanoTime()
        val watchDogFired = AtomicBoolean(false)
        // Phase context is THREAD-SCOPED: the server thread sets its own flag
        // here, each group coroutine sets its worker's flag at launch. The
        // integrated server's render thread never sets it, so every mixin's
        // "worker branch" stays unreachable from the client (that leak is
        // what corrupted client chunk maps mid-iteration — see the flag's
        // KDoc). Save/restore so nested phases cannot clear an outer one.
        val previousInGroupedTick = inGroupedTickLocal.get()
        inGroupedTickLocal.set(true)
        try {
            groups.forEachIndexed { groupIndex, group ->
                scope.launch {
                    val workerThread = Thread.currentThread()
                    val workerStartNanos = System.nanoTime()
                    // This worker owns its phase context until its coroutine
                    // ends — including after a watchdog timeout, which keeps
                    // late workers on the deferred protocol all by itself.
                    inGroupedTickLocal.set(true)
                    // Deterministic per-(phase, group) random seed (see
                    // getWorkerRandom): same world state replays the same
                    // rolls regardless of which OS thread runs the group.
                    workerPhaseSeed.set(
                        currentLevelSeed xor (stamp shl 32) xor (groupIndex.toLong() * -0x61C8864680B583EBL)
                    )
                    try {
                        for (item in group) {
                            if (failure.get() != null) return@launch
                            try {
                                tick.accept(item)
                            } catch (t: Throwable) {
                                if (isConcurrentSortRace(t)) {
                                    if (currentConfig.raceEntityRetry) {
                                        // race_entity_retry: the aborted tick
                                        // is retried ONCE on this worker — by
                                        // now the racing neighbour's write has
                                        // usually landed and the sort settles,
                                        // so the entity's tick completes
                                        // instead of being silently dropped. A
                                        // RECOVERED retry is not a drop and is
                                        // not counted; only a retry that races
                                        // again (or retry disabled below) is a
                                        // real drop and reaches
                                        // handleSortRace.
                                        try {
                                            tick.accept(item)
                                        } catch (t2: Throwable) {
                                            if (isConcurrentSortRace(t2)) {
                                                handleSortRace()
                                            } else {
                                                failure.compareAndSet(null, t2)
                                            }
                                        }
                                    } else {
                                        // Retry disabled: the race drops the
                                        // tick outright.
                                        handleSortRace()
                                    }
                                } else {
                                    failure.compareAndSet(null, t)
                                }
                            }
                        }
                    } finally {
                        recordHudWorker(workerThread, System.nanoTime() - workerStartNanos)
                        workerPhaseSeed.set(null)
                        inGroupedTickLocal.set(false)
                        if (done.incrementAndGet() == total) {
                            // Event-driven wakeup: the last group to finish
                            // hands the barrier a permit so its heartbeat park
                            // returns immediately — the phase end is noticed
                            // now, not at the next timer slice (a timed park
                            // can oversleep massively: the OS timer quantum
                            // dwarfs the nominal 50us — measured avg 1.9ms on
                            // Windows, spikes to tens of ms).
                            serverThread?.let(LockSupport::unpark)
                        }
                    }
                }
            }
            // Vanilla's own recipe for blocking the main thread mid-tick (see
            // ServerChunkCache.getChunk): keep polling the per-level chunk
            // executors until all tick groups have finished, so the getChunk()
            // hops from the worker threads keep getting served. The 50us park
            // between rounds is only the pump heartbeat for chunk-executor
            // tasks — the two waits that decide latency (phase completion,
            // round-trip arrivals) are EVENT-DRIVEN: the last group to finish
            // and every runOnServerThreadAndCall submission hand this thread
            // a permit (LockSupport.unpark), which breaks the park instantly
            // instead of letting it oversleep its quantum (timed parks
            // measured ~40x their nominal duration on some OS timers).
            // The watchdog below turns a phase that can never complete into a
            // stack dump + tick failure instead of a silent infinite spin.
            if (sources.isEmpty()) {
                // No server-tick context (defensive): plain wait. The loop
                // MUST also stop on the watchdog — a fired watchdog that only
                // logs leaves the server spinning forever with a stack dump
                // nobody acts on; breaking the loop turns the timeout into a
                // real tick failure.
                while (done.get() < total && !watchDogFired.get()) {
                    checkWatchdog(watchDogFired, phaseStartNanos, done, total, sources, failure)
                    pumpServerTasks()
                    LockSupport.parkNanos(50_000L)
                }
            } else {
                var idleRounds = 0
                while (done.get() < total && !watchDogFired.get()) {
                    checkWatchdog(watchDogFired, phaseStartNanos, done, total, sources, failure)
                    // Serve worker round-trips (portal search/creation and
                    // any other server-thread-owned work a blocked worker
                    // needs) while waiting for the phase's own groups: the
                    // barrier is otherwise idle here, and the worker parked
                    // on a round-trip is one of the groups being waited on.
                    pumpServerTasks()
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
                        LockSupport.parkNanos(50_000L)
                    } else {
                        idleRounds = 0
                    }
                }
            }
        } finally {
            workerChunks = null
            entityIndexSnapshot = null
            overlayLevel = null
            scope.cancel()
            // Restore the SERVER THREAD's own phase context in BOTH paths:
            // with the flag thread-scoped, late workers keep their own values
            // until their coroutines end, so the timeout path no longer needs
            // to poison this thread's flag to keep them on the deferred
            // protocol.
            inGroupedTickLocal.set(previousInGroupedTick)
            if (watchDogFired.get()) {
                // Timeout path: workers may STILL be running (tick.accept has
                // no suspension points, so scope.cancel() cannot stop them).
                // Do NOT drain — the replays would race the still-ticking
                // workers on the same world structures. Drop the phase-local
                // scratch instead and let the thrown timeout fail the tick.
                blockOverlay?.clear()
                blockOverlay = null
                deferredMainThreadWork.clear()
            } else {
                // Overlay lifecycle = one phase. Clear it before the drain
                // so the drain's chunk writes are the single source of truth
                // again for subsequent phases' reads.
                blockOverlay?.clear()
                blockOverlay = null
                drainDeferredMainThreadWork()
            }
            recordHudPhase(hudPhaseStart, total)
        }
        failure.get()?.let { throw it }
        drainFailure.get()?.let { throw it }
    }

    /**
     * Phase watchdog: fires once after [PHASE_WATCHDOG_NANOS] of waiting —
     * dumps every thread's stack, the phase's done/total and each chunk
     * executor's pending count, then fails the tick (the phase aborts, the
     * server crashes like any other tick exception — strictly better than
     * spinning silently forever).
     */
    private fun checkWatchdog(
        fired: AtomicBoolean,
        phaseStartNanos: Long,
        done: AtomicInteger,
        total: Int,
        sources: List<ServerChunkCache>,
        failure: AtomicReference<Throwable?>
    ) {
        if (System.nanoTime() - phaseStartNanos < PHASE_WATCHDOG_NANOS) return
        if (!fired.compareAndSet(false, true)) return
        val stacks = StringBuilder()
        for ((thread, stack) in Thread.getAllStackTraces()) {
            val name = thread.name
            if (name.startsWith("DefaultDispatcher-worker") || name.startsWith("Server thread") ||
                name.startsWith("CoroutineMC")
            ) {
                stacks.append("\n--- ").append(name).append(" (").append(thread.state).append(") ---")
                for (element in stack) {
                    stacks.append("\n    at ").append(element)
                }
            }
        }
        val pending = sources.joinToString { it.pendingTasksCount.toString() }
        LOGGER.error(
            "CoroutineMC tick phase did not complete within {} ms: done={}/{} pendingPerLevel=[{}]. Thread dumps follow.",
            PHASE_WATCHDOG_NANOS / 1_000_000L,
            done.get(),
            total,
            pending,
            stacks
        )
        failure.compareAndSet(
            null,
            IllegalStateException("CoroutineMC parallel tick phase timed out (done=${done.get()}/$total)")
        )
    }
}
