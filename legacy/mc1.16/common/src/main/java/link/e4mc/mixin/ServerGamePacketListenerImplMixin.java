package link.e4mc.mixin;

import link.e4all.voice.Mc116VoiceBridge;
import link.e4all.voice.VoiceControl;
import net.minecraft.network.FriendlyByteBuf;
import net.minecraft.network.protocol.game.ServerboundCustomPayloadPacket;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.network.ServerGamePacketListenerImpl;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(value = ServerGamePacketListenerImpl.class, priority = 900)
public abstract class ServerGamePacketListenerImplMixin {
    @Shadow
    public ServerPlayer player;

    @Inject(method = "handleCustomPayload", at = @At("HEAD"), cancellable = true)
    private void e4all$handleVoicePayload(ServerboundCustomPayloadPacket packet, CallbackInfo ci) {
        ServerboundCustomPayloadPacketAccessor accessor = (ServerboundCustomPayloadPacketAccessor) packet;
        if (Mc116VoiceBridge.CHANNEL.equals(accessor.e4all$getIdentifier())) {
            FriendlyByteBuf buf = accessor.e4all$getData();
            if (buf != null && this.player != null) {
                byte[] data = new byte[buf.readableBytes()];
                buf.getBytes(buf.readerIndex(), data);
                VoiceControl.handleServerPayload(this.player.getUUID(), this.player.getScoreboardName(), data);
            }
            // ServerboundCustomPayloadPacket.handle releases data immediately after handleCustomPayload returns
            ci.cancel();
        }
    }
}
