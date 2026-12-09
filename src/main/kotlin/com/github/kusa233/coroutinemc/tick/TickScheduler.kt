package com.github.kusa233.coroutinemc.tick

import com.github.kusa233.coroutinemc.config.CoroutineConfig
import com.github.kusa233.coroutinemc.config.CoroutineType
import com.github.kusa233.coroutinemc.mixin.PersistentEntitySectionManagerAccessor
import com.github.kusa233.coroutinemc.mixin.ServerLevelAccessor
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineName
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CompletableJob
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap
import it.unimi.dsi.fastutil.longs.LongOpenHashSet
import net.minecraft.CrashReport
import net.minecraft.ReportedException
import net.minecraft.core.BlockPos
import net.minecraft.server.level.ServerChunkCache
import net.minecraft.server.level.ServerLevel
import net.minecraft.util.RandomSource
import net.minecraft.util.profiling.Profiler
import net.minecraft.world.level.ChunkPos
import net.minecraft.world.level.Level
import net.minecraft.world.level.block.state.BlockState
import net.minecraft.world.level.chunk.LevelChunk
import net.minecraft.world.level.entity.EntitySectionStorage
import net.minecraft.world.level.material.FluidState
import net.minecraft.world.level.material.Fluids
import org.apache.logging.log4j.LogManager
import java.io.File
import java.util.Collections
import java.util.WeakHashMap
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.Executors
import java.util.concurrent.SynchronousQueue
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import java.util.concurrent.locks.LockSupport
import java.util.function.BooleanSupplier
import java.util.function.Consumer
import java.util.function.ToLongFunction
import java.util.concurrent.Callable

