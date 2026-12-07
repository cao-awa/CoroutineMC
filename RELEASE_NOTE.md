# CoroutineMC 1.0.0-rc3

## Changes

- **Worker block-entity reads fixed (the TNT-machine root cause)**: lithium's
  block-entity retrieval hard-returns null for any non-main-thread caller on
  the server — its single-thread assumption. With entity groups on workers
  that silently nulled every BE-dependent read: moving-piston collision
  shapes are computed from the piston BlockEntity's progress, so piston heads
  became phantoms on workers, precision-timed TNT machines lost ~8 ticks of
  channel drift per piston cycle and detonated inside the lava instead of at
  the cobble. Worker `getBlockEntity` now reads the chunk's own BE map
  directly (CHECK variant — a worker never creates a block entity); the
  phase launch provides the happens-before edge for all main-thread BE-map
  writes. This repairs hopper/chest/block-effect reads on workers too.
- **Phase context is thread-scoped, never global**: on an integrated server
  the client render thread shares the JVM, and a wall-clock-true global
  "in grouped tick" flag made every worker branch in our mixins match on the
  render thread — its ClientLevel.setBlock was deferred into the server's
  drain queue and replayed on the server thread, corrupting client chunk maps
  under the renderer ("null key in entry: null=null" from SectionCopy). The
  flag is now a ThreadLocal held by the server thread and each group's worker
  for the coroutine's lifetime; the render thread always takes every mixin's
  vanilla path. This also cured latent client-side leaks: overlay reads,
  snapshot-served client entity queries, EntityTickList locking and
  blockEntityChanged deferral from the render thread.
- **TNT explosions on workers**: ServerExplosion reads the level's
  RandomSource through the raw field (`this.level.random`, three sites),
  bypassing the worker-random inject and tripping C2ME's owner check
  ("ThreadLocalRandom accessed from a different thread"). The reads are
  redirected through `getRandom()` — the one accessor this mod controls —
  so worker explosions roll their own per-(phase, group) stream; vanilla
  distributions are unchanged.
- **Fluid view honors the block overlay**: worker `getFluidState` now follows
  the same phase-local overlay as `getBlockState`. Before, an earlier
  same-phase blast answered block queries as AIR (overlay) while the fluid
  view still reported the real-chunk water — the explosion ray walk
  attenuates by max(block, fluid) resistance, so "pending air" acted as a
  100-resistance wall and later blasts in the same phase broke nothing.
- **Neighbor-update queue serialized across the drain window**: the
  CollectingNeighborUpdater's ArrayDeque protocol is airtight single-threaded
  but has no tolerance for a second thread interleaving between its peek
  and pop (NoSuchElementException at pop — the piston-machine crash at
  startup). Every entry point is now serialized on the updater itself during
  both windows where our infrastructure is active (the grouped tick and the
  deferred drain); a non-server thread entering during the drain is reported
  once per window.
- **Block overlay is concurrency-safe**: worker writes and reads raced on a
  fastutil open-addressing map whose rehash can silently drop entries —
  replaced with a ConcurrentHashMap; the overlay's lifecycle is exactly one
  phase, cleared before the drain replays.
- **Watchdog actually ends the wait**: the barrier's wait loop now stops when
  the watchdog fires (previously it only logged, leaving a hung server
  spinning forever with a stack dump nobody acted on), and the timeout path
  skips the drain — workers cannot be cancelled (no suspension points in
  tick bodies) and draining would race them on the same world structures.
  Wait is `parkNanos(50µs)` bursts.
- **setBlock return values are honest**: worker-side setBlock answers false
  when the new state equals the current overlay/snapshot state (vanilla
  semantics), and a replay that vanilla drops at drain time is logged with
  position and both states instead of vanishing silently.
- **Ring boundary**: entity-index box queries whose AABB pokes out of the
  capture ring fall back to the vanilla path — the ring only copied sections
  inside it, so serving such a box from the snapshot silently dropped
  entities (structure checks got incomplete answers with no error).
- **Type-bucket warm-up lifecycle**: the warmed-class set is cleared at the
  start of every capture — a class surviving from an earlier phase would
  send worker `find()` down the lock-free path with no warmed bucket, into
  vanilla's lazy map put (the exact unguarded write the warm-up exists to
  prevent).
- **`/coroutinemc` status tells the truth**: the previous "effective async
  flags" read a mid-tick gate whose settle-window ThreadLocal is only
  published inside ServerLevel.tick — a command executes outside that window
  and always read false, misreporting a working scheduler as disabled. The
  status now shows the configured flags plus the settle-window note.
- **Entity index snapshot never null mid-phase** (an empty index is a real
  empty snapshot), `forEachAccessibleNonEmptySection` honours
  `Continuation.ABORT`, typed queries check the AABB before the cast, and
  `isPushable` memoization packs stamp and value into one volatile long.
- Docs/comments aligned with reality ("captured once per phase", grouping
  text follows the `atomic_chunk_tick` config); LICENSE packaging fixed.

## New

- **`atomic_chunk_tick` config (default `true`)**: chunk-atomic grouping —
  every entity of one chunk ticks in one group in vanilla order; a dense
  chunk becomes one oversized group, serialized like vanilla. `false`
  restores the splittable deal (chunks over one group's share are split
  round-robin) for maximum worker utilization at the cost of intra-chunk
  ordering.
- `/coroutinemc status` reports the concurrent-sort-race dropped-tick count
  (the mod's only silent behavior change).

## Known limitations

- Chunk random ticks are not parallelized (vanilla guards the shared level
  RNG with ThreadingDetector).
- Uniform heavy loads benefit most; spiky loads are bounded by the slowest
  group.
- Tick order differs from vanilla at group boundaries; with
  `atomic_chunk_tick: false` it also differs within a chunk. Replays and
  tick-by-tick recordings cannot be identical to vanilla in either mode.
- Block entity ticking defaults to off — cross-chunk shared state
  (Create/Mekanism/AE2 networks, hopper chains) is not protected.
