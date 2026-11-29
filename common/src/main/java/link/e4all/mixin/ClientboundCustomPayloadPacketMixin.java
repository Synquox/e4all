package link.e4all.mixin;

import link.e4all.voice.VoiceControlPayload;
import net.minecraft.network.FriendlyByteBuf;
import net.minecraft.network.protocol.common.ClientboundCustomPayloadPacket;
import net.minecraft.network.protocol.common.custom.CustomPacketPayload;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Coerce;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

@Mixin(ClientboundCustomPayloadPacket.class)
public class ClientboundCustomPayloadPacketMixin {

    @Inject(method = "readPayload",
            at = @At("HEAD"), require = 0)
    private static void e4all$captureVoicePayload(@Coerce Object id, FriendlyByteBuf buf,
                                                  CallbackInfoReturnable<CustomPacketPayload> cir) {
        try {
            VoiceControlPayload.beginCapture(id, buf);
        } catch (Throwable ignored) {
        }
    }

    @Inject(method = "readPayload",
            at = @At("RETURN"), require = 0)
    private static void e4all$finishCaptureVoicePayload(@Coerce Object id, FriendlyByteBuf buf,
                                                        CallbackInfoReturnable<CustomPacketPayload> cir) {
        try {
            VoiceControlPayload.finishCapture(cir.getReturnValue());
        } catch (Throwable ignored) {
        }
    }
}
