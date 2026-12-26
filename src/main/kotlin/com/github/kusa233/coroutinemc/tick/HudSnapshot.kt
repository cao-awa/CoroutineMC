package com.github.kusa233.coroutinemc.tick

/**
 * End-of-tick load snapshot for the optional Carpet HUD logger "cmcInfo".
 *
 * @property totalNanos total wall time spent in CoroutineMC's grouped tick
 *   phases during the tick (sum over the tick's runGrouped calls)
 * @property workerNanos tick time of each worker OS thread that executed at
 *   least one group during the tick, sorted by thread id
 * @property groups the largest number of non-empty groups among the tick's
 *   phases
 */
data class HudSnapshot(val totalNanos: Long, val workerNanos: List<Long>, val groups: Int) {
    companion object {
        @JvmField
        val EMPTY = HudSnapshot(0L, emptyList(), 0)
    }
}
