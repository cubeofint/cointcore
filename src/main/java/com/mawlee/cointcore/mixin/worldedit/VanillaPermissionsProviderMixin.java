package com.mawlee.cointcore.mixin.worldedit;

import com.mawlee.cointcore.luckperms.LuckPermsIntegration;
import net.minecraft.server.level.ServerPlayer;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Pseudo;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

@Pseudo
@Mixin(targets = "com.sk89q.worldedit.neoforge.NeoForgePermissionsProvider$VanillaPermissionsProvider", remap = false)
public abstract class VanillaPermissionsProviderMixin {
    @Inject(method = "hasPermission(Lnet/minecraft/server/level/ServerPlayer;Ljava/lang/String;)Z",
            at = @At("HEAD"), cancellable = true)
    private void cointcore$checkLuckPerms(ServerPlayer player, String permission, CallbackInfoReturnable<Boolean> result) {
        if (player != null && permission != null && permission.startsWith("worldedit.")) {
            LuckPermsIntegration.permissionTristate(player.getUUID(), permission).ifPresent(result::setReturnValue);
        }
    }
}
