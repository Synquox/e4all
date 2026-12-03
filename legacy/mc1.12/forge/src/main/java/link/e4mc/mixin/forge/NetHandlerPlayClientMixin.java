package link.e4mc.mixin.forge;

import link.e4all.voice.Mc112VoiceBridge;
import link.e4all.voice.VoiceControl;
import net.minecraft.client.network.NetHandlerPlayClient;
import net.minecraft.network.PacketBuffer;
import net.minecraft.network.play.server.SPacketCustomPayload;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(value = NetHandlerPlayClient.class, priority = 900)
public abstract class NetHandlerPlayClientMixin {
    @Inject(method = "handleCustomPayload", at = @At("HEAD"), cancellable = true)
    private void e4all$handleVoicePayload(SPacketCustomPayload packetIn, CallbackInfo ci) {
        if (Mc112VoiceBridge.CHANNEL.equals(packetIn.getChannelName())) {
            PacketBuffer buf = packetIn.getBufferData();
            if (buf != null) {
                byte[] data = new byte[buf.readableBytes()];
                buf.getBytes(buf.readerIndex(), data);
                VoiceControl.handleClientPayload(data);
            }
            // SPacketCustomPayload.processPacket releases data immediately after handleCustomPayload returns
            ci.cancel();
        }
    }
}
