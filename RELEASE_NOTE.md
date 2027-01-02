# CoroutineMC 1.0.0-rc16

## Bug Fixes

- Fixed a `NullPointerException` crash in `LivingEntity.tickEffects` when a totem of undying or concurrent effect removal cleared `activeEffects` during snapshot iteration (triggered even with `enabled=false`). `EffectKeySnapshot` and `coroutinemc$tickEffectsGet` now throw `ConcurrentModificationException` when a key is no longer present, matching vanilla's handling.
- Fixed server crashes (`NoSuchElementException` in `LoadingChunkTracker`/`SimulationChunkTracker` and `NullPointerException` in `TicketStorage.canTicketExpire`) caused by worker-thread portal ticket mutations racing with the server thread. `ServerChunkCache` ticket operations (`addTicket`, `addTicketWithRadius`, `removeTicketWithRadius`, `addTicketAndLoadWithRadius`) are now routed through the server thread during grouped ticks.
- Fixed duplicate destination Nether portals on first concurrent entity transit by making `NetherPortalBlock.getPortalDestination` a single atomic server-thread round-trip (`NetherPortalBlockMixin`).
- Fixed cross-dimension `blockOverlay` leakage that caused `IllegalArgumentException` in `NetherPortalBlock.getExitPortal` on `AIR`. Overlay reads and writes now verify `level === overlayLevel`.
- Fixed repeated `Failed to save chunk` `NullPointerException`s in `ChunkAccess.getBlockEntitiesPos` during `ChunkMap` unload saves with `async_block_entities=true` by deferring worker-thread `Level.removeBlockEntity` calls (e.g. from `PistonMovingBlockEntity`) to the phase-end drain.
- Fixed negative-coordinate chunk-boundary truncation in `EntityIndexSnapshot.forEachIntersecting` (previously `.toInt()` truncated toward zero instead of flooring, causing mobs to miss targets across negative chunk borders). All four query bounds now use `Mth.floor`.
- Fixed the `"CoroutineMC parallel tick groups engaged"` log message firing unconditionally after 200 ticks even when `enabled=false` or `coroutine_type=main`.
