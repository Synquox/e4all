package link.e4mc.mixin;

import link.e4all.dialtone.DialtoneTicketResolver;
import link.e4mc.dialtone.DialtoneMixinHelper;
import net.minecraft.client.multiplayer.ServerData;
import net.minecraft.client.network.OldServerPinger;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.Redirect;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import java.net.InetAddress;
import java.net.UnknownHostException;

@Mixin(OldServerPinger.class)
public class OldServerPingerMixin {
    @Redirect(
            method = "ping",
            at = @At(value = "INVOKE", target = "Ljava/net/InetAddress;getByName(Ljava/lang/String;)Ljava/net/InetAddress;", remap = false)
    )
    private InetAddress e4all$resolveDialtonePingHost(String host) throws UnknownHostException {
        return DialtoneMixinHelper.resolveDialtoneHost(host, 25565);
    }

    @Inject(method = "ping", at = @At("RETURN"))
    private void e4all$cleanupPendingPingTarget(ServerData serverData, CallbackInfo ci) {
        DialtoneTicketResolver.clearPendingTarget();
    }
}
