package link.e4mc.mixin;

import link.e4all.dialtone.DialtoneAddress;
import link.e4mc.dialtone.DialtoneMixinHelper;
import net.minecraft.server.network.NetHandlerLoginServer;
import net.minecraft.util.CryptManager;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.Redirect;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import javax.crypto.SecretKey;
import java.security.PublicKey;

@Mixin(targets = "net.minecraft.server.network.NetHandlerLoginServer$2")
public class NetHandlerLoginServerThreadMixin {
    @Unique
    private NetHandlerLoginServer e4all$outer;

    @Inject(method = "<init>", at = @At("RETURN"))
    private void e4all$captureOuter(NetHandlerLoginServer outer, ThreadGroup group, String threadName, CallbackInfo ci) {
        this.e4all$outer = outer;
    }

    @Redirect(
            method = "run",
            at = @At(value = "INVOKE", target = "Lnet/minecraft/util/CryptManager;getServerIdHash(Ljava/lang/String;Ljava/security/PublicKey;Ljavax/crypto/SecretKey;)[B")
    )
    private byte[] e4all$exportKeyingMaterialDigest(String serverId, PublicKey publicKey, SecretKey secretKey) {
        if (e4all$outer != null && e4all$outer.networkManager.getRemoteAddress() instanceof DialtoneAddress) {
            return DialtoneMixinHelper.exportKeyingMaterialDigest(e4all$outer.networkManager);
        }
        return CryptManager.getServerIdHash(serverId, publicKey, secretKey);
    }
}
