package com.github.kusa233.coroutinemc

import com.github.kusa233.coroutinemc.command.CoroutineMCCommand
import com.github.kusa233.coroutinemc.config.CoroutineConfig
import com.github.kusa233.coroutinemc.tick.TickScheduler
import net.fabricmc.api.ModInitializer
import org.apache.logging.log4j.LogManager
import java.io.File

class CoroutineMC : ModInitializer {
    companion object {
        private val LOGGER = LogManager.getLogger("CoroutineMC")
        val CONFIG_FILE = File("config/coroutinemc.json")
    }

    override fun onInitialize() {
        val config = CoroutineConfig.create(CONFIG_FILE)
        TickScheduler.init(config, CONFIG_FILE)
        CoroutineMCCommand.register()
        LOGGER.info(
            "CoroutineMC initialized: enabled={}, dispatcher={}, groups={}, " +
                "entities={}, blockEntities={}",
            config.enabled,
            config.type,
            TickScheduler.groupCount,
            config.asyncEntities,
            config.asyncBlockEntities
        )
        if (TickScheduler.asyncEntities || TickScheduler.asyncBlockEntities) {
            LOGGER.warn(
                "Parallel tick groups are experimental. The tick barrier keeps the vanilla chunk " +
                    "system served, but vanilla's shared RandomSources are guarded by " +
                    "ThreadingDetector - entity/block entity ticks that use level.getRandom() " +
                    "(villager AI, beehives, sculk, goat rams, ...) will crash the server. " +
                    "Keep async_* flags off for vanilla-identical behaviour; use /coroutinemc to toggle."
            )
        }
    }
}
