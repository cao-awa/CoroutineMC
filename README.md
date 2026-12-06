# CoroutineMC

CoroutineMC (CMC) is a Minecraft optimization mod, using Kotlin coroutine to paralleling tick the tickable.

CMC collect and grouped chunks, entities and block entities, then tick it by scheduler using Kotlin coroutine, make ticks parallel. Some ideas are drawn from Folia and Leave.

## Compatible

## Command

`/coroutinemc enabled <boolean>` used to toggle the mod enable status, false will auto disable all async feature, using vanilla tick.

`/coroutinemc entities <boolean>` used to toggle the mod enable entities async ticking, vanilla tick will be used when false.

`/coroutinemc block_entities <boolean>` used to toggle the mod enable block entities async ticking, vanilla tick will be used when false.

`/coroutinemc chunks <boolean>` used to toggle the mod enable chunks async ticking, vanilla tick will be used when false.
