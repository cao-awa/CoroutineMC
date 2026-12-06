package com.github.kusa233.coroutinemc

import com.github.kusa233.coroutinemc.config.CoroutineConfig
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import net.fabricmc.api.ModInitializer
import org.apache.logging.log4j.LogManager
import java.io.File

class CoroutineMC : ModInitializer {
    companion object {
        private val LOGGER = LogManager.getLogger("CoroutineMC")
        val CONFIG_FILE = File("config/coroutinemc.conf")
        val SCOPE = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    }

    override fun onInitialize() {
        val config = CoroutineConfig.create(CONFIG_FILE)
        LOGGER.info("Initializing CoroutineMC with '${config.type}' dispatcher")
    }
}
