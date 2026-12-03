package link.e4mc.mixin;

import com.mojang.authlib.GameProfile;
import link.e4all.voice.HostVoiceNegotiator;
import link.e4mc.Config;
import link.e4mc.E4mcClient;
import net.minecraft.network.chat.Component;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.players.PlayerList;
import net.minecraft.server.players.UserBanList;
import net.minecraft.server.players.UserWhiteList;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

import java.io.IOException;
import java.net.SocketAddress;

@Mixin(PlayerList.class)
public abstract class PlayerListMixin {
    @Shadow public abstract void setUsingWhiteList(boolean bl);

    @Shadow public abstract UserBanList getBans();

    @Shadow public abstract UserWhiteList getWhiteList();

    @Shadow public abstract MinecraftServer getServer();

    @Inject(method = "<init>", at = @At("RETURN"))
    void injectListLoads(CallbackInfo ci) {
        E4mcClient.activeServer = this.getServer();
        if (Config.INSTANCE.restoreDedicatedCommands.value()) {
            setUsingWhiteList(Config.INSTANCE.useWhiteList.value());
            try {
                this.getBans().load();
            } catch (IOException e) {
                E4mcClient.LOGGER.warn("Failed to load user banlist: ", e);
            }
            try {
                this.getWhiteList().load();
            } catch (IOException e) {
                E4mcClient.LOGGER.warn("Failed to load whitelist: ", e);
            }
        }
    }

    @Inject(method = "setUsingWhiteList", at = @At("TAIL"))
    public void injectSetUsingWhiteList(boolean bl, CallbackInfo ci) {
        Config.INSTANCE.useWhiteList.setValue(bl);
    }

    @Inject(method = "canPlayerLogin", at = @At("HEAD"), cancellable = true)
    public void allowOwnerLogin(SocketAddress socketAddress, GameProfile gameProfile, CallbackInfoReturnable<Component> cir) {
        if (this.getServer().isSingleplayerOwner(gameProfile)) {
            cir.setReturnValue(null);
        }
    }

    @Inject(method = "remove", at = @At("HEAD"))
    public void e4all$clearVoiceNegotiationOnLeave(ServerPlayer player, CallbackInfo ci) {
        if (player != null) {
            HostVoiceNegotiator.INSTANCE.clearPlayer(player.getUUID());
        }
    }
}
