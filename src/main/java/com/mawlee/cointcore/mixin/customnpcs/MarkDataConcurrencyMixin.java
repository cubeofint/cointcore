package com.mawlee.cointcore.mixin.customnpcs;

import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import net.minecraft.world.entity.LivingEntity;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Pseudo;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.Coerce;

/** CustomNPCs 1.21.1.20251230 shares a plain HashMap between world-generation threads. */
@Pseudo
@Mixin(targets = "noppes.npcs.controllers.data.MarkData", remap = false)
public abstract class MarkDataConcurrencyMixin {
    @Unique
    private static final Object cointcore$markDataLock = new Object();

    @Coerce
    @WrapMethod(method = "get(Lnet/minecraft/world/entity/LivingEntity;)Lnoppes/npcs/controllers/data/MarkData;",
            remap = false, require = 1)
    private static Object cointcore$serializeCacheAccess(LivingEntity entity, Operation<Object> original) {
        // Lock initialization too: publishing the entry before entity/NBT are initialized is unsafe.
        // The monitor is reentrant and is released even if CustomNPCs throws while reading NBT.
        synchronized (cointcore$markDataLock) {
            return original.call(entity);
        }
    }
}
