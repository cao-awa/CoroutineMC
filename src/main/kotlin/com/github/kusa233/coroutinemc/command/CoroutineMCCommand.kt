package com.github.kusa233.coroutinemc.command

import com.github.kusa233.coroutinemc.config.CoroutineType
import com.github.kusa233.coroutinemc.tick.TickScheduler
import com.mojang.brigadier.arguments.BoolArgumentType
import com.mojang.brigadier.context.CommandContext
import net.fabricmc.fabric.api.command.v2.CommandRegistrationCallback
import net.fabricmc.fabric.api.permission.v1.PermissionNode
import net.fabricmc.fabric.api.permission.v1.PermissionPredicates
import net.minecraft.commands.CommandSourceStack
import net.minecraft.commands.Commands
import net.minecraft.network.chat.Component
import net.minecraft.server.permissions.PermissionLevel

/**
 * `/coroutinemc` — runtime control over coroutine-group ticking.
 *
 * ```
 * /coroutinemc                                   show current status
 * /coroutinemc enabled <true|false>              master switch (false = all vanilla)
 * /coroutinemc entities <true|false>             async entity ticking
 * /coroutinemc block_entities <true|false>       async block entity ticking
 * ```
 *
 * Every change takes effect immediately (the mixin gates are re-evaluated on
 * each tick) and is written back to `config/coroutinemc.json`.
 */
object CoroutineMCCommand {

    private val PERMISSION = PermissionNode.of("coroutinemc", "command")

    fun register() {
        CommandRegistrationCallback.EVENT.register { dispatcher, _, _ ->
            dispatcher.register(
                Commands.literal("coroutinemc")
                    .requires(PermissionPredicates.require(PERMISSION, PermissionLevel.ADMINS))
                    .executes { context -> status(context.source) }
                    .then(
                        Commands.literal("enabled")
                            .then(
                                Commands.argument("value", BoolArgumentType.bool()).executes { context ->
                                    setEnabled(context, BoolArgumentType.getBool(context, "value"))
                                }
                            )
                    )
                    .then(
                        Commands.literal("entities")
                            .then(
                                Commands.argument("value", BoolArgumentType.bool()).executes { context ->
                                    toggle(context, "async_entities", TickScheduler::setEntitiesAsync)
                                }
                            )
                    )
                    .then(
                        Commands.literal("block_entities")
                            .then(
                                Commands.argument("value", BoolArgumentType.bool()).executes { context ->
                                    toggle(context, "async_block_entities", TickScheduler::setBlockEntitiesAsync)
                                }
                            )
                    )
            )
        }
    }

    private fun setEnabled(context: CommandContext<CommandSourceStack>, value: Boolean): Int {
        TickScheduler.setEnabled(value)
        val message = if (value) {
            "CoroutineMC: enabled=true, per-type async flags apply again. Config saved."
        } else {
            "CoroutineMC: enabled=false, all ticks now use the vanilla single-threaded path. Config saved."
        }
        context.source.sendSuccess({ Component.literal(message) }, true)
        return 1
    }

    private fun toggle(
        context: CommandContext<CommandSourceStack>,
        key: String,
        setter: (Boolean) -> Unit
    ): Int {
        val value = BoolArgumentType.getBool(context, "value")
        setter(value)
        val effective = if (TickScheduler.config.enabled) "" else " (ignored while enabled=false)"
        context.source.sendSuccess(
            { Component.literal("CoroutineMC: $key set to $value$effective. Config saved.") },
            true
        )
        return 1
    }

    private fun status(source: CommandSourceStack): Int {
        val config = TickScheduler.config
        val groups = TickScheduler.groupCount
        val grouping = if (config.atomicChunkTick) {
            // Whole-chunk greedy deal, weighted by entity count.
            "chunk-atomic, weight-balanced"
        } else {
            // Chunks exceeding one group's share are split round-robin.
            "count-balanced, chunks splittable"
        }
        source.sendSuccess(
            {
                Component.literal(
                    "CoroutineMC: enabled=${config.enabled}, dispatcher=${config.typeKey()}, " +
                        "groups=$groups ($grouping)"
                )
            },
            false
        )
        source.sendSuccess(
            {
                Component.literal(
                    // "Effective" here must NOT read the mid-tick gate
                    // (TickScheduler.asyncEntities): that value folds in the
                    // per-level settle window, which is decided from a
                    // ThreadLocal only published while ServerLevel.tick runs
                    // on the server thread — a command executes outside that
                    // window and would always read false, misreporting a
                    // working scheduler as disabled. The config view plus the
                    // settle-window note is the honest status.
                    "CoroutineMC: async flags: entities=${config.asyncEntities}, " +
                        "block_entities=${config.asyncBlockEntities}" +
                        if (config.enabled && config.type != CoroutineType.MAIN) {
                            " (engages once each level passes its 200-tick settle window)"
                        } else {
                            " (inactive: enabled=${config.enabled}, type=${config.typeKey()})"
                        }
                )
            },
            false
        )
        source.sendSuccess(
            {
                Component.literal(
                    "CoroutineMC: entity ticks dropped by sort races so far: ${TickScheduler.sortRaceCount}"
                )
            },
            false
        )
        return 1
    }
}
