package link.e4mc.mixin;

import link.e4all.dialtone.DialtoneTicketResolver;
import link.e4mc.dialtone.DialtoneMixinHelper;
import net.minecraft.client.multiplayer.GuiConnecting;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.Redirect;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import java.net.InetAddress;
import java.net.UnknownHostException;

@Mixin(targets = "net.minecraft.client.multiplayer.GuiConnecting$1")
public class GuiConnectingThreadMixin {
    @Unique
    private int e4all$port = 25565;

    @Inject(method = "<init>", at = @At("RETURN"))
    private void e4all$capturePort(GuiConnecting screen, String threadName, String hostname, int port, CallbackInfo ci) {
        this.e4all$port = port;
    }

    @Redirect(
            method = "run",
            remap = false,
            at = @At(value = "INVOKE", target = "Ljava/net/InetAddress;getByName(Ljava/lang/String;)Ljava/net/InetAddress;", remap = false)
    )
    private InetAddress e4all$resolveDialtoneHost(String host) throws UnknownHostException {
        return DialtoneMixinHelper.resolveDialtoneHost(host, e4all$port);
    }

    @Inject(method = "run", at = @At("RETURN"), remap = false)
    private void e4all$cleanupPendingTarget(CallbackInfo ci) {
        DialtoneTicketResolver.clearPendingTarget();
    }
}
