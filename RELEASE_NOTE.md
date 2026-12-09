# CoroutineMC 1.0.0-rc4

## New

- **Parallel dimensions (`parallel_dimensions`, default ON)**: the overworld
  keeps ticking on the server thread; every other level ticks as one
  coroutine on a dedicated "CoroutineMC-Dimensions" thread, its entity
  phases fanning out to the full worker pool — dimensions overlap the
  overworld's tick and each other. The dimension thread is a SECOND-CLASS
  server thread: reads go direct, world mutations defer to the real server
  thread, and the chunk-system tick (ticket purges, distance-manager
  updates) round-trips to it — so every ownership invariant (vanilla AND
  C2ME) stays intact while the expensive entity phases parallelize. Toggle
  at runtime with `/coroutinemc dimensions <true|false>`.
- `/coroutinemc atomic_chunk_tick <true|false>`: runtime toggle for the
  chunk-atomic grouping mode (replies spell out the trade-off; effective
  from each level's next tick).

## Changes

- **Coroutines everywhere**: the dimension driver, per-level dispatch and
  all round-trips run as coroutines on dedicated dispatchers; phase state
  (chunk snapshot, entity index, overlay, random seed) is thread-scoped and
  explicitly re-published per phase — pooled worker threads can never serve
  one dimension's phase another dimension's view.
- **Direct-write vs deferred-write arbitration**: a direct server-thread
  write (e.g. a portal built by the server thread mid-dimension-tick) is the
  newest truth — it invalidates that position in the destination dimension's
  active overlay and marks it, so the dimension's still-queued deferred
  replay for the same position is recognized as stale and skipped instead of
  clobbering the newer write. Marks only exist while an overlay is active
  (nothing to supersede otherwise), so cross-tick staleness cannot leak.
- **Batch replay with deferred neighbor cascades**: deferred setBlocks now
  replay as ONE batch — the per-write UPDATE_NEIGHBORS flag is stripped,
  positions recorded, and after the whole batch commits, each position gets
  its `updateNeighborsAt` (neighborChanged) and analog-output notifications
  fired once. This preserves multi-block structures (a portal's blocks no
  longer dismantle themselves when their batch-mates are not yet written —
  the one-lonely-portal-block breakage) AND restores fluid decay: a replaced
  lava source's flowing neighbours now receive their re-evaluation notice.
  The shape cascade is NOT compensated — vanilla runs it via the recursion
  depth path regardless of the flag.
- **Portal search/creation is server-thread-owned** (`PortalForcerMixin`):
  `createPortal`/`findClosestPortalPosition` round-trip to the real server
  thread whenever called off it — they need the complete world view, the
  live POI index and un-deferred writes at once; a worker seeing a half-
  replayed gate would build a second one on top of the first.
- **Round-trip routing by thread identity** (not tick context): the server
  thread always executes directly, inside or outside a level tick. The
  tick-context gate had it wait on a queue only it could serve (a post-tick
  dimension change deadlocked the server against itself); the phase barrier
  now also serves worker round-trips (portal creation from a player tick),
  which the phase-end drain could never reach — the worker IS one of the
  groups the barrier waits on.
- **Mutation gates re-anchored to the true owner**: LevelMixin/
  ChunkMapEntityMixin write paths defer for EVERY non-owner context (workers,
  the dimension thread anywhere — its fluid ticks run outside grouped
  phases — and anything off-thread), and the whole-tick overlay spans the
  dimension thread's non-phase segments (fluid ticks, block events) so
  deferred writes stay visible to same-tick reads. All five Level-level
  gates gained a client passthrough — the render thread's packet-driven
  writes must never defer (base-class mixin applies to ClientLevel too).
- **Overlay diagnostics tell the truth**: replay warnings compare the FINAL
  chunk state (benign same-state re-writes stay silent — vanilla's own
  sequential fluid flow behaves the same) and read it through the level
  captured at defer time, not a thread-local the replaying thread never had.

## Known limitations

- Chunk random ticks are not parallelized (vanilla guards the shared level
  RNG with ThreadingDetector).
- Parallel dimensions serialize each level's chunk-system work back onto
  the server thread (ownership); the parallel win lives in the entity
  phases. Cross-level interactions that assume sequential level ticks
  (portal transfers are server-thread-owned now; other mod machinery may
  not be) can be disabled via `parallel_dimensions: false`.
- Tick order differs from vanilla at group boundaries; with
  `atomic_chunk_tick: false` also within a chunk. Replays and tick-by-tick
  recordings cannot be identical to vanilla in either mode.
- Block entity ticking defaults to off — cross-chunk shared state
  (Create/Mekanism/AE2 networks, hopper chains) is not protected.
