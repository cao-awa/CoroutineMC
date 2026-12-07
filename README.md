# CoroutineMC

CoroutineMC (CMC) primary is a Minecraft optimization mod, using Kotlin coroutine to paralleling tick the tickable, but
misc optimizations for details, the 'coroutine' naming not means only coroutine.

Primarily, CMC collect and grouped entities and block entities, then tick it by scheduler using Kotlin
coroutine, make ticks parallel. some ideas are drawn from Folia and Leave.

CMC also make caches and others.

## Compatible

CMC is compatible to [Lithium](https://github.com/caffeinemc/lithium-fabric)
and [C2ME](https://github.com/RelativityMC/C2ME-fabric), recommend use the newest version for CMC and other mods.

## Performance

### Entities tick

Entities cramming in a 3x3 space, running on Intel Ultra 5 125H CPU.

| Type/Count | 450                         | 780                            |
|------------|-----------------------------|--------------------------------|
| Villagers  | Vanilla 9.2ms <br/> CMC 7ms | Vanilla 42.1ms <br/> CMC 8.4ms |
| Pig        | N/A                         | Vanilla 23.5ms <br/> CMC 7.6ms |

## Command

`/coroutinemc enabled <boolean>` used to toggle the mod enable status, false will auto disable all async feature, using
vanilla tick.

`/coroutinemc entities <boolean>` used to toggle the mod enable entities async ticking, vanilla tick will be used when
false.

`/coroutinemc block_entities <boolean>` used to toggle the mod enable block entities async ticking, vanilla tick will be
used when false.

## Config

`enabled` used to toggle mod enable status.

`coroutine_type` used to set which type coroutine will be used, default `default`, options: `default`, `unconfined`,
`io`, when typed `main`, actually is `default`. if you don't know what you're doing, then don't change it.

`group_count` used to set workers count, usually is `0` mean automatically set.

`async_entities` used to toggle the mod enable entities async ticking, vanilla tick will be used when false.

`async_block_entities` used to toggle the mod enable block entities async ticking, vanilla tick will be used when false.

# Loli count

![](https://count.getloli.com/@@cao-awa.coroutinemc?name=%40cao-awa.coroutinemc&padding=7&offset=0&align=top&scale=1&pixelated=1&darkmode=auto)
