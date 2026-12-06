package com.github.kusa233.coroutinemc.mixin;

import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.level.entity.PersistentEntitySectionManager;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

/** Exposes ServerLevel's entity manager for the per-phase index snapshot. */
@Mixin(ServerLevel.class)
public interface ServerLevelAccessor {

    @Accessor("entityManager")
    PersistentEntitySectionManager<Entity> getEntityManager();
}
