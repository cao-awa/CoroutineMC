package com.github.kusa233.coroutinemc.config

import com.google.gson.GsonBuilder
import com.google.gson.JsonObject
import net.minecraft.util.GsonHelper
import java.io.File

/**
 * Runtime-mutable CoroutineMC configuration.
 *
 * The default configuration ships as a resource
 * (`assets/coroutinemc/default_config.json`); when no user config exists, it
 * is copied verbatim into the config directory. An existing config file is
 * never touched on load. Toggles changed through the /coroutinemc command
 * mutate this object and are written back to disk via [save].
 */
class CoroutineConfig(
    val type: CoroutineType,
    /**
     * Number of coroutine groups per tick phase; 0 = auto (= twice the CPU
     * cores, at least 2). Note the parallel phases only engage with
     * [CoroutineType.DEFAULT]; "main" is always single-threaded.
     */
    val groupCount: Int,
    /** Master switch; when false every tick phase runs on the vanilla single-threaded path. */
    var enabled: Boolean,
    var asyncEntities: Boolean,
    /**
     * Block entity ticking through coroutine groups. DEFAULT OFF: grouping is
     * per chunk, but block entities routinely share mutable state ACROSS
     * chunks (Create/Mekanism/AE2 networks, hoppers feeding inventories) which
     * nothing in this mod protects. Vanilla-only servers may experiment with
     * `true` at their own risk — the /coroutinemc command toggles it at
     * runtime.
     */
    var asyncBlockEntities: Boolean,
    /**
     * Chunk-atomic grouping (default, recommended): every entity of a chunk
     * ticks in one group, keeping vanilla order for same-chunk interactions
     * (pushes, breeding, inventories). A dense chunk becomes one oversized
     * group — serialized like vanilla, less parallel.
     *
     * `false` splits dense chunks across groups (count-balanced): every
     * worker stays busy, but entities in the SAME chunk then tick
     * concurrently — their interaction order is no longer vanilla, and a
     * worker can observe a neighbour's half-updated state mid-tick. Only
     * choose this for farms where throughput matters more than intra-chunk
     * ordering.
     */
    var atomicChunkTick: Boolean,
    /**
     * Tick dimensions in parallel (default on): the overworld stays on the
     * server thread, every other level ticks on its own dedicated thread
     * (each still running its entity phases through coroutine groups).
     * Cross-level interactions (portal entity/item transfer, some mod
     * machinery) assume sequential level ticks in vanilla; disabling trades
     * wall-time back for that assumption.
     */
    var parallelDimensions: Boolean
) {
    fun typeKey(): String = when (type) {
        CoroutineType.MAIN -> "main"
        CoroutineType.DEFAULT -> "default"
    }

    fun toJson(): JsonObject {
        val obj = JsonObject()
        obj.addProperty("enabled", enabled)
        obj.addProperty("coroutine_type", typeKey())
        obj.addProperty("group_count", groupCount)
        obj.addProperty("async_entities", asyncEntities)
        obj.addProperty("async_block_entities", asyncBlockEntities)
        obj.addProperty("atomic_chunk_tick", atomicChunkTick)
        obj.addProperty("parallel_dimensions", parallelDimensions)
        return obj
    }

    fun save(file: File) {
        file.parentFile?.mkdirs()
        file.writeText(GSON.toJson(toJson()), Charsets.UTF_8)
    }

    companion object {
        private val GSON = GsonBuilder().setPrettyPrinting().create()

        /** Shipped default configuration, bundled in the mod jar. */
        private const val DEFAULT_CONFIG_RESOURCE = "/assets/coroutinemc/default_config.json"

        fun create(file: File): CoroutineConfig {
            val root: JsonObject = if (file.exists()) {
                GsonHelper.parse(file.readText(Charsets.UTF_8))
            } else {
                // No user config: copy the bundled default verbatim, then load it.
                val default = defaultConfigText()
                file.parentFile?.mkdirs()
                file.writeText(default, Charsets.UTF_8)
                GsonHelper.parse(default)
            }
            return parse(root)
        }

        private fun parse(root: JsonObject): CoroutineConfig {
            val typeKey = root.optString("coroutine_type", "default")
            val type = when (typeKey) {
                "main" -> CoroutineType.MAIN
                "default" -> CoroutineType.DEFAULT
                // Removed dispatchers, kept as recognized-but-rejected so old
                // configs fail loudly with the reason instead of a generic
                // parse error: "io" oversubscribed the CPU pool and
                // "unconfined" silently ran groups inline on the server
                // thread (the group body has no suspension points), which
                // degraded the whole mod to vanilla-serial.
                "io", "unconfined" -> throw IllegalArgumentException(
                    "coroutine_type '$typeKey' was removed; use 'default' (parallel) or 'main' (vanilla-serial)"
                )
                else -> throw IllegalArgumentException(
                    "Unexpected coroutine type: '$typeKey'"
                )
            }
            return CoroutineConfig(
                type,
                root.optInt("group_count", 0),
                root.optBool("enabled", true),
                // async_* keys, falling back to the old tick_* keys if present.
                root.optBool("async_entities", root.optBool("tick_entities", true)),
                root.optBool("async_block_entities", root.optBool("tick_block_entities", false)),
                root.optBool("atomic_chunk_tick", true),
                root.optBool("parallel_dimensions", true)
            )
        }

        private fun defaultConfigText(): String {
            val resource = CoroutineConfig::class.java.getResource(DEFAULT_CONFIG_RESOURCE)
            requireNotNull(resource) { "Missing bundled default config: $DEFAULT_CONFIG_RESOURCE" }
            return resource.readText(Charsets.UTF_8)
        }

        private fun JsonObject.optString(name: String, default: String): String {
            val element = get(name) ?: return default
            return if (element.isJsonPrimitive) element.asJsonPrimitive.asString else default
        }

        private fun JsonObject.optInt(name: String, default: Int): Int {
            val element = get(name) ?: return default
            return if (element.isJsonPrimitive) element.asJsonPrimitive.asInt else default
        }

        private fun JsonObject.optBool(name: String, default: Boolean): Boolean {
            val element = get(name) ?: return default
            return if (element.isJsonPrimitive) element.asJsonPrimitive.asBoolean else default
        }
    }
}
