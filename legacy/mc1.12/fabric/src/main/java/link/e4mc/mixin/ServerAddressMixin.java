package link.e4mc.mixin;

import link.e4all.dialtone.DialtoneTicketResolver;
import link.e4mc.E4mcClient;
import net.minecraft.client.multiplayer.ServerAddress;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.ModifyVariable;
import org.spongepowered.asm.mixin.injection.Redirect;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

@Mixin(ServerAddress.class)
public abstract class ServerAddressMixin {
    @Shadow
    @Final
    private String ipAddress;

    @Shadow
    private static String[] getServerAddress(String host) {
        throw new AssertionError();
    }

    @ModifyVariable(method = "fromString", at = @At("HEAD"), argsOnly = true)
    private static String modifyAddressString(String addrString) {
        if (addrString != null && addrString.startsWith("cloudflared://")) {
            String targetHost = addrString.substring("cloudflared://".length()).trim();

            if (targetHost.isEmpty()) {
                return addrString;
            }

            int localPort = E4mcClient.getOrCreateClientProxy(targetHost);
            return "127.0.0.1:" + localPort;
        }
        return addrString;
    }

    @Redirect(
            method = "fromString",
            at = @At(value = "INVOKE", target = "Lnet/minecraft/client/multiplayer/ServerAddress;getServerAddress(Ljava/lang/String;)[Ljava/lang/String;")
    )
    private static String[] e4all$skipSrvForTickets(String host) {
        if (DialtoneTicketResolver.isDirectTicketOrShortCode(host)) {
            return new String[]{host, Integer.toString(25565)};
        }
        return getServerAddress(host);
    }

    @Inject(method = "getIP", at = @At("HEAD"), cancellable = true)
    private void e4all$skipIdnForDialtoneTickets(CallbackInfoReturnable<String> cir) {
        if (ipAddress != null && ipAddress.startsWith("v1_")) {
            cir.setReturnValue(ipAddress);
        }
    }
}
