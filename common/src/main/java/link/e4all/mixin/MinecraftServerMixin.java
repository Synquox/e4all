package link.e4all.mixin;

import link.e4all.Config;
import link.e4all.E4allClient;
import link.e4all.ServerStartupTracker;
import link.e4all.SessionManager;
import net.minecraft.server.MinecraftServer;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

import java.util.function.BooleanSupplier;

@Mixin(MinecraftServer.class)
public class MinecraftServerMixin {

    // first tick means startup finished, see ServerStartupTracker
    @Inject(method = {"tickServer", "m_5703_"}, at = @At("HEAD"), require = 0)
    private void e4all$observeTick(BooleanSupplier haveTime, CallbackInfo ci) {
        ServerStartupTracker.observeTick((MinecraftServer) (Object) this);
    }

    @Inject(method = {"stopServer", "m_7570_"}, at = @At("HEAD"), require = 0)
    private void e4all$onServerStopping(CallbackInfo ci) {
        MinecraftServer self = (MinecraftServer) (Object) this;
        ServerStartupTracker.onServerStopping(self);
        try {
            SessionManager.stopIfOwns(
                    self,
                    "e4all: world stopping, tearing down the relay session for this world",
                    "e4all: world stopping, keeping the relay session of another world alive"
            );
        } catch (Throwable t) {
            E4allClient.LOGGER.warn("e4all: could not tear down the relay session on world stop", t);
        }
    }

    @Inject(method = {"enforceSecureProfile", "m_214005_", "method_43500"}, at = @At("HEAD"), cancellable = true, require = 0)
    private void e4all$enforceSecureProfile(CallbackInfoReturnable<Boolean> cir) {
        if (Config.INSTANCE.offlineMode.value()) {
            cir.setReturnValue(false);
        }
    }

    @Inject(method = {"usesAuthentication", "m_129797_", "method_3828"}, at = @At("HEAD"), cancellable = true, require = 0)
    private void e4all$usesAuthentication(CallbackInfoReturnable<Boolean> cir) {
        if (Config.INSTANCE.offlineMode.value()) {
            cir.setReturnValue(false);
        }
    }

    @Inject(method = {"setUsingWhitelist", "method_73589", "m_417823_"}, at = @At("TAIL"), require = 0)
    private void e4all$persistWhitelistState(boolean enabled, CallbackInfo ci) {
        MinecraftServer self = (MinecraftServer) (Object) this;
        if (!self.isDedicatedServer() && Config.INSTANCE.restoreDedicatedCommands.value()) {
            if (Config.INSTANCE.useWhiteList.value() != enabled) {
                Config.INSTANCE.useWhiteList.setValue(enabled, true);
            }
        }
    }
}

