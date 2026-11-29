package link.e4mc.mixin;

import link.e4all.dialtone.DialtoneAddress;
import link.e4mc.dialtone.DialtoneMixinHelper;
import net.minecraft.client.network.NetHandlerLoginClient;
import net.minecraft.network.NetworkManager;
import net.minecraft.network.login.server.S01PacketEncryptionRequest;
import net.minecraft.util.CryptManager;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Redirect;

import javax.crypto.SecretKey;
import java.security.PublicKey;

@Mixin(NetHandlerLoginClient.class)
public class NetHandlerLoginClientMixin {
    @Shadow
    @Final
    private NetworkManager networkManager;

    @Redirect(
            method = "handleEncryptionRequest",
            at = @At(value = "INVOKE", target = "Lnet/minecraft/network/login/server/S01PacketEncryptionRequest;getPublicKey()Ljava/security/PublicKey;")
    )
    private PublicKey e4all$skipPublicKeyForDialtone(S01PacketEncryptionRequest instance) {
        if (networkManager.getRemoteAddress() instanceof DialtoneAddress) {
            return null;
        }
        return instance.getPublicKey();
    }

    @Redirect(
            method = "handleEncryptionRequest",
            at = @At(value = "INVOKE", target = "Lnet/minecraft/util/CryptManager;getServerIdHash(Ljava/lang/String;Ljava/security/PublicKey;Ljavax/crypto/SecretKey;)[B")
    )
    private byte[] e4all$exportKeyingMaterialDigest(String serverId, PublicKey publicKey, SecretKey secretKey) {
        if (networkManager.getRemoteAddress() instanceof DialtoneAddress) {
            return DialtoneMixinHelper.exportKeyingMaterialDigest(networkManager);
        }
        return CryptManager.getServerIdHash(serverId, publicKey, secretKey);
    }
}
