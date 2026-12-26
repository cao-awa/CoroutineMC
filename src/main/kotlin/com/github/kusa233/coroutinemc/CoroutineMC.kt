package com.github.kusa233.coroutinemc

import com.github.kusa233.coroutinemc.command.CoroutineMCCommand
import com.github.kusa233.coroutinemc.compat.CarpetCompat
import com.github.kusa233.coroutinemc.config.CoroutineConfig
import com.github.kusa233.coroutinemc.tick.TickScheduler
import net.fabricmc.api.ModInitializer
import net.fabricmc.loader.api.FabricLoader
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
        if (FabricLoader.getInstance().isModLoaded("carpet")) {
            CarpetCompat.register()
        }
        LOGGER.info(
            "CoroutineMC initialized: enabled={}, dispatcher={}, groups={}, entities={}, blockEntities={}",
            config.enabled,
            config.type,
            TickScheduler.groupCount,
            config.asyncEntities,
            config.asyncBlockEntities
        )
    }
}
