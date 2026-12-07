# CoroutineMC 1.0.0-rc2

CoroutineMC: a Fabric (Kotlin) optimization mod that ticks server-side entities and block
entities in coroutine groups, preserving vanilla mechanics while using every CPU core.

## Changes

- **Chunk-atomic grouping is now configurable (`atomic_chunk_tick`, default `true`)**:
  entities of one chunk tick in one group, in vanilla order — same-chunk interactions
  (pushes, breeding, same-tile inventories) stay sequential. A dense chunk simply forms an
  oversized group, serialized like vanilla. Setting it to `false` splits dense chunks
  across groups (count-balanced) so every worker stays busy — at the cost of intra-chunk
  ordering: entities in the same chunk tick concurrently, and a worker can observe a
  neighbour's half-updated state mid-tick. Choose `false` only for farms where throughput
  matters more than ordering.
- **Column-indexed entity index snapshot**: box queries visit only the chunk columns
  overlapped by the AABB (the same organization vanilla uses) instead of scanning every
  loaded section. Typed queries check the AABB before the type cast.
- **Tick barrier watchdog**: a parallel phase that fails to complete within 2.5 s dumps
  every worker thread's stack, the phase's done/total and each level's pending chunk
  tasks, then fails the tick — no more silent infinite spins. Barrier wait is
  `parkNanos(50µs)`.
- **Phase-local block overlay**: worker-side `setBlock`/`removeBlock` writes land in a
  phase-local overlay first (same-phase `getBlockState` readers see them), and are replayed
  onto the real chunks on the server thread in call order at phase end. Replay failures
  are re-thrown as tick exceptions.
- **`io` and `unconfined` dispatchers removed**: `unconfined` silently degraded to
  serial execution (group bodies have no suspension points), `io` oversubscribed the
  CPU pool. Existing configs fail with an explanatory error at load.
- **`async_block_entities` now defaults to `false`**: grouping is per chunk, but block
  entities routinely share mutable state across chunks (Create / Mekanism / AE2 networks,
  hopper chains) which this mod does not protect. Vanilla-only servers may opt in.
- **Reproducible worker random streams**: seeds derive from
  (level seed, phase stamp, group index) instead of OS thread identity.
- **Lock-free `ClassInstanceMultiMap.find`**: all type buckets present at snapshot
  capture (concrete entity classes + superclass chain) are pre-warmed on the server
  thread; warmed classes read without any lock. Lithium's entity-class-group buckets are
  pre-warmed the same way, via `MethodHandle`.
- **`isPushable` memoization packed into a single `volatile long`** (stamp << 1 | value):
  no stamp/value tearing.
- **`forEachAccessibleNonEmptySection` honours `Continuation.ABORT`** (previously always
  returned CONTINUE).
- **Out-of-snapshot chunk lookups fall back to the vanilla hop path**: structural checks
  and cross-chunk logic see real values, never a silent "not loaded".
- **Deferred work queue renamed to `deferMainThreadWork`** (formerly
  `deferEntityIndexMutation`) to reflect that it carries block writes, entity index
  updates, chunk status changes and ChunkMap entity tracking.
- `/coroutinemc status` now reports the **concurrent-sort-race dropped-tick count** —
  the only silent behavior change this mod makes.
- `inGroupedTickFlag` is now saved/restored instead of cleared.
- Fix: an empty entity index now produces a real empty snapshot object — grouped reads
  never fall back to the non-thread-safe vanilla path (pure block-entity farms).

## New

- `/coroutinemc` runtime command (admin permission): `enabled`, `entities`,
  `block_entities` subcommands plus a status view. Every change takes effect immediately
  and is written back to `config/coroutinemc.json`.
- Phase-level tick failure handling: worker exceptions, watchdog timeouts and drain
  failures are all re-thrown after the barrier, matching vanilla crash semantics.
- Compatibility validated with lithium, C2ME, carpet and litematica.

## Known limitations

- Chunk random ticks (`tickChunk`) are not parallelized: vanilla 26.3 guards the shared
  level RNG with `ThreadingDetector`; concurrent access throws.
- Uniform heavy loads (mob farms, entity piles) benefit the most. Spiky loads (the
  occasional expensive pathfind) see smaller gains — the phase wall is set by the slowest
  group.
- Tick order differs from vanilla at group boundaries; with `atomic_chunk_tick: false`
  it also differs *within* a chunk. Replays and tick-by-tick recordings cannot be
  identical to vanilla in either mode.
- Block entity ticking defaults to off — see `async_block_entities` above.
