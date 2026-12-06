package com.github.kusa233.coroutinemc.config

import net.minecraft.util.GsonHelper
import java.io.File

class CoroutineConfig(
    val type: CoroutineType
) {
    companion object {
        fun create(file: File): CoroutineConfig {
            println(file.readText(Charsets.UTF_8))
            val config = GsonHelper.parse(file.readText(Charsets.UTF_8))
            val type: CoroutineType = config.get("coroutine_type").let { it ->
                when (it.asString.lowercase()) {
                    "main" -> CoroutineType.MAIN
                    "default" -> CoroutineType.DEFAULT
                    "io" -> CoroutineType.IO
                    "unconfined" -> CoroutineType.UNCONFINED
                    else -> throw IllegalArgumentException("Unexpected coroutine type: '$it'")
                }
            }
            return CoroutineConfig(type)
        }

        @JvmStatic
        fun main(args: Array<String>) {
            println(create(File("config/coroutinemc.json")).type)
        }
    }
}