# CoroutineMC 1.0.0-rc7

## Fixed

- **Mobs crossing nether portals generated broken gates (#2)**: a PLAYER's
  dimension change runs on the server thread and builds the destination
  portal inline — every block sees the blocks placed before it, so the
  mid-construction shape cascades self-heal. A MOB's dimension change runs
  on a tick worker inside the entity phase: every setBlock deferred, and
  the per-write replay at the phase-end drain dismantled the half-written
  gate, leaving one lonely portal block. Aborting-and-retrying doesn't
  work either — vanilla's `handlePortal` sets the 300-tick portal
  cooldown BEFORE resolving the destination, so an aborted mob stands in
  the gate for 15 seconds. The fix routes portal search AND creation
  through a new round-trip: the worker submits the call and parks; the
  phase barrier (otherwise idle while waiting for the phase's groups)
  pumps the round-trip queue; the portal builds inline-vanilla on the
  server thread; the worker wakes with the real rectangle and the
  dimension change completes in the same tick — no cooldown, a complete
  gate, and every later mob's search finding the same committed portal
  instead of stacking a second one on top.
