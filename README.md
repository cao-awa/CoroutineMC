# CoroutineMC

[English](README.md) | [中文](README_zh.md)

CoroutineMC (CMC) is a Minecraft optimization mod. It schedules tickable work onto platform threads through Kotlin coroutines (`Dispatchers.Default`) to parallelize it, and bundles assorted detail optimizations on top — the "coroutine" in the name is history, not a scope statement.

The core mechanism: CMC collects the world's entities and block entities, distributes them evenly across its groups (count-balanced, the default), and ticks the groups concurrently, with the same strategy applied per dimension. Grouping by chunk (`atomic_chunk_tick`) and merging border-intersecting chunks (`neighbor_entity_tick`) are optional ordering modes — see the config section. Workers read the world through per-phase snapshots (chunks, the entity spatial index) and a phase-local block overlay; work that must stay on the server thread (entity tracker updates, chunk status changes) is queued and replayed at the phase barrier. Ideas are drawn from Folia and Leaves.

CMC also builds caches and other detail optimizations.

## Compatibility

CMC is compatible with [Lithium](https://github.com/caffeinemc/lithium-fabric) and [C2ME](https://github.com/RelativityMC/C2ME-fabric); use the newest versions of CMC and the other mods.

CMC also has an optional [Carpet Mod](https://github.com/gnembon/fabric-carpet) integration: when Carpet is installed, the HUD logger `cmcInfo` is registered (subscribe with `/log cmcInfo`; without Carpet the integration is simply not loaded):

```
CMC L: 10.0ms / W: 18 / G: 18
1.0 / 2.0 / 3.0 / 4.0 / 5.0 / 6.0 / 7.0 / 8.0 / 9.0 / 10.0
11.0 / 12.0 / 13.0 / 14.0 / 15.0 / 16.0 / 17.0 / 18.0
```

`L` is CMC's total grouped-tick load time for the last tick, `W` the number of worker threads that ran tick work, and `G` the largest number of non-empty groups among the tick's phases. The following lines list each worker's load time in milliseconds (one decimal, ten values per line). `L` turns yellow above 25ms, red above 35ms and purple above 50ms; a worker value turns yellow above 10ms, red above 20ms and purple above 25ms.

## Performance

### Entity ticking

Entities crammed into a 3x3 space, on an Intel Ultra 5 125H; entity-tick time only (not total server time).

| Type / Count | 450 | 780 |
|--------------|-----|-----|
| Villagers | Vanilla 9.2ms / CMC 7ms | Vanilla 42.1ms / CMC 8.4ms* |
| Pigs | N/A | Vanilla 23.5ms / CMC 7.6ms |

\* measured with `atomic_chunk_tick: false` (the default; dense chunks split across groups — see the config section). With `true` a dense pile serializes per chunk, closer to 22.4ms, in exchange for vanilla-exact intra-chunk ordering.

## Commands

`/coroutinemc enabled <boolean>` toggles the mod; `false` disables every async feature and uses the vanilla tick.

`/coroutinemc entities <boolean>` toggles async entity ticking; the vanilla tick is used when `false`.

`/coroutinemc block_entities <boolean>` toggles async block entity ticking; the vanilla tick is used when `false`.

`/coroutinemc neighbor_entity_tick <boolean>` toggles border-entity group merging (requires `atomic_chunk_tick`, see the config section).

`/coroutinemc race_entity_retry <boolean>` toggles re-ticking entities whose tick was aborted by a concurrent sort race (see the config section).

Bare `/coroutinemc` shows the current status, including the number of entity ticks dropped to concurrent sort races — while `race_entity_retry` is on (its default) a raced tick is retried first and a recovered retry is not counted; only a retry that races again (or retry disabled) is a drop.

## Config

`enabled` toggles the mod on/off.

`coroutine_type` selects the coroutine type, default `default`; options: `default` and `main`. If you don't know what you're doing, don't change it.

`group_count` sets the number of parallel groups, usually `0`, meaning automatic (2x CPU cores).

`async_entities` toggles async entity ticking; default on.

`async_block_entities` toggles async block entity ticking; default off: block entities routinely share mutable state across chunks (Create / Mekanism / AE2 networks, hopper chains) which CMC does not protect.

`atomic_chunk_tick` controls whether one chunk's entities always tick in one group. Default `false`: dense chunks are split across groups (count-balanced) so every worker stays busy, at the cost of intra-chunk ordering — entities in the same chunk tick concurrently, their interaction order is no longer vanilla, and a worker can observe a neighbour's half-updated state mid-tick; prefer this for farms where throughput matters more than ordering. `true` (recommended for correctness): same-chunk interactions (pushes, breeding, same-tile inventories) keep vanilla order, and a dense chunk (mob farm, item pile) becomes one oversized group — serialized like vanilla, less parallel. `neighbor_entity_tick` also requires this option.

`neighbor_entity_tick` (requires `atomic_chunk_tick`) merges chunks whose border entities' AABBs intersect into ONE tick group. Every pair of adjacent chunks sharing an intersecting entity pair is unioned — transitively, via connected components — and each resulting component ticks as a single unit, in vanilla order, so a worker never mutates a border neighbour while another worker is ticking it. Default `false`: dense border areas serialize into one group, slightly reducing parallelism.

`race_entity_retry` re-ticks an entity whose tick was aborted by a concurrent position sort race (TimSort's "Comparison method violates its general contract!" — another worker moved an entity while vanilla sorted live positions). Default ON: the aborted tick is retried once on the same worker, which usually settles the sort and completes the tick instead of silently dropping it; a retry that races again is dropped and counted in the bare `/coroutinemc` status. `false` restores the old drop-on-race behaviour.

## Notes

- Tick order differs from vanilla at group boundaries: cross-chunk interactions resolve in a different order, so replays and tick-by-tick recordings cannot be identical to vanilla. With `atomic_chunk_tick: false` order also differs *within* a chunk. Use `/coroutinemc enabled false` when you need exact vanilla behavior.
- Cross-chunk border interactions are safe even without `neighbor_entity_tick`: every shared structure they touch (potion effects, combat tracking, game-event listener registries) is individually locked; the flag removes the concurrency instead of tolerating it.
- The first 200 ticks after a level starts ticking run vanilla-serial (settle window) so login chunk streaming never races worker snapshot reads.
- Chunk random ticks are not parallelized: vanilla 26.3 guards the shared level RNG with ThreadingDetector.

# Loli count

![](https://count.getloli.com/@@cao-awa.coroutinemc?name=%40cao-awa.coroutinemc&padding=7&offset=0&align=top&scale=1&pixelized=1&darkmode=auto)
