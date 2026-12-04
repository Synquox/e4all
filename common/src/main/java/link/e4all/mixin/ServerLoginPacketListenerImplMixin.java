package link.e4all.mixin;

import com.mojang.authlib.GameProfile;
import link.e4all.Config;
import link.e4all.DialtoneConnectionExtensions;
import link.e4all.Mirror;
import link.e4all.UuidFixer;
import link.e4all.dialtone.DialtoneAddress;
import net.minecraft.network.Connection;
import net.minecraft.network.chat.Component;
import net.minecraft.network.protocol.login.ServerboundHelloPacket;
import net.minecraft.network.protocol.login.ServerboundKeyPacket;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.network.ServerLoginPacketListenerImpl;
import net.minecraft.util.Crypt;
import net.minecraft.util.CryptException;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.ModifyArg;
import org.spongepowered.asm.mixin.injection.Redirect;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import javax.crypto.Cipher;
import javax.crypto.SecretKey;
import java.nio.charset.StandardCharsets;
import java.security.Key;
import java.security.PrivateKey;
import java.security.PublicKey;
import java.util.Arrays;
import java.util.UUID;

@Mixin(ServerLoginPacketListenerImpl.class)
public class ServerLoginPacketListenerImplMixin {
    @Shadow @Final
    Connection connection;
    @Shadow @Final
    MinecraftServer server;

    @Inject(method = "handleHello", at = @At("HEAD"), cancellable = true, require = 0)
    private void e4all$preventHostImpersonation(ServerboundHelloPacket packet, CallbackInfo ci) {
        if (!Config.INSTANCE.offlineMode.value() || connection.isMemoryConnection()) {
            return;
        }
        String username = Mirror.getHelloPacketUsername(packet);
        if (username != null && Mirror.isSingleplayerOwnerName(server, username)) {
            ((ServerLoginPacketListenerImpl) (Object) this)
                    .disconnect(Mirror.translatable("text.e4all_minecraft.error.hostImpersonation"));
            ci.cancel();
        }
    }

    @WrapOperation(
            method = "handleHello",
            at = @At(value = "INVOKE", target = "Lnet/minecraft/server/network/ServerLoginPacketListenerImpl;startClientVerification(Lcom/mojang/authlib/GameProfile;)V"),
            require = 0
    )
    private void e4all$resolveOfflineUuidOnStartVerification(
            ServerLoginPacketListenerImpl instance, GameProfile profile, Operation<Void> original) {
        if (!Config.INSTANCE.offlineMode.value()
                || !Config.INSTANCE.uuidFixer.value()
                || connection.isMemoryConnection()) {
            original.call(instance, profile);
            return;
        }
        String username = Mirror.getProfileName(profile);
        if (username == null || username.isEmpty()) {
            original.call(instance, profile);
            return;
        }
        if (Mirror.isSingleplayerOwnerName(server, username)) {
            instance.disconnect(Mirror.translatable("text.e4all_minecraft.error.hostImpersonation"));
            return;
        }
        UUID cached = UuidFixer.getCachedSync(username);
        if (cached != null) {
            if (Mirror.isSingleplayerOwnerUuid(server, cached)) {
                instance.disconnect(Mirror.translatable("text.e4all_minecraft.error.hostImpersonation"));
                return;
            }
            original.call(instance, new GameProfile(cached, username));
            return;
        }
        if (!Mirror.setLoginStateByName(instance, "AUTHENTICATING")) {
            original.call(instance, profile);
            return;
        }
        UuidFixer.resolveAsync(username).whenComplete((uuid, err) -> {
            UUID resolved = uuid != null ? uuid : UuidFixer.offlineUuid(username);
            server.execute(() -> {
                if (!connection.isConnected()) {
                    return;
                }
                if (Mirror.isSingleplayerOwnerUuid(server, resolved)) {
                    instance.disconnect(Mirror.translatable("text.e4all_minecraft.error.hostImpersonation"));
                    return;
                }
                original.call(instance, new GameProfile(resolved, username));
            });
        });
    }

    @Inject(method = "handleHello", at = @At("TAIL"), require = 0)
    private void e4all$resolveOfflineUuidLegacyTail(CallbackInfo ci) {
        Mirror.resolveLegacyModernLoginTail(
                this,
                server,
                connection,
                reason -> ((ServerLoginPacketListenerImpl) (Object) this).disconnect(reason)
        );
    }

