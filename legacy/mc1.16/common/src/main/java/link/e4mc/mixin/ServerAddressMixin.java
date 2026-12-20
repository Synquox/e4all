package link.e4mc.mixin;

import com.mojang.datafixers.util.Pair;
import link.e4all.dialtone.DialtoneTicketResolver;
import net.minecraft.client.multiplayer.ServerAddress;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.Redirect;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

@Mixin(ServerAddress.class)
public abstract class ServerAddressMixin {
    @Shadow
    @Final
    private String host;

    @Shadow
    private static Pair<String, Integer> lookupSrv(String host) {
        throw new AssertionError();
    }

    @Redirect(
            method = "parseString",
            at = @At(value = "INVOKE", target = "Lnet/minecraft/client/multiplayer/ServerAddress;lookupSrv(Ljava/lang/String;)Lcom/mojang/datafixers/util/Pair;")
    )
    private static Pair<String, Integer> e4all$skipSrvForTickets(String host) {
        if (DialtoneTicketResolver.isDirectTicketOrShortCode(host)) {
            return Pair.of(host, 25565);
        }
        return lookupSrv(host);
    }

    @Inject(method = "getHost", at = @At("HEAD"), cancellable = true)
    private void e4all$skipIdnForDialtoneTickets(CallbackInfoReturnable<String> cir) {
        if (host != null && host.startsWith("v1_")) {
            cir.setReturnValue(host);
        }
    }
}
