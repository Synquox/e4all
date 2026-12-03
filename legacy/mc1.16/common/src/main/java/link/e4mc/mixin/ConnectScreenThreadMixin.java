package link.e4mc.mixin;

import link.e4all.dialtone.DialtoneTicketResolver;
import link.e4mc.Config;
import net.minecraft.client.gui.screens.ConnectScreen;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.Redirect;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import java.net.InetAddress;
import java.net.UnknownHostException;

@Mixin(targets = "net.minecraft.client.gui.screens.ConnectScreen$1")
public class ConnectScreenThreadMixin {
    @Unique
    private int e4all$port = 25565;

    @Inject(method = "<init>", at = @At("RETURN"))
    private void e4all$capturePort(ConnectScreen screen, String threadName, String hostname, int port, CallbackInfo ci) {
        this.e4all$port = port;
    }

    @Redirect(
            method = "run",
            at = @At(value = "INVOKE", target = "Ljava/net/InetAddress;getByName(Ljava/lang/String;)Ljava/net/InetAddress;", remap = false)
    )
    private InetAddress e4all$resolveDialtoneHost(String host) throws UnknownHostException {
        DialtoneTicketResolver.PendingTarget target = DialtoneTicketResolver.resolve(
                host,
                e4all$port,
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

    @Inject(method = "run", at = @At("RETURN"))
    private void e4all$cleanupPendingTarget(CallbackInfo ci) {
        DialtoneTicketResolver.clearPendingTarget();
    }
}
