package link.e4mc.mixin.forge;

import link.e4all.voice.Mc112VoiceBridge;
import link.e4all.voice.VoiceControl;
import net.minecraft.entity.player.EntityPlayerMP;
import net.minecraft.network.NetHandlerPlayServer;
import net.minecraft.network.PacketBuffer;
import net.minecraft.network.play.client.CPacketCustomPayload;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(value = NetHandlerPlayServer.class, priority = 900)
public abstract class NetHandlerPlayServerMixin {
    @Shadow
    public EntityPlayerMP player;

    @Inject(method = "processCustomPayload", at = @At("HEAD"), cancellable = true)
    private void e4all$handleVoicePayload(CPacketCustomPayload packetIn, CallbackInfo ci) {
        if (Mc112VoiceBridge.CHANNEL.equals(packetIn.getChannelName())) {
            PacketBuffer buf = packetIn.getBufferData();
            if (buf != null && this.player != null) {
                byte[] data = new byte[buf.readableBytes()];
                buf.getBytes(buf.readerIndex(), data);
                VoiceControl.handleServerPayload(this.player.getUniqueID(), this.player.getName(), data);
            }
            // CPacketCustomPayload.processPacket releases data immediately after processCustomPayload returns
            ci.cancel();
        }
    }
}
