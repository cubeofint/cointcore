package com.mawlee.cointcore.mixin.immersiveengineering;

import blusunrize.immersiveengineering.api.utils.ItemUtils;
import net.minecraft.world.item.ItemStack;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Eternal Stella removes DAMAGE and MAX_DAMAGE. IE's manual durability arithmetic
 * otherwise treats the resulting zero maximum as a broken tool and shrinks the stack.
 */
@Mixin(value = ItemUtils.class, remap = false)
public abstract class ItemUtilsDurabilityMixin {
    @Inject(method = "damageDirect", at = @At("HEAD"), cancellable = true, remap = false)
    private static void cointcore$preserveUnbreakableTool(ItemStack stack, int amount, CallbackInfo ci) {
        if (!stack.isDamageableItem()) {
            ci.cancel();
        }
    }
}