    @Redirect(method = "handleHello", at = @At(value = "INVOKE", target = "Lnet/minecraft/server/MinecraftServer;usesAuthentication()Z"), require = 0)
    private boolean e4all$redirectUsesAuthentication(net.minecraft.server.MinecraftServer instance) {
        if (link.e4all.Config.INSTANCE.offlineMode.value()) {
            return false;
        }
        if (connection.getRemoteAddress() instanceof DialtoneAddress) {
            return true;
        }
        return instance.usesAuthentication();
    }


    @ModifyArg(method = "handleHello", at = @At(value = "INVOKE", target = "Lnet/minecraft/network/protocol/login/ClientboundHelloPacket;<init>(Ljava/lang/String;[B[BZ)V"), index = 3, require = 0)
    private boolean e4all$modifyNeedsAuthentication(boolean needsAuth) {
        if (link.e4all.Config.INSTANCE.offlineMode.value()) {
            return false;
        }
        if (connection.getRemoteAddress() instanceof DialtoneAddress) {
            return true;
        }
        return needsAuth;
    }

    @Redirect(method = "handleHello", at = @At(value = "INVOKE", target = "Ljava/security/PublicKey;getEncoded()[B"), require = 0)
    private byte[] killDoubleEncryption(PublicKey instance) {
        if (connection.getRemoteAddress() instanceof DialtoneAddress) {
            return new byte[0];
        }
        return instance.getEncoded();
    }

    @Redirect(method = "handleKey", at = @At(value = "INVOKE", target = "Lnet/minecraft/network/protocol/login/ServerboundKeyPacket;isChallengeValid([BLjava/security/PrivateKey;)Z"), require = 0)
    private boolean isChallengeValid(ServerboundKeyPacket instance, byte[] bs, PrivateKey privateKey) {
        if (connection.getRemoteAddress() instanceof DialtoneAddress) {
            return true;
        }
        return instance.isChallengeValid(bs, privateKey);
    }

    @Redirect(method = "handleKey", at = @At(value = "INVOKE", target = "Ljava/util/Arrays;equals([B[B)Z"), require = 0)
    private boolean isNonceEqual(byte[] lhs, byte[] rhs) {
        if (connection.getRemoteAddress() instanceof DialtoneAddress) {
            return true;
        }
        return Arrays.equals(lhs, rhs);
    }

    @Redirect(method = "handleKey", at = @At(value = "INVOKE", target = "Lnet/minecraft/network/protocol/login/ServerboundKeyPacket;getSecretKey(Ljava/security/PrivateKey;)Ljavax/crypto/SecretKey;"), require = 0)
    private SecretKey getSecretKey(ServerboundKeyPacket instance, PrivateKey privateKey) throws CryptException {
        if (connection.getRemoteAddress() instanceof DialtoneAddress) {
            return null;
        }
        return instance.getSecretKey(privateKey);
    }

    @WrapOperation(method = "handleKey", at = @At(value = "INVOKE", target = "Lnet/minecraft/util/Crypt;getCipher(ILjava/security/Key;)Ljavax/crypto/Cipher;"), require = 0)
    private Cipher getCipher(int i, Key key, Operation<Cipher> original) throws CryptException {
        if (connection.getRemoteAddress() instanceof DialtoneAddress) {
            return null;
        }
        return original.call(i, key);
    }

    @WrapOperation(method = "handleKey", at = @At(value = "INVOKE", target = "Lnet/minecraft/network/Connection;setEncryptionKey(Ljavax/crypto/Cipher;Ljavax/crypto/Cipher;)V"), require = 0)
    private void e4all$setEncryptionKey(Connection instance, Cipher decrypt, Cipher encrypt, Operation<Void> original) {
        if (connection.getRemoteAddress() instanceof DialtoneAddress) {
            return;
        }
        if (decrypt != null && encrypt != null) {
            original.call(instance, decrypt, encrypt);
        }
    }

    @Redirect(method = "handleKey", at = @At(value = "INVOKE", target = "Lnet/minecraft/util/Crypt;digestData(Ljava/lang/String;Ljava/security/PublicKey;Ljavax/crypto/SecretKey;)[B"), require = 0)
    private byte[] digestData(String string, PublicKey publicKey, SecretKey secretKey) throws CryptException {
        if (connection.getRemoteAddress() instanceof DialtoneAddress) {
            return ((DialtoneConnectionExtensions) connection).e4mc$exportKeyingMaterial("EXPERIMENTAL mojang authentication".getBytes(StandardCharsets.UTF_8), new byte[0], 20);
        }
        return Crypt.digestData(string, publicKey, secretKey);
    }
}

