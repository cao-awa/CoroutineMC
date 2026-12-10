package com.github.kusa233.coroutinemc.mixin;

import it.unimi.dsi.fastutil.longs.Long2ObjectMap;
import it.unimi.dsi.fastutil.objects.ObjectSet;
import net.minecraft.core.SectionPos;
import net.minecraft.server.level.DistanceManager;
import net.minecraft.server.level.ServerPlayer;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Player-removal tolerance, mirroring Paper's long-standing "Don't crash if
 * player is attempted to be removed from a chunk they aren't in" patch.
 *
 * Vanilla's removePlayer dereferences playersPerChunk.get(chunk)
 * unconditionally. The map entry is maintained ONLY by ChunkMap.move's
 * addPlayer branch — nothing in vanilla 26.3 registers a joining player's
 * section before their first move (updatePlayerStatus has no callers), so
 * a remove can arrive for a section the player was never added to — the
 * join teleport's first position confirmation hits exactly this (the
 * player's default lastSectionPos was never registered), and the NPE it
 * throws kills the REST of ChunkMap.move (the new-section addPlayer and
 * the tracking-view update): the integrated server's chunk sending state
 * machine dies half-initialized and the client is stuck on the world
 * loading screen forever — "cannot enter the world".
 *
 * Paper handles the identical hole by treating a missing entry as
 * already-removed: if the chunk has no player set, the player was never
 * registered there — the ticket/counter cleanup that follows is also a
 * no-op for an unregistered player (those were only ever raised by the
 * matching addPlayer). Skipping the whole method is therefore exactly
 * vanilla semantics for this case, minus the crash.
 */
@Mixin(DistanceManager.class)
public abstract class DistanceManagerMixin {

    @Shadow
    private Long2ObjectMap<ObjectSet<ServerPlayer>> playersPerChunk;

    @Inject(
        method = "removePlayer(Lnet/minecraft/core/SectionPos;Lnet/minecraft/server/level/ServerPlayer;)V",
        at = @At("HEAD"),
        cancellable = true
    )
    private void coroutinemc$tolerantRemovePlayer(SectionPos section, ServerPlayer player, CallbackInfo ci) {
        long packedChunk = section.chunk().pack();
        if (playersPerChunk.get(packedChunk) == null) {
            // The player is not registered in this chunk — vanilla would NPE
            // on .remove and kill the caller's remaining initialization.
            ci.cancel();
        }
    }
}
