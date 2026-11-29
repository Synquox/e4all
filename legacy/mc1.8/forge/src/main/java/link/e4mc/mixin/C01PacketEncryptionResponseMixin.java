package link.e4mc.mixin;

import net.minecraft.network.login.client.C01PacketEncryptionResponse;
import net.minecraft.util.CryptManager;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Redirect;

import java.security.Key;

@Mixin(C01PacketEncryptionResponse.class)
public class C01PacketEncryptionResponseMixin {
    @Redirect(
            method = "<init>(Ljavax/crypto/SecretKey;Ljava/security/PublicKey;[B)V",
            at = @At(value = "INVOKE", target = "Lnet/minecraft/util/CryptManager;encryptData(Ljava/security/Key;[B)[B")
    )
    private byte[] e4all$skipEncryptWhenKeyNull(Key key, byte[] data) {
        if (key == null) {
            return new byte[0];
        }
        return CryptManager.encryptData(key, data);
    }
}
