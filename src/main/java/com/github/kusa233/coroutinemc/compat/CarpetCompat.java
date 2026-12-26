package com.github.kusa233.coroutinemc.compat;

import carpet.CarpetExtension;
import carpet.CarpetServer;
import carpet.logging.HUDController;
import carpet.logging.HUDLogger;
import carpet.logging.LoggerRegistry;
import net.minecraft.network.chat.Component;
import net.minecraft.server.MinecraftServer;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import java.lang.reflect.Field;
import java.util.function.Supplier;

/**
 * Optional Carpet integration: registers the "cmcInfo" HUD logger through
 * Carpet's extension API. Loaded only when Carpet is present (see
 * CoroutineMC#onInitialize), so this class is never resolved without Carpet on
 * the classpath.
 */
public final class CarpetCompat {
    private static final String LOGGER_NAME = "cmcInfo";
    private static final Logger LOGGER = LogManager.getLogger("CoroutineMC");

    /** Quick-access flag Carpet flips while at least one player subscribes to cmcInfo. */
    public static boolean __cmcInfo = false;

    private static HUDLogger hudLogger;

    private CarpetCompat() {
    }

    public static void register() {
        CarpetServer.manageExtension(new Extension());
        // HUDController.update_hud() runs once a second: it clears player_huds,
        // invokes the built-in HUD loggers and the registered HUD listeners,
        // then sends the tab-list packet. Messages added from
        // CarpetExtension.onTick (which runs AFTER update_hud) would sit in
        // player_huds until the next update_hud clears them unsent. Emit from
        // a HUD listener so the lines join the same refresh that is sent out.
        HUDController.register(CarpetCompat::emitHud);
    }

    private static void emitHud(MinecraftServer server) {
        HUDLogger logger = hudLogger;
        if (!__cmcInfo || logger == null) {
            return;
        }
        Supplier<Component[]> lines = CmcInfoHud::buildLines;
        logger.log(lines);
    }

    private static final class Extension implements CarpetExtension {
        @Override
        public String version() {
            return "coroutinemc";
        }

        @Override
        public void registerLoggers() {
            try {
                Field field = CarpetCompat.class.getField("__cmcInfo");
                hudLogger = new HUDLogger(field, LOGGER_NAME, null, null);
                LoggerRegistry.registerLogger(LOGGER_NAME, hudLogger);
            } catch (NoSuchFieldException e) {
                LOGGER.error("Failed to register Carpet HUD logger {}", LOGGER_NAME, e);
            }
        }
    }
}
