# CoroutineMC 1.0.0-rc5

## Fixed

- **World entry freeze** (vanilla bug, Paper-style patch): vanilla 26.3's
  `DistanceManager.removePlayer` dereferences the per-chunk player set
  unconditionally, but nothing registers a joining player's section before
  their first cross-chunk move — the join teleport's position confirmation
  NPEs ("chunkPlayers is null"), killing the REST of `ChunkMap.move` (the
  new-section registration and tracking-view update). The client's chunk
  pipeline died half-initialized: stuck loading screens, only the spawn
  chunk rendering, block breaks bouncing back as ghosts. The fix treats an
  unregistered section as already-removed and lets `move` finish; Paper
  servers have shipped the identical patch for years.
- **Villager POI retry crash** (cross-thread random capture): a villager's
  `AcquirePoi$JitteredLinearRetry` captures the level random ONCE (first
  brain run — on the server thread during the settle window) and rolls it
  on every later retry — which, once entity phases parallelize, happens on
  a tick worker. C2ME's guard rejects the cross-thread roll ("Ticking
  entity … ThreadLocalRandom accessed from a different thread"). The retry
  attempt now rolls the phase's per-worker stream instead when running on
  a worker (same distribution); the captured field stays vanilla on the
  server thread.
- **Shared randoms behind the level**: every direct read of the
  `Level.random`/`ServerLevel.random` FIELD now routes through
  `Level.getRandom()` — which hands workers their private per-phase stream
  and stays vanilla on the owning thread. The full field-read census over
  the vanilla jar (7762 classes, constant-pool scan) found exactly three
  such readers: `NaturalSpawner` (spawn rolls, spawn position, spawn
  validation), `BaseSpawner` (spawner delay reroll), and `ServerExplosion`
  (already handled). An additional guard-free source is served during the
  drain window, where code running outside any level tick (deferred-work
  replay) captures a random into long-lived structures that a worker later
  rolls.

## New

- `/coroutinemc dimensions <true|false>` and the `parallel_dimensions`
  config (default true in the shipped default_config.json).

## Known limitations

- Chunk random ticks are not parallelized (vanilla guards the shared level
  RNG with ThreadingDetector).
- Tick order differs from vanilla at group boundaries; with
  `atomic_chunk_tick: false` also within a chunk. Replays and tick-by-tick
  recordings cannot be identical to vanilla in either mode.
- Block entity ticking defaults to off — cross-chunk shared state
  (Create/Mekanism/AE2 networks, hopper chains) is not protected.
