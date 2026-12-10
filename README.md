# CoroutineMC

[English](README.md) | [中文](README_zh.md)

CoroutineMC (CMC) is a Minecraft optimization mod, using Kotlin coroutine (Dispatchers.Default) to schedule some tickable to platform threads to achieve parallelization, but
misc optimizations for details, the 'coroutine' naming not means only coroutine.

Primarily, CMC collect and grouped entities and block entities, then tick it by scheduler using Kotlin
coroutine, make ticks parallel, a parallel strategy is also applied across multiple dimensions. some ideas are drawn from Folia and Leaves.

CMC also make caches and others.

## Compatible

CMC is compatible to [Lithium](https://github.com/caffeinemc/lithium-fabric)
and [C2ME](https://github.com/RelativityMC/C2ME-fabric), recommend use the newest version for CMC and other mods.

## Performance

### Entities tick

Entities cramming in a 3x3 space, running on Intel Ultra 5 125H CPU, only entities tick time (not server total time).

| Type/Count | 450                         | 780                             |
|------------|-----------------------------|---------------------------------|
| Villagers  | Vanilla 9.2ms <br/> CMC 7ms | Vanilla 42.1ms <br/> CMC 8.4ms* |
| Pig        | N/A                         | Vanilla 23.5ms <br/> CMC 7.6ms  |

\* measured with `atomic_chunk_tick: false` (dense chunks split across groups — see the
config section). In the default `true` mode dense piles serialize per chunk, closer to
22.4ms, in exchange for vanilla-exact intra-chunk ordering.

## Command

`/coroutinemc enabled <boolean>` used to toggle the mod enable status, false will auto disable all async feature, using
vanilla tick.

`/coroutinemc entities <boolean>` used to toggle the mod enable entities async ticking, vanilla tick will be used when
false.

`/coroutinemc block_entities <boolean>` used to toggle the mod enable block entities async ticking, vanilla tick will be
used when false.

Bare `/coroutinemc` shows the current status, including the number of entity ticks dropped by
concurrent-sort-race downgrades (the only silent behavior change this mod makes).

## Config

`enabled` used to toggle mod enable status.

`coroutine_type` used to set which type coroutine will be used, default `default`, options: `default` and
`main`, if you don't know what you're doing, then don't change it.

`group_count` used to set group count, usually is `0` mean automatically set (2x CPU cores).

`async_entities` used to toggle the mod enable entities async ticking, vanilla tick will be used when false. default on.

`async_block_entities` used to toggle the mod enable block entities async ticking, vanilla tick will be used when false.
default off: block entities routinely share mutable state across chunks (Create / Mekanism / AE2 networks, hopper
chains) which CMC does not protect.

`parallel_dimensions` used to toggle the mod enable dimensions async ticking, vanilla tick will be use when false. default on.

`atomic_chunk_tick` controls whether one chunk's entities always tick in one group. default `true` (recommended):
same-chunk interactions (pushes, breeding, same-tile inventories) keep vanilla order, and a dense chunk (mob farm,
item pile) becomes one oversized group — serialized like vanilla, less parallel. `false` splits dense chunks across
groups (count-balanced) so every worker stays busy, at the cost of intra-chunk ordering: entities in the same chunk
tick concurrently, their interaction order is no longer vanilla, and a worker can observe a neighbour's half-updated
state mid-tick. Choose `false` only for farms where throughput matters more than ordering.

## Notes

- Tick order differs from vanilla at group boundaries: cross-chunk interactions resolve in a different order, so
  replays and tick-by-tick recordings cannot be identical to vanilla. With `atomic_chunk_tick: false` order also
  differs *within* a chunk. Use `/coroutinemc enabled false` when you need exact vanilla behavior.
- The first 200 ticks after a level starts ticking run vanilla-serial (settle window) so login chunk streaming never
  races worker snapshot reads.
- Chunk random ticks are not parallelized: vanilla 26.3 guards the shared level RNG with ThreadingDetector.

# Loli count

![](https://count.getloli.com/@@cao-awa.coroutinemc?name=%40cao-awa.coroutinemc&padding=7&offset=0&align=top&scale=1&pixelated=1&darkmode=auto)
