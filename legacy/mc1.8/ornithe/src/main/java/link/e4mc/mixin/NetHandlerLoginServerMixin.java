package link.e4mc.mixin;

import link.e4all.dialtone.DialtoneAddress;
import link.e4mc.Config;
import net.minecraft.network.NetworkManager;
import net.minecraft.network.login.client.C01PacketEncryptionResponse;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.network.NetHandlerLoginServer;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Redirect;

import javax.crypto.SecretKey;
import java.security.PrivateKey;
import java.util.Arrays;

@Mixin(NetHandlerLoginServer.class)
public class NetHandlerLoginServerMixin {
    @Shadow
    @Final
    public NetworkManager networkManager;

    @Redirect(
            method = "processLoginStart",
            at = @At(value = "INVOKE", target = "Lnet/minecraft/server/MinecraftServer;isServerInOnlineMode()Z")
    )
    private boolean e4all$redirectIsOnlineMode(MinecraftServer instance) {
        if (Config.INSTANCE.offlineMode.value()) {
            return false;
        }
        if (networkManager.getRemoteAddress() instanceof DialtoneAddress) {
            return true;
        }
        return instance.isServerInOnlineMode();
    }

    @Redirect(
            method = "processEncryptionResponse",
            at = @At(value = "INVOKE", target = "Lnet/minecraft/network/login/client/C01PacketEncryptionResponse;getVerifyToken(Ljava/security/PrivateKey;)[B")
    )
    private byte[] e4all$skipVerifyTokenForDialtone(C01PacketEncryptionResponse instance, PrivateKey privateKey) {
        if (networkManager.getRemoteAddress() instanceof DialtoneAddress) {
            return new byte[0];
        }
        return instance.getVerifyToken(privateKey);
    }

    @Redirect(
            method = "processEncryptionResponse",
            at = @At(value = "INVOKE", target = "Ljava/util/Arrays;equals([B[B)Z", remap = false)
    )
    private boolean e4all$skipNonceCheckForDialtone(byte[] lhs, byte[] rhs) {
        if (networkManager.getRemoteAddress() instanceof DialtoneAddress) {
            return true;
        }
        return Arrays.equals(lhs, rhs);
    }

    @Redirect(
            method = "processEncryptionResponse",
            at = @At(value = "INVOKE", target = "Lnet/minecraft/network/login/client/C01PacketEncryptionResponse;getSecretKey(Ljava/security/PrivateKey;)Ljavax/crypto/SecretKey;")
    )
    private SecretKey e4all$skipGetSecretKeyForDialtone(C01PacketEncryptionResponse instance, PrivateKey privateKey) {
        if (networkManager.getRemoteAddress() instanceof DialtoneAddress) {
            return null;
        }
        return instance.getSecretKey(privateKey);
    }

    @Redirect(
            method = "processEncryptionResponse",
            at = @At(value = "INVOKE", target = "Lnet/minecraft/network/NetworkManager;enableEncryption(Ljavax/crypto/SecretKey;)V")
    )
    private void e4all$skipEnableEncryptionForDialtone(NetworkManager instance, SecretKey secretKey) {
        if (networkManager.getRemoteAddress() instanceof DialtoneAddress) {
            return;
        }
        if (secretKey != null) {
            instance.enableEncryption(secretKey);
        }
    }
}
