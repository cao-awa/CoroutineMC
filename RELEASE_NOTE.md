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
- **Entity queries returned nothing beyond 16 blocks from origin (#3)** —
  by far the most impactful bug shipped so far. The entity index
  snapshot's column lookup computed the chunk coordinate
  (`blockToSectionCoord`, already blocks/16) and then shifted it right by
  4 a SECOND time — the double division matched the snapshot's column
  keys only inside the origin chunk, where `x >> 4 == x`. Every
  worker-side entity query further out (AI target searches, collision
  checks, `getEntitiesOfClass`, the `maxEntityCramming` count) addressed a
  nonexistent column and silently returned an empty result, while the
  server-thread live index saw everything fine. The reported "entity
  piles past the cramming limit take no damage" — and its notorious
  intermittency, since entities near the origin worked — both trace to
  this one shift. Fixed by addressing columns with the chunk coordinate
  directly; verified at the reported negative-X coordinates, where sheep
  piles now take cramming damage and workers see the same neighbours the
  live index does.
- **ConcurrentModificationException in `ClassInstanceMultiMap.find` (#4)**:
  the global warmed-class set let tick workers take the lock-free path on
  the LIVE section maps too (an out-of-ring query box falls back to the
  live index, e.g. a mob's follow-range target search): the lazy bucket
  creation then ran concurrently in `HashMap.computeIfAbsent` and
  crashed. Warm markers are now per-instance — the snapshot copies get
  theirs at capture (lock-free reads there and nowhere else); live maps
  and cold classes are always synchronized inside a phase.
