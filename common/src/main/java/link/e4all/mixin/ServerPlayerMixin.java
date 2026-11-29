package link.e4all.mixin;

import link.e4all.Mirror;
import net.minecraft.server.level.ServerPlayer;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

@Mixin(ServerPlayer.class)
public class ServerPlayerMixin {
    @Inject(
            method = {"permissions", "method_75004", "m_441099_"},
            at = @At("RETURN"),
            cancellable = true,
            require = 0
    )
    private void e4all$grantOwnerRestoredCommandPermission(CallbackInfoReturnable<Object> cir) {
        Object original = cir.getReturnValue();
        Object wrapped = Mirror.wrapOwnerPermissionSet((ServerPlayer) (Object) this, original);
        if (wrapped != original) {
            cir.setReturnValue(wrapped);
        }
    }
}
