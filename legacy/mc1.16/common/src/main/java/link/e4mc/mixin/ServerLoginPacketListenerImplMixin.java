package link.e4mc.mixin;

import link.e4all.DialtoneConnectionExtensions;
import link.e4all.dialtone.DialtoneAddress;
import link.e4mc.Config;
import link.e4mc.LoginUuidFixHelper;
import net.minecraft.network.Connection;
import net.minecraft.network.chat.TextComponent;
import net.minecraft.network.protocol.login.ServerboundHelloPacket;
import net.minecraft.network.protocol.login.ServerboundKeyPacket;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.network.ServerLoginPacketListenerImpl;
import net.minecraft.util.Crypt;
import net.minecraft.util.CryptException;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.Redirect;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import javax.crypto.Cipher;
import javax.crypto.SecretKey;
import java.nio.charset.StandardCharsets;
import java.security.Key;
import java.security.PrivateKey;
import java.security.PublicKey;
import java.util.Arrays;

@Mixin(ServerLoginPacketListenerImpl.class)
public class ServerLoginPacketListenerImplMixin {
    @Shadow
    @Final
    public Connection connection;

    @Shadow
    @Final
    private MinecraftServer server;

    @Inject(method = "handleHello", at = @At("HEAD"), cancellable = true)
    private void e4all$preventHostImpersonation(ServerboundHelloPacket packet, CallbackInfo ci) {
        if (LoginUuidFixHelper.preventHostImpersonation(
                server,
                connection,
                packet.getGameProfile(),
                reason -> ((ServerLoginPacketListenerImpl) (Object) this).disconnect(new TextComponent(reason)))) {
            ci.cancel();
        }
    }

    @Inject(method = "handleHello", at = @At("TAIL"))
    private void e4all$resolveOfflineUuidTail(ServerboundHelloPacket packet, CallbackInfo ci) {
        LoginUuidFixHelper.resolveOfflineUuidTail(
                this,
                server,
                connection,
                reason -> ((ServerLoginPacketListenerImpl) (Object) this).disconnect(new TextComponent(reason)));
    }

    @Redirect(
            method = "handleHello",
            at = @At(value = "INVOKE", target = "Lnet/minecraft/server/MinecraftServer;usesAuthentication()Z")
    )
    private boolean e4all$redirectUsesAuthentication(MinecraftServer instance) {
        if (Config.INSTANCE.offlineMode.value()) {
            return false;
        }
        if (connection.getRemoteAddress() instanceof DialtoneAddress) {
            return true;
        }
        return instance.usesAuthentication();
    }

    @Redirect(
            method = "handleHello",
            at = @At(value = "INVOKE", target = "Ljava/security/PublicKey;getEncoded()[B", remap = false)
    )
    private byte[] e4all$skipPublicKeyOnDialtone(PublicKey instance) {
        if (connection.getRemoteAddress() instanceof DialtoneAddress) {
            return new byte[0];
        }
        return instance.getEncoded();
    }

    @Redirect(
            method = "handleKey",
            at = @At(value = "INVOKE", target = "Lnet/minecraft/network/protocol/login/ServerboundKeyPacket;getNonce(Ljava/security/PrivateKey;)[B")
    )
    private byte[] e4all$skipGetNonceForDialtone(ServerboundKeyPacket instance, PrivateKey privateKey) throws CryptException {
        if (connection.getRemoteAddress() instanceof DialtoneAddress) {
            return new byte[0];
        }
        return instance.getNonce(privateKey);
    }

    @Redirect(
            method = "handleKey",
            at = @At(value = "INVOKE", target = "Ljava/util/Arrays;equals([B[B)Z", remap = false)
    )
    private boolean e4all$skipNonceCheckForDialtone(byte[] lhs, byte[] rhs) {
        if (connection.getRemoteAddress() instanceof DialtoneAddress) {
            return true;
        }
        return Arrays.equals(lhs, rhs);
    }

    @Redirect(
            method = "handleKey",
            at = @At(value = "INVOKE", target = "Lnet/minecraft/network/protocol/login/ServerboundKeyPacket;getSecretKey(Ljava/security/PrivateKey;)Ljavax/crypto/SecretKey;")
    )
    private SecretKey e4all$skipGetSecretKeyForDialtone(ServerboundKeyPacket instance, PrivateKey privateKey) throws CryptException {
        if (connection.getRemoteAddress() instanceof DialtoneAddress) {
            return null;
        }
        return instance.getSecretKey(privateKey);
    }

    @Redirect(
            method = "handleKey",
            at = @At(value = "INVOKE", target = "Lnet/minecraft/util/Crypt;getCipher(ILjava/security/Key;)Ljavax/crypto/Cipher;")
    )
    private Cipher e4all$skipGetCipherForDialtone(int opMode, Key key) throws CryptException {
        if (connection.getRemoteAddress() instanceof DialtoneAddress) {
            return null;
        }
        return Crypt.getCipher(opMode, key);
    }

    @Redirect(
            method = "handleKey",
            at = @At(value = "INVOKE", target = "Lnet/minecraft/network/Connection;setEncryptionKey(Ljavax/crypto/Cipher;Ljavax/crypto/Cipher;)V")
    )
    private void e4all$skipSetEncryptionKeyForDialtone(Connection instance, Cipher decryptCipher, Cipher encryptCipher) {
        if (connection.getRemoteAddress() instanceof DialtoneAddress) {
            return;
        }
        if (decryptCipher != null && encryptCipher != null) {
            instance.setEncryptionKey(decryptCipher, encryptCipher);
        }
    }

    @Redirect(
            method = "handleKey",
            at = @At(value = "INVOKE", target = "Lnet/minecraft/util/Crypt;digestData(Ljava/lang/String;Ljava/security/PublicKey;Ljavax/crypto/SecretKey;)[B")
    )
    private byte[] e4all$exportKeyingMaterialDigest(String serverId, PublicKey publicKey, SecretKey secretKey) throws CryptException {
        if (connection.getRemoteAddress() instanceof DialtoneAddress) {
            return ((DialtoneConnectionExtensions) connection).e4mc$exportKeyingMaterial(
                    "EXPERIMENTAL mojang authentication".getBytes(StandardCharsets.UTF_8),
                    new byte[0],
                    20
            );
        }
        return Crypt.digestData(serverId, publicKey, secretKey);
    }
}
