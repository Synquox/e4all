package link.e4mc.mixin;

import link.e4all.voice.Mc116VoiceBridge;
import link.e4all.voice.VoiceControl;
import net.minecraft.client.multiplayer.ClientPacketListener;
import net.minecraft.network.FriendlyByteBuf;
import net.minecraft.network.protocol.game.ClientboundCustomPayloadPacket;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(value = ClientPacketListener.class, priority = 900)
public abstract class ClientPacketListenerMixin {
    @Inject(method = "handleCustomPayload", at = @At("HEAD"), cancellable = true)
    private void e4all$handleVoicePayload(ClientboundCustomPayloadPacket packet, CallbackInfo ci) {
        if (Mc116VoiceBridge.CHANNEL.equals(packet.getIdentifier())) {
            // ClientboundCustomPayloadPacket.getData() returns a fresh copy of the internal buffer
            FriendlyByteBuf buf = packet.getData();
            try {
                if (buf != null) {
                    byte[] data = new byte[buf.readableBytes()];
                    buf.getBytes(buf.readerIndex(), data);
                    VoiceControl.handleClientPayload(data);
                }
            } finally {
                if (buf != null && buf.refCnt() > 0) {
                    buf.release();
                }
            }
            ci.cancel();
        }
    }
}
