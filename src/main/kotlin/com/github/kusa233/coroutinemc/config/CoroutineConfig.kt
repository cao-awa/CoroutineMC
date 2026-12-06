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
    /** Number of coroutine groups per tick phase; 0 = auto (half the CPU cores, at least 2). */
    val groupCount: Int,
    /** Master switch; when false every tick phase runs on the vanilla single-threaded path. */
    var enabled: Boolean,
    var asyncEntities: Boolean,
    var asyncBlockEntities: Boolean
) {
    fun typeKey(): String = when (type) {
        CoroutineType.MAIN -> "main"
        CoroutineType.DEFAULT -> "default"
        CoroutineType.IO -> "io"
        CoroutineType.UNCONFINED -> "unconfined"
    }

    fun toJson(): JsonObject {
        val obj = JsonObject()
        obj.addProperty("enabled", enabled)
        obj.addProperty("coroutine_type", typeKey())
        obj.addProperty("group_count", groupCount)
        obj.addProperty("async_entities", asyncEntities)
        obj.addProperty("async_block_entities", asyncBlockEntities)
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
            val type = when (root.optString("coroutine_type", "default")) {
                "main" -> CoroutineType.MAIN
                "default" -> CoroutineType.DEFAULT
                "io" -> CoroutineType.IO
                "unconfined" -> CoroutineType.UNCONFINED
                else -> throw IllegalArgumentException(
                    "Unexpected coroutine type: '${root.optString("coroutine_type", "")}'"
                )
            }
            return CoroutineConfig(
                type,
                root.optInt("group_count", 0),
                root.optBool("enabled", true),
                // async_* keys, falling back to the old tick_* keys if present.
                root.optBool("async_entities", root.optBool("tick_entities", true)),
                root.optBool("async_block_entities", root.optBool("tick_block_entities", true))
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