/**
 * Core scheduler of CoroutineMC.
 *
 * Every vanilla tick phase that we parallelize (entity ticks, block entity
 * ticks) funnels through [runGrouped]:
 *
 *  1. Items are grouped by their chunk key. With the default
 *     [CoroutineConfig.atomicChunkTick] = true a chunk is an ATOMIC work
 *     unit — every item of a chunk lands in the same group and keeps its
 *     original vanilla order (interactions inside one chunk — pushes,
 *     breeding, pathing starts — stay sequential), and a chunk heavier than
 *     one group's share simply becomes an oversized group. With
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
     * while the server thread is in the barrier (e.g. [net.minecraft.world.level.entity.EntityTickList]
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
            val work = ArrayList<Runnable>()
            while (true) {
                val w = deferredMainThreadWork.poll() ?: break
                work.add(w)
            }
            // Batch replay (see runReplayBatch): the phase's writes all
            // commit before any shape cascade runs — mid-batch cascades
            // dismantle multi-block structures (portals!).
            runReplayBatch(null, work)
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
     * THREAD-SCOPED, not global: with parallel dimensions each level's thread
     * owns its own phase state — a single slot would let one dimension's
     * phase overwrite another's while its workers still read it. Workers
     * inherit the value of the thread that launched their phase (inheritable
     * ThreadLocal), so a worker always sees its own dimension's overlay.
     *
     * The overlay's lifecycle is exactly ONE phase: created before the
     * groups launch, drained and cleared after they join. It must never
     * survive into the next phase — stale overlay entries would mask real
     * chunk states for every worker read.
     */
    private val blockOverlay = InheritableThreadLocal<ConcurrentHashMap<Long, Any>?>()

    /**
     * Registry of the ACTIVE overlays (one per level currently in a phase or
     * tick on some thread), so a DIRECT server-thread write can invalidate
     * its position in the destination dimension's overlay — the write is
     * the newest truth and must win over any stale deferred state (see
     * LevelMixin.coroutinemc$deferredSetBlock).
     */
    private val activeOverlays = java.util.concurrent.ConcurrentHashMap<ServerLevel, ConcurrentHashMap<Long, Any>>()

    /** Marker overlay value: "removeBlock was called here, fluid-or-air applies". */
    @JvmStatic
    val BLOCK_REMOVED = Any()

    /** Level whose phase the overlay belongs to (workers read it read-only). */
    private val overlayLevel = InheritableThreadLocal<ServerLevel?>()

    /** Publishes this thread's overlay as active for its level (drain-time removal). */
    @JvmStatic
    fun registerOverlay(level: ServerLevel?, overlay: ConcurrentHashMap<Long, Any>?) {
        if (level == null || overlay == null) return
        activeOverlays[level] = overlay
    }

    /** Removes this thread's overlay registration (phase/tick teardown). */
    @JvmStatic
    fun unregisterOverlay() {
        val level = overlayLevel.get() ?: return
        activeOverlays.remove(level)
        invalidatedOverlayPositions.remove(level)
    }

    /**
     * Positions invalidated by direct server-thread writes, per level — the
     * direct write is the newest truth, and a deferred replay for such a
     * position is STALE and must be skipped (see LevelMixin's replay
     * arbitration). Cleared with the overlay registration (teardown).
     */
    private val invalidatedOverlayPositions = java.util.concurrent.ConcurrentHashMap<ServerLevel, ConcurrentHashMap<Long, Boolean>>()

    /**
     * A direct server-thread write to [level] at [pos] is the newest truth.
     * Recorded ONLY while the level has an ACTIVE overlay (deferred writes
     * pending for the current phase/tick): without one, no deferred replay
     * exists that this write could supersede — and a mark recorded in an
     * overlay-less window (e.g. the overworld's fluid segment, which runs
     * BEFORE the entity phase creates its overlay) would survive into the
     * NEXT phase and falsely skip its deferred replays at that position —
     * the cross-tick staleness that broke lava flow.
     */
    @JvmStatic
    fun invalidateOverlays(level: net.minecraft.world.level.Level, pos: BlockPos) {
        if (level !is ServerLevel) return
        val overlay = activeOverlays[level] ?: return // no pending deferred state: nothing to supersede
        overlay.remove(pos.asLong())
        invalidatedOverlayPositions.computeIfAbsent(level) { ConcurrentHashMap() }[pos.asLong()] = true
    }

    /** True when a direct write superseded this position's deferred state. */
    @JvmStatic
    fun isOverlayInvalidated(level: ServerLevel, pos: BlockPos): Boolean =
        invalidatedOverlayPositions[level]?.get(pos.asLong()) == true

    @JvmStatic
    fun recordWorkerSetBlock(pos: BlockPos, state: BlockState) {
        val overlay = blockOverlay.get() ?: return
        overlay.put(pos.asLong(), state)
        overlayLevel.get()?.let { activeOverlays[it] = overlay }
    }    /**
     * Replay of a worker's overlay write "failed" at drain time.
     *
     * vanilla setBlock answers false BOTH for genuinely dropped writes
     * (unloaded/wrong-status chunk) and for benign same-state re-writes
     * (two deferred writes to one position in one tick: the second replay
     * finds the first already committed — vanilla's own sequential fluid
     * flow behaves the same). Only the former is a lost write: compare the
     * FINAL chunk state against the expectation and stay silent when the
     * world ended up correct.
     *
     * The level arrives EXPLICITLY (captured at defer time): the replay runs
     * on the server thread, whose thread-locals hold no level — and a
     * shared "current replay level" field would race between the parallel
     * dimensions' drains.
     */
    @JvmStatic
    fun warnOverlayWriteLost(level: ServerLevel, pos: BlockPos, expected: BlockState) {
        val actual = level.getBlockState(pos)
        if (actual == expected) {
            return // benign same-state re-write: the world is correct
        }
        LOGGER.warn(
            "Overlay write lost at {}: expected {}, chunk holds {} — vanilla dropped the setBlock replay",
            pos.toShortString(),
            expected,
            actual
        )
    }

    @JvmStatic
    fun recordWorkerRemoveBlock(pos: BlockPos) {
        blockOverlay.get()?.put(pos.asLong(), BLOCK_REMOVED)
    }

    /**
     * Overlay answer for a non-owner getBlockState (worker or dimension
     * thread): null when the position was not written in the current
     * phase/level-tick (caller falls through to the chunk snapshot).
     */
    @JvmStatic
    fun getWorkerOverlayBlockState(pos: BlockPos): BlockState? {
        if (isServerTickThread()) return null
        if (!inGroupedTick && !isDimensionThread()) return null
        val overlay = blockOverlay.get() ?: return null
        val value = overlay.get(pos.asLong()) ?: return null
        if (value !== BLOCK_REMOVED) {
            @Suppress("UNCHECKED_CAST")
            return value as BlockState
        }
        // removeBlock semantics: fluid state if present, else air. The fluid
        // read itself goes through the chunk snapshot (read-only, safe).
        val fluid = overlayLevel.get()?.getFluidState(pos) ?: Fluids.EMPTY.defaultFluidState()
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
    fun getWorkerOverlayFluidState(pos: BlockPos): FluidState? {
        if (isServerTickThread()) return null
        if (!inGroupedTick && !isDimensionThread()) return null
        val overlay = blockOverlay.get() ?: return null
        val value = overlay.get(pos.asLong()) ?: return null
        if (value === BLOCK_REMOVED) return null // fluid preserved: vanilla answer
        @Suppress("UNCHECKED_CAST")
        return (value as BlockState).fluidState
    }

    /** The ServerLevel currently ticking on this thread (see ServerLevelMixin). */
    private val currentServerLevel = ThreadLocal<ServerLevel?>()

    /**
     * Seed of the level currently ticking; seeds the per-worker random
     * streams. Thread-scoped (each parallel-dimension thread ticks its own
     * level) and inherited by the phase's workers.
     */
    private val currentLevelSeed = InheritableThreadLocal<Long>()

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
     * the ticking region captured on the level's tick thread at phase start, so
     * worker world reads hit a local map instead of hopping to the main
     * thread. Thread-scoped and inherited by the phase's workers — with
     * parallel dimensions, a single global slot would let one dimension's
     * phase overwrite another's snapshot mid-read.
     */
    private val workerChunks = InheritableThreadLocal<Long2ObjectOpenHashMap<LevelChunk>?>()

    /**
     * Immutable copy of the level's entity spatial index (see
     * EntitySectionStorageMixin), captured per phase on the level's tick
     * thread and served lock-free to every reader while tick groups run.
     * Thread-scoped for the same reason as [workerChunks].
     */
    private val entityIndexSnapshot = InheritableThreadLocal<EntityIndexSnapshot?>()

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

    /**
     * The server's own main thread, recorded at level-tick begin (every
     * level ticks through it). Ownership checks that must hold OUTSIDE a
     * level tick too (e.g. a portal round-trip fired from a post-tick
     * dimension-change path) test against THIS — the thread itself is the
     * executor of everything server-side, so it must never wait on the
     * round-trip queue for itself.
     */
    @Volatile
    private var serverThread: Thread? = null

    /** Thread-identity check: true on the server's main thread, tick or not. */
    @JvmStatic
    fun isOnServerThread(): Boolean = Thread.currentThread() == serverThread

    @JvmStatic
    fun beginServerLevelTick(level: ServerLevel) {
        if (serverThread == null) {
            serverThread = Thread.currentThread()
        }
        val ticks = (levelTickCounts[level] ?: 0) + 1
        levelTickCounts[level] = ticks
        if (ticks == LEVEL_SETTLE_TICKS && level !in announcedEngagement) {
            announcedEngagement.add(level)
            LOGGER.info("CoroutineMC parallel tick groups engaged for {}", level.dimension())
        }
        currentServerLevel.set(level)
        currentLevelSeed.set(level.seed)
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
     * RandomSource for worker threads (null on the real server thread,
     * client, or outside a grouped tick). The level's own RandomSource is
     * guarded by ThreadingDetector — weather and spawning touch it on the
     * server thread every tick, so any other thread rolling it races the
     * guard and crashes. Workers get a private stream instead: same roll
     * distributions, no shared state.
     *
     * The seed derives from (level seed, phase stamp, group index) — NOT from
     * the thread id — so a given world state and group assignment replays the
     * same random sequence, keeping runs reproducible.
     *
     * The dimension thread also gets a stream: it is NOT the real server
     * thread, so the whole-tick seed set by dispatchLevelTick must serve
     * getRandom for the compute parts of the dimension's level tick.
     */
    @JvmStatic
    fun getWorkerRandom(): RandomSource? {
        if (!isDimensionThread()) {
            if (!inGroupedTick) return null
            if (currentServerLevel.get() != null) return null
        }
        val seed = workerPhaseSeed.get() ?: return null
        var state = workerRandomState.get()
        if (state == null || state.seed != seed) {
            state = WorkerRandomState(seed, RandomSource.create(seed))
            workerRandomState.set(state)
        }
        return state.random
    }

    /**
     * Per-worker phase seed (see [getWorkerRandom]); set by each group
     * coroutine before it starts ticking items, cleared afterwards.
     */
    private val workerPhaseSeed = ThreadLocal<Long?>()

    /**
     * Chunk snapshot lookup for worker threads (null on the server thread,
     * client, or outside a grouped tick). Hits are returned directly instead
     * of hopping a task to the main thread; misses fall through to vanilla.
     */
    @JvmStatic
    fun getWorkerChunk(packed: Long): LevelChunk? {
        if (!inGroupedTick) return null
        if (currentServerLevel.get() != null) return null
        return workerChunks.get()?.get(packed)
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
        // The dimension thread is a second-class thread: inside its level
        // tick it holds currentServerLevel (BeginServerLevelTick published
        // it), but it must STILL take every worker branch in the mutation
        // gates — its writes defer to the real server thread. Only the
        // server thread itself (which has the level published AND is not
        // the dimension thread) counts as the owner.
        (inGroupedTick && currentServerLevel.get() == null) || isDimensionThread()

    /**
     * The REAL owner of world mutations: the thread inside ServerLevel.tick
     * that is not the dimension thread, OR the server thread currently
     * replaying a dimension's round-trip (pumpServerTasks — the replays must
     * run their mutations directly, not defer again). Mixins' mutation gates
     * use this — on it, writes run directly (vanilla path); anywhere else
     * they defer.
     */
    @JvmStatic
    fun isServerTickThread(): Boolean =
        (currentServerLevel.get() != null && !isDimensionThread()) || replayingServerTask.get()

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
        return entityIndexSnapshot.get()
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

    @JvmStatic
    fun setParallelDimensions(value: Boolean) = updateConfig { it.parallelDimensions = value }

    @JvmStatic
    fun setAtomicChunkTick(value: Boolean) = updateConfig { it.atomicChunkTick = value }

    private fun updateConfig(mutate: (CoroutineConfig) -> Unit) {
        mutate(currentConfig)
        try {
            currentConfig.save(configFile)
        } catch (t: Throwable) {
            LOGGER.warn("Failed to save CoroutineMC config to {}: {}", configFile, t.toString())
        }
    }

    /**
     * Chunk sources whose executors the tick barrier pumps. On the real
     * server thread: ALL levels — a parallel dimension's worker getChunk()
     * misses hop to its cache's mainThreadProcessor, and only the server
     * thread (the cache's owner) may run those tasks. On the dimension
     * thread: NONE — the dimension thread must not run any level's executor
     * tasks (ownership); its round-trips are served by the server thread's
     * pumps instead.
     */
    private fun chunkSources(): List<ServerChunkCache> {
        if (isDimensionThread()) {
            return emptyList()
        }
        val level = currentServerLevel.get() ?: return emptyList()
        return level.server.allLevels.map { it.chunkSource }
    }

    // ─── Parallel dimension driver ────────────────────────────────────────
    //
    // Vanilla ticks every loaded level sequentially on the server thread.
    // The MinecraftServerMixin redirects turn that segment into: overworld
    // synchronous on the server thread, every other level as one coroutine
    // on the shared dimension dispatcher, one join before the post-loop
    // segment. All driver state below is mutated ONLY on the server thread
    // between the first dispatch and the join of a server tick, so plain
    // structures suffice.

    /**
     * ONE shared single-thread dispatcher for all parallel dimensions: their
     * level ticks run as coroutines on its dedicated OS thread ("CoroutineMC-
     * Dimensions"). The dimension thread is a SECOND-CLASS server thread —
     * reads direct, writes deferred, chunk-system round-trips (see
     * dispatchLevelTick) — so every ownership invariant (vanilla and C2ME)
     * stays intact while the dimensions' entity phases (the expensive part)
     * run on the full worker pool, overlapping each other and the
     * overworld's synchronous tick on the server thread.
     */
    private val dimensionDispatcher by lazy {
        val executor = Executors.newSingleThreadExecutor { runnable ->
            Thread(runnable, "CoroutineMC-Dimensions").apply { isDaemon = true }
        }
        executor.asCoroutineDispatcher()
    }

    /** First failure of the current tick per level, re-thrown at the join. */
    private val levelTickErrors = HashMap<ServerLevel, Throwable>()

    /** Completion of the current tick's coroutine per level. */
    private val levelTickDone = HashMap<ServerLevel, CompletableDeferred<Unit>>()

    /** Levels dispatched this server tick (cleared at the join). */
    private val dispatchedLevels = ArrayList<ServerLevel>()

    @JvmStatic
    fun getParallelDimensions(): Boolean =
        currentConfig.enabled && currentConfig.asyncEntities &&
            currentConfig.type != CoroutineType.MAIN && currentConfig.parallelDimensions

    /**
     * Redirect target: the overworld ticks synchronously on the server
     * thread (its runGrouped phases publish this thread's context, exactly
     * like the pre-parallel-dimensions world); every other level is launched
     * as one coroutine on the shared dimension dispatcher and the call
     * returns immediately so the loop keeps dispatching. The coroutine
     * replicates vanilla's per-level loop body (profiler push/pop, the
     * "Exception ticking world" crash wrapper) around the real tick, so a
     * failing dimension produces the same crash report it would
     * sequentially, re-thrown at the join.
     *
     * The dimension thread is a SECOND-CLASS server thread: chunk-system
     * work (ServerChunkCache.tick) round-trips to the real server thread
     * (see ServerChunkCacheMixin), world mutations defer to the server
     * thread (see runOnServerThreadAndWait), and reads run directly. That
     * keeps every ownership invariant (vanilla AND C2ME) intact: the server
     * thread remains the single owner of all chunk machinery; the dimension
     * thread only coordinates the level's entity phases (which fan out to
     * the worker pool) and the compute-only parts of the level tick.
     */
    @JvmStatic
    fun dispatchLevelTick(level: ServerLevel, hasTimeLeft: BooleanSupplier) {
        if (!getParallelDimensions() || level.dimension() == Level.OVERWORLD) {
            // Feature off, or the overworld: synchronous, right here.
            tickLevelSequential(level, hasTimeLeft)
            return
        }
        val tickDone = CompletableDeferred<Unit>()
        levelTickDone[level] = tickDone
        levelTickErrors.remove(level)
        dispatchedLevels.add(level)
        CoroutineScope(dimensionDispatcher).launch {
            dimensionThreadLocal.set(true)
            // Whole-tick random stream: the dimension thread is NOT the
            // server thread, so level.getRandom must never hand it the
            // guarded shared RandomSource (weather, spawning…). Seeded from
            // the level seed + the phase stamp: reproducible per tick.
            workerPhaseSeed.set(
                level.seed xor (tickPhaseStamp.incrementAndGet() shl 32)
            )
            // Whole-TICK overlay for the non-phase segments (fluid ticks,
            // block events, weather): their deferred writes must be visible
            // to same-tick reads on this thread, exactly like a phase's
            // overlay serves its workers. Cleared after the drain round-trip
            // below — the dimension's writes replay on the real server
            // thread before the next tick reads the chunks.
            blockOverlay.set(ConcurrentHashMap())
            overlayLevel.set(level)
            try {
                tickLevelSequential(level, hasTimeLeft)
            } catch (t: Throwable) {
                levelTickErrors[level] = t
            } finally {
                // Drain round-trip FIRST — while the dimension flag is STILL
                // SET: runOnServerThreadAndWait routes on isDimensionThread(),
                // and clearing the flag before the drain made the round-trip
                // execute INLINE on this thread — the mutations then hit C2ME's
                // ownership guards directly ("Async entity unload" at world
                // entry). The flag (and the whole-tick overlay below) come
                // down only after the last write has replayed on the real
                // server thread.
                val work = ArrayList<Runnable>()
                while (true) {
                    val w = deferredMainThreadWork.poll() ?: break
                    work.add(w)
                }
                if (work.isNotEmpty()) {
                    // Batch replay: shape cascades fire once, after the whole
                    // batch committed (see runReplayBatch — mid-batch
                    // cascades dismantle multi-block structures like portals).
                    runOnServerThreadAndWait { runReplayBatch(level, work) }
                }
                workerPhaseSeed.set(null)
                dimensionThreadLocal.set(false)
                unregisterOverlay()
                blockOverlay.get()?.clear()
                blockOverlay.set(null)
                overlayLevel.set(null)
                tickDone.complete(Unit)
            }
        }
    }

    /** True while this thread runs a dimension's tick (the shared dimension dispatcher). */
    private val dimensionThreadLocal = ThreadLocal.withInitial { false }

    @JvmStatic
    fun isDimensionThread(): Boolean = dimensionThreadLocal.get()

    /**
     * True on the REAL server thread only (not the dimension thread): the
     * mutation gates in the mixins key off this — the dimension thread
     * defers its world writes exactly like a worker, so they replay on the
     * owning server thread where every ownership guard holds.
     */
    @JvmStatic
    fun isTrueServerThread(): Boolean = currentServerLevel.get() != null && !dimensionThreadLocal.get()

    // ─── Server-thread task queue (dimension round-trips) ──────────────────

    private class ServerTask(val run: Runnable)

    /**
     * Work handed from the dimension thread to the real server thread:
     * chunk-cache ticks and deferred-mutation batches. Pumped by the server
     * thread at its wait points — the overworld's runGrouped barrier and
     * joinLevelTicks — which is what makes the round-trips live (the server
     * thread is never blocked on a dimension; it processes these between
     * its own work).
     */
    private val serverTasks = ConcurrentLinkedQueue<ServerTask>()

    /**
     * Submit [call] for execution on the server thread and block the caller
     * until it returns the result. Serves BOTH non-owner contexts:
     *  - the dimension thread (chunk-system round-trips, replay batches);
     *  - a worker inside an entity phase (portal search/creation — see
     *    PortalForcerMixin). The phase barrier pumps this queue while the
     *    server thread waits for the phase's groups, so a blocked worker's
     *    round-trip is served WITHOUT the phase ever finishing — the worker
     *    is one of the groups the barrier is waiting on, so the deferred
     *    queue (drained only after the join) would deadlock it.
     */
    @JvmStatic
    fun <T> runOnServerThreadAndCall(call: Callable<T>): T {
        // The server thread NEVER waits on this queue: it is the queue's
        // executor. A portal round-trip fired from a post-tick
        // dimension-change path (currentServerLevel already null) used to
        // slip into the wait branch here and wait for itself — the exact
        // self-deadlock this identity gate prevents.
        if (Thread.currentThread() == serverThread) {
            return call.call()
        }
        val future = java.util.concurrent.CompletableFuture<T>()
        serverTasks.add(ServerTask {
            try {
                future.complete(call.call())
            } catch (t: Throwable) {
                future.completeExceptionally(t)
            }
        })
        while (!future.isDone) {
            LockSupport.parkNanos(50_000L)
        }
        return future.join()
    }

    /** @see runOnServerThreadAndCall — Runnable variant. */
    @JvmStatic
    fun runOnServerThreadAndWait(run: Runnable) {
        // Thread-identity passthrough (see runOnServerThreadAndCall): the
        // server thread executes directly — inside a tick, between ticks,
        // anywhere. Only the dimension thread and phase workers round-trip.
        if (Thread.currentThread() == serverThread) {
            run.run()
            return
        }
        runOnServerThreadAndCall {
            run.run()
            null
        }
    }

    /** True while the server thread replays a dimension's round-trip: the
     * mutation gates (LevelMixin, ChunkMapEntityMixin, …) key ownership off
     * isServerTickThread(), which is false between level ticks — without
     * this flag the replays would defer THEMSELVES (the drain loop never
     * terminates) or, pre-fix, execute on the dimension thread tripping
     * C2ME's guards. During replay the server thread IS the acting owner.
     */
    private val replayingServerTask = ThreadLocal.withInitial { false }

    @JvmStatic
    fun isReplayingServerTask(): Boolean = replayingServerTask.get()

    /**
     * Positions whose deferred setBlock arrived with the NEIGHBOR flag,
     * replayed at the END of a drain batch (see runReplayBatch): the batch's
     * LAST write must land before any shape cascade runs, or multi-block
     * structures dismantle themselves mid-replay — a portal's blocks each
     * saw an "incomplete" portal (their neighbours not yet written) and
     * NetherPortalBlock.updateShape turned them to AIR, leaving one lonely
     * portal block where a full gate should stand.
     */
    private val pendingShapeUpdates = ArrayList<BlockPos>()

    /**
     * Runs a batch of deferred work on the server thread with shape cascades
     * (updateNeighbourShapes, driven by Block.UPDATE_NEIGHBORS) SUPPRESSED
     * until the whole batch committed, then fires the cascades once against
     * the final states. Sequential vanilla sees the same picture: every
     * block reads a world where all its batch-mates are already placed.
     *
     * [level] names the world the batch belongs to (the dimension thread
     * knows it; the server thread's own drain re-derives it from its
     * thread-local) — the compensation cascade must target it, wherever the
     * replay actually runs.
     */
    private fun runReplayBatch(level: ServerLevel?, work: List<Runnable>) {
        pendingShapeUpdates.clear()
        replayingServerTask.set(true)
        try {
            for (w in work) {
                try {
                    w.run()
                } catch (t: Throwable) {
                    LOGGER.error("Deferred main-thread work failed (re-thrown as tick exception)", t)
                    drainFailure.compareAndSet(null, t)
                }
            }
            // Batch committed: fire the bit-1 neighbor cascade that the
            // per-write flag-stripping deferred — updateNeighborsAt, the
            // neighborChanged notifications every LiquidBlock listens to
            // for re-evaluation. THIS is the fluid-decay driver: a lava
            // source replaced by cobblestone during the batch notifies the
            // flowing neighbours only here, at batch end, when the whole
            // structure is committed (per-write cascades would dismantle
            // half-written multi-block structures — the portal breakage).
            // The SHAPE cascade is NOT compensated here: vanilla fires it
            // via the recursionDepth path regardless of bit 1, so it already
            // ran at replay time. Also fire the analog-output notification
            // for parity with vanilla's bit-1 block.
            if (pendingShapeUpdates.isNotEmpty()) {
                val target = level ?: currentServerLevel.get()
                if (target != null) {
                    for (pos in pendingShapeUpdates) {
                        val state = target.getBlockState(pos)
                        val block = state.block
                        target.updateNeighborsAt(pos, block)
                        if (state.hasAnalogOutputSignal()) {
                            target.updateNeighbourForOutputSignal(pos, block)
                        }
                    }
                }
                pendingShapeUpdates.clear()
            }
        } finally {
            replayingServerTask.set(false)
        }
    }

    /**
     * Records a replayed write position for the deferred shape cascade (see
     * runReplayBatch); called from LevelMixin when a deferred setBlock's
     * replay runs inside a batch with its neighbor flag stripped.
     */
    @JvmStatic
    fun noteReplayedShapeUpdate(pos: BlockPos) {
        if (replayingServerTask.get()) {
            pendingShapeUpdates.add(pos.immutable())
        }
    }

    /** Server-thread-only: run every queued round-trip (dimension or worker). */
    private fun pumpServerTasks() {
        while (true) {
            val task = serverTasks.poll() ?: break
            replayingServerTask.set(true)
            try {
                task.run.run()
            } catch (t: Throwable) {
                // The submitting side observes the failure through its
                // future (runOnServerThreadAndCall); this catch is for tasks
                // submitted bare.
                LOGGER.error("Server-thread round-trip failed", t)
            } finally {
                replayingServerTask.set(false)
            }
        }
    }

    /** Vanilla's per-level loop body: profiler push, tick, pop, crash wrap. */
    private fun tickLevelSequential(level: ServerLevel, hasTimeLeft: BooleanSupplier) {
        val profiler = Profiler.get()
        profiler.push(level.dimension().identifier()::toString)
        profiler.push("tick")
        try {
            level.tick(hasTimeLeft)
        } catch (t: Throwable) {
            val report = CrashReport.forThrowable(t, "Exception ticking world")
            level.fillReportDetails(report)
            throw ReportedException(report)
        } finally {
            profiler.pop()
            profiler.pop()
        }
    }

    /**
     * Join barrier (redirect anchor: MinecraftServer.tickConnection): waits
     * for every dispatched dimension of this server tick, then clears the
     * per-tick scratch. Exceptions propagate on the server thread AFTER all
     * dimensions finished — the same crash semantics as a sequential
     * tickChildren whose Nth level threw, just with every level's work
     * completed first.
     *
     * While waiting, the server thread PUMPS: the dimensions' chunk-cache
     * round-trips (serverTasks) and every level's executor tasks (worker
     * getChunk() hops) — this is the liveness source that keeps the blocked
     * dimension threads progressing; without it they would wait forever
     * for ownership-bound work only the server thread may run.
     */
    @JvmStatic
    fun joinLevelTicks() {
        if (dispatchedLevels.isEmpty()) {
            return
        }
        val levels = ArrayList(dispatchedLevels)
        dispatchedLevels.clear()
        val levelIterator = levels.iterator()
        var current: ServerLevel? = if (levelIterator.hasNext()) levelIterator.next() else null
        // Wait for every dimension; the server thread is otherwise idle here
        // (its own overworld tick already ran inside the redirected loop).
        while (current != null) {
            val tick = levelTickDone[current]
            while (tick == null || !tick.isCompleted) {
                pumpServerTasks()
                for (source in chunkSources()) {
                    if (source.pendingTasksCount > 0) {
                        source.pollTask()
                    }
                }
                if (tick != null && tick.isCompleted) {
                    break
                }
                LockSupport.parkNanos(50_000L)
            }
            current = if (levelIterator.hasNext()) levelIterator.next() else null
        }
        // Re-throw the first failure on the server thread, after all
        // dimensions settled — sequential crash semantics.
        levels.firstOrNull { levelTickErrors[it] != null }?.let { throw levelTickErrors.getValue(it) }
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

    /** Entity ticks dropped so far by the concurrent-sort-race downgrade. */
    @JvmStatic
    val sortRaceCount: Long
        get() = sortRaces.get()

    private fun handleSortRace() {
        val races = sortRaces.incrementAndGet()
        if (races % 1000L == 1L) {
            LOGGER.warn(
                "Dropped {} entity ticks so far: concurrent position sort race (benign, see isConcurrentSortRace)",
                races
            )
        }
    }

    /** Watchdog budget for one parallel phase before it is treated as hung. */
    private const val PHASE_WATCHDOG_NANOS = 2_500_000_000L

    /**
     * Partitions [items] into cost-balanced coroutine groups and ticks them
     * concurrently, according to [CoroutineConfig.atomicChunkTick]:
     *
     *  - `true` (default): a chunk (the [keyOf] value) is an ATOMIC work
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
        val atomicChunks = currentConfig.atomicChunkTick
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
        workerChunks.set(snapshot)

        // Copy the entity spatial index (ring-filtered, see
        // EntityIndexSnapshot.capture) so worker reads are lock-free. capture
        // never returns null — an empty index is a real (empty) snapshot, so
        // the read mixin never falls back to the non-thread-safe vanilla path
        // mid-phase.
        entityIndexSnapshot.set(
            level?.let {
                val manager = (it as ServerLevelAccessor).entityManager
                EntityIndexSnapshot.capture(
                    (manager as PersistentEntitySectionManagerAccessor).sectionStorage,
                    positions
                )
            }
        )

        val scope = CoroutineScope(SupervisorJob() + dispatcher + CoroutineName("CoroutineMC"))
        val failure = AtomicReference<Throwable?>()
        val done = AtomicInteger(0)
        val total = groups.size
        val sources = chunkSources()
        val stamp = tickPhaseStamp.incrementAndGet()
        // Overlay lifecycle: on the real server thread a phase owns its
        // overlay (created here, cleared at the phase-end drain); on the
        // DIMENSION thread the whole level TICK owns it (created in
        // dispatchLevelTick, spanning the fluid/block-event segments too) —
        // a phase there MUST NOT create its own overlay (it would shadow and
        // then destroy the tick overlay, whose entries then vanish: later
        // segments write into a null overlay and their deferred replays hit
        // "lost write" mismatches). Reuse whatever the tick set up.
        if (!isDimensionThread()) {
            blockOverlay.set(ConcurrentHashMap())
            overlayLevel.set(level)
        }
        val phaseLevelSeed = currentLevelSeed.get()
        val phaseChunks = workerChunks.get()
        val phaseEntityIndex = entityIndexSnapshot.get()
        val phaseOverlay = blockOverlay.get()
        drainFailure.set(null)
        val phaseStartNanos = System.nanoTime()
        val watchDogFired = AtomicBoolean(false)
        // Phase context is THREAD-SCOPED: the level's thread sets its own flag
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
                    // This worker owns its phase context until its coroutine
                    // ends — including after a watchdog timeout, which keeps
                    // late workers on the deferred protocol all by itself.
                    inGroupedTickLocal.set(true)
                    // Dispatchers.Default pools OS threads; a worker may have
                    // been created by an earlier phase (or another dimension's
                    // phase running right now) and carries a STALE inherited
                    // value. Phase state is therefore re-published EXPLICITLY
                    // per phase, not trusted from inheritance: snapshot,
                    // entity index, overlay and seed are captured on the
                    // launching thread and written into THIS worker's locals
                    // before the first item ticks. Cross-dimension reads are
                    // impossible by construction.
                    workerChunks.set(phaseChunks)
                    entityIndexSnapshot.set(phaseEntityIndex)
                    blockOverlay.set(phaseOverlay)
                    overlayLevel.set(level)
                    currentLevelSeed.set(phaseLevelSeed)
                    // Deterministic per-(phase, group) random seed (see
                    // getWorkerRandom): same world state replays the same
                    // rolls regardless of which OS thread runs the group.
                    workerPhaseSeed.set(
                        phaseLevelSeed xor (stamp shl 32) xor (groupIndex.toLong() * -0x61C8864680B583EBL)
                    )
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
                        workerPhaseSeed.set(null)
                        inGroupedTickLocal.set(false)
                        // Clear this worker's phase state: pooled threads are
                        // reused across phases and dimensions — leaving the
                        // values set would serve the NEXT phase a stale view
                        // until it re-publishes.
                        workerChunks.set(null)
                        entityIndexSnapshot.set(null)
                        blockOverlay.set(null)
                        overlayLevel.set(null)
                        done.incrementAndGet()
                    }
                }
            }
            // Vanilla's own recipe for blocking the main thread mid-tick (see
            // ServerChunkCache.getChunk): keep polling the per-level chunk
            // executors until all tick groups have finished, so the getChunk()
            // hops from the worker threads keep getting served. Parking for
            // 50us between rounds keeps the barrier responsive without
            // burning a core; the watchdog below turns a phase that can never
            // complete into a stack dump + tick failure instead of a silent
            // infinite spin.
            if (sources.isEmpty()) {
                // No pumpable context — the dimension thread's barrier (it
                // must not run any executor's tasks) and the defensive
                // no-level case: plain wait. The loop MUST also stop on the
                // watchdog — a fired watchdog that only logs leaves the
                // server spinning forever with a stack dump nobody acts on;
                // breaking the loop turns the timeout into a real tick
                // failure.
                while (done.get() < total && !watchDogFired.get()) {
                    checkWatchdog(watchDogFired, phaseStartNanos, done, total, sources, failure)
                    LockSupport.parkNanos(50_000L)
                }
            } else {
                var idleRounds = 0
                while (done.get() < total && !watchDogFired.get()) {
                    checkWatchdog(watchDogFired, phaseStartNanos, done, total, sources, failure)
                    var progressed = false
                    // Server thread only: also serve the dimension threads'
                    // round-trips while waiting — their chunk-system ticks and
                    // deferred batches progress HERE, in parallel with this
                    // phase's own groups.
                    if (!isDimensionThread()) {
                        pumpServerTasks()
                    }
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
            workerChunks.set(null)
            entityIndexSnapshot.set(null)
            if (!isDimensionThread()) {
                overlayLevel.set(null)
            }
            scope.cancel()
            // Restore the level thread's own phase context in BOTH paths:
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
                unregisterOverlay()
                blockOverlay.get()?.clear()
                blockOverlay.set(null)
                deferredMainThreadWork.clear()
            } else if (isDimensionThread()) {
                // Dimension thread, phase scope: do NOT clear the overlay —
                // it belongs to the WHOLE level tick (created in
                // dispatchLevelTick; the fluid/block-event segments after
                // this phase still write to and read from it), and the
                // tick-level drain in dispatchLevelTick's finally owns its
                // teardown. Only the deferred queue is forwarded here: the
                // mutations are ownership-bound (chunk writes, ChunkMap
                // entity tracking) and replaying them on the dimension
                // thread trips the same guards the round-trip exists to
                // avoid. The server thread pumps this queue during its own
                // barrier wait and the dimension join; drain FAILURE
                // semantics degrade to "one tick of late writes" instead of
                // a re-thrown crash, which the next tick's drain heals.
                val work = ArrayList<Runnable>()
                while (true) {
                    val w = deferredMainThreadWork.poll() ?: break
                    work.add(w)
                }
                // Batch replay (see runReplayBatch): the dimension's whole
                // phase commits before any shape cascade runs.
                runOnServerThreadAndWait { runReplayBatch(level, work) }
            } else {
                // Overlay lifecycle = one phase. Clear it before the drain
                // so the drain's chunk writes are the single source of truth
                // again for subsequent phases' reads.
                unregisterOverlay()
                blockOverlay.get()?.clear()
                blockOverlay.set(null)
                drainDeferredMainThreadWork()
            }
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
