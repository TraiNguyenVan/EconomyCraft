package com.reazip.economycraft.neoforge.mixin;

import com.reazip.economycraft.ping.PingSampler;
import net.minecraft.network.protocol.common.ServerboundPongPacket;
import net.minecraft.server.network.ServerCommonPacketListenerImpl;
import net.minecraft.server.network.ServerGamePacketListenerImpl;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Feeds pong replies to the common ping sampler.
 *
 * <p>Pongs arrive on the network thread; {@link PingSampler} owns the synchronisation. Only game
 * connections have a player, and non-tagged ids are ignored inside the sampler.
 */
@Mixin(ServerCommonPacketListenerImpl.class)
abstract class ServerCommonPacketListenerImplMixin {

    @Inject(method = "handlePong", at = @At("HEAD"))
    private void economycraft$onPong(ServerboundPongPacket packet, CallbackInfo ci) {
        if ((Object) this instanceof ServerGamePacketListenerImpl game && game.player != null) {
            PingSampler.onPong(game.player.getUUID(), packet.getId(), System.nanoTime());
        }
    }
}
