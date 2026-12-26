package com.github.kusa233.coroutinemc.compat

import com.github.kusa233.coroutinemc.tick.HudSnapshot
import com.github.kusa233.coroutinemc.tick.TickScheduler
import net.minecraft.ChatFormatting
import net.minecraft.network.chat.Component
import net.minecraft.network.chat.MutableComponent
import java.util.Locale

/**
 * Formats the Carpet HUD lines for the optional "cmcInfo" logger:
 *
 * ```
 * CMC L: 10.0ms / W: 18 / G: 18
 * 1.0 / 2.0 / 3.0 / ... (ten values per line)
 * ```
 *
 * L is the total grouped-tick wall time of the last server tick, W the
 * number of worker threads that ran tick work, G the largest number of
 * non-empty groups among the tick's phases. The following lines are each
 * worker's load time in milliseconds, ten values per line, with threshold
 * colours.
 */
object CmcInfoHud {
    private const val VALUES_PER_LINE = 10

    private const val L_YELLOW_MS = 25.0
    private const val L_RED_MS = 35.0
    private const val L_PURPLE_MS = 50.0

    private const val WORKER_YELLOW_MS = 10.0
    private const val WORKER_RED_MS = 20.0
    private const val WORKER_PURPLE_MS = 25.0

    @JvmStatic
    fun buildLines(): Array<Component> = buildLines(TickScheduler.hudSnapshot())

    /** Format an explicit snapshot (also used by tests/probes). */
    @JvmStatic
    fun buildLines(snapshot: HudSnapshot): Array<Component> {
        val totalMs = snapshot.totalNanos / 1_000_000.0
        val workerMs = snapshot.workerNanos.map { it / 1_000_000.0 }

        val lines = ArrayList<Component>(1 + (workerMs.size + VALUES_PER_LINE - 1) / VALUES_PER_LINE)
        lines.add(
            Component.literal("CMC L: ")
                .append(loadText(totalMs, L_YELLOW_MS, L_RED_MS, L_PURPLE_MS, withUnit = true))
                .append(Component.literal(" / W: ${workerMs.size} / G: ${snapshot.groups}"))
        )
        for (chunk in workerMs.chunked(VALUES_PER_LINE)) {
            var line: MutableComponent? = null
            for (ms in chunk) {
                val text = loadText(ms, WORKER_YELLOW_MS, WORKER_RED_MS, WORKER_PURPLE_MS, withUnit = false)
                line = if (line == null) text else line.append(Component.literal(" / ")).append(text)
            }
            if (line != null) lines.add(line)
        }
        return lines.toTypedArray()
    }

    private fun loadText(
        ms: Double,
        yellowThreshold: Double,
        redThreshold: Double,
        purpleThreshold: Double,
        withUnit: Boolean,
    ): MutableComponent {
        val format = if (withUnit) "%.1fms" else "%.1f"
        val text = String.format(Locale.ROOT, format, ms)
        val color = when {
            ms > purpleThreshold -> ChatFormatting.DARK_PURPLE
            ms > redThreshold -> ChatFormatting.RED
            ms > yellowThreshold -> ChatFormatting.YELLOW
            else -> null
        }
        val component = Component.literal(text)
        return if (color == null) component else component.withStyle(color)
    }
}
