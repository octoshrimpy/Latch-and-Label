package com.latchandlabel.mixin.client;

import com.latchandlabel.client.transfer.SilentContainer;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientPacketListener;
import net.minecraft.network.protocol.game.ClientboundOpenScreenPacket;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/** Keeps the container menu a bot needs, without ever showing its screen. */
@Mixin(ClientPacketListener.class)
public abstract class ClientPacketListenerSilentOpenMixin {
    @Inject(method = "handleOpenScreen", at = @At("HEAD"), cancellable = true)
    private void latchlabel$openSilently(ClientboundOpenScreenPacket packet, CallbackInfo ci) {
        Minecraft client = Minecraft.getInstance();
        // HEAD also runs on the network thread, before vanilla re-dispatches to the client thread.
        if (!client.isSameThread() || client.player == null || SilentContainer.target() == null) {
            return;
        }
        client.player.containerMenu = packet.getType().create(packet.getContainerId(), client.player.getInventory());
        ci.cancel();
    }
}
