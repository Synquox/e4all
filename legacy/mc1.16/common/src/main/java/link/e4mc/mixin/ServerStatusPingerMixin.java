package link.e4mc.mixin;

import link.e4all.dialtone.DialtoneTicketResolver;
import link.e4mc.Config;
import net.minecraft.client.multiplayer.ServerData;
import net.minecraft.client.multiplayer.ServerStatusPinger;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.Redirect;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import java.net.InetAddress;
import java.net.UnknownHostException;

@Mixin(ServerStatusPinger.class)
public class ServerStatusPingerMixin {
    @Redirect(
            method = "pingServer",
            at = @At(value = "INVOKE", target = "Ljava/net/InetAddress;getByName(Ljava/lang/String;)Ljava/net/InetAddress;", remap = false)
    )
    private InetAddress e4all$resolveDialtonePingHost(String host) throws UnknownHostException {
        DialtoneTicketResolver.PendingTarget target = DialtoneTicketResolver.resolve(
                host,
                25565,
                Config.INSTANCE.dialtonePlayerEnabled.value(),
                Config.INSTANCE.inviteCodeServiceUrl.value()
        );
        DialtoneTicketResolver.setPendingTarget(target);

        if (target != null && !target.hasRelayFallback) {
            return InetAddress.getByAddress(host, new byte[]{127, 0, 0, 1});
        }
        if (target == null && DialtoneTicketResolver.isDirectTicketOrShortCode(host)) {
            throw new UnknownHostException("Could not resolve invite code or P2P address: " + host);
        }
        return InetAddress.getByName(host);
    }

    @Inject(method = "pingServer", at = @At("RETURN"))
    private void e4all$cleanupPendingPingTarget(ServerData serverData, Runnable runnable, CallbackInfo ci) {
        DialtoneTicketResolver.clearPendingTarget();
    }
}
