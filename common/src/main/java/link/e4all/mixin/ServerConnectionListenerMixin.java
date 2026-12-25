package link.e4all.mixin;

import io.netty.channel.ChannelHandler;
import io.netty.channel.EventLoopGroup;
import link.e4all.Config;
import link.e4all.E4allClient;
import link.e4all.SessionManager;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.network.ServerConnectionListener;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.ModifyArg;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import java.net.InetAddress;

@Mixin(ServerConnectionListener.class)
public abstract class ServerConnectionListenerMixin {
    @Unique
    private ChannelHandler e4mc$childHandler;
    @Unique
    private EventLoopGroup e4mc$group;

    @ModifyArg(method = "startTcpServerListener", at = @At(value = "INVOKE", target = "Lio/netty/bootstrap/ServerBootstrap;childHandler(Lio/netty/channel/ChannelHandler;)Lio/netty/bootstrap/ServerBootstrap;", remap = false), require = 0)
    private ChannelHandler interceptHandler(ChannelHandler childHandler) {
        e4mc$childHandler = childHandler;
        return childHandler;
    }

    @ModifyArg(method = "startTcpServerListener", at = @At(value = "INVOKE", target = "Lio/netty/bootstrap/ServerBootstrap;group(Lio/netty/channel/EventLoopGroup;)Lio/netty/bootstrap/ServerBootstrap;", remap = false), require = 0)
    private EventLoopGroup interceptGroup(EventLoopGroup group) {
        e4mc$group = group;
        return group;
    }

    @Inject(method = "startTcpServerListener", at = @At(value = "TAIL"), require = 0)
    private void interceptGroup(InetAddress inetAddress, int i, CallbackInfo ci) {
        ChannelHandler childHandler = e4mc$childHandler;
        EventLoopGroup group = e4mc$group;
        e4mc$childHandler = null;
        e4mc$group = null;

        boolean realE4mcInstalled = false;
        try {
            Class.forName("link.e4mc.Agnos", false, this.getClass().getClassLoader());
            realE4mcInstalled = true;
        } catch (ClassNotFoundException ignored) {}

        if (realE4mcInstalled) {
            link.e4all.E4allClient.LOGGER.info("e4all: Real e4mc mod detected! Skipping e4all tunnel creation. e4all will function strictly as an Offline Mode addon.");
            return;
        }

        java.util.concurrent.CompletableFuture<?> prep = link.e4all.natives.BundledNatives.preparation();
        if (prep != null && !prep.isDone()) {
            try {
                prep.get(20, java.util.concurrent.TimeUnit.SECONDS);
            } catch (Throwable ignored) {}
        }

        if (!link.e4all.natives.BundledNatives.isLoaded()) {
            if (link.e4all.AndroidDetector.isAndroid()) {
                link.e4all.E4allClient.LOGGER.warn("e4all: Android detected but no bundled Bionic iroh native is available, direct P2P hosting disabled. Detection: {} (error: {})",
                        link.e4all.AndroidDetector.detect().reason(),
                        link.e4all.natives.BundledNatives.lastError());
                if (link.e4all.Agnos.isClient()) {
                    link.e4all.AndroidNatives.reportUnavailable();
                }
            } else {
                link.e4all.E4allClient.LOGGER.warn("e4all: bundled desktop iroh native is unavailable, direct P2P hosting disabled: {}",
                        link.e4all.natives.BundledNatives.lastError());
                if (link.e4all.Agnos.isClient()) {
                    link.e4all.natives.BundledNatives.notifyUnavailable();
                }
            }
            return;
        }

        if (!Config.INSTANCE.hostEnabled.value()) {
            return;
        }

        MinecraftServer server = ((ServerConnectionListener) (Object) this).getServer();
        SessionManager.startForServer(childHandler, group, server, i);
    }

    @Inject(method = "stop", at = @At(value = "HEAD"), require = 0)
    private void interceptStop(CallbackInfo ci) {
        MinecraftServer server = ((ServerConnectionListener) (Object) this).getServer();
        SessionManager.stopIfOwns(
                server,
                "e4all: world listener stopping, tearing down the relay session",
                "e4all: listener of another world stopped, keeping the active relay session"
        );
    }
}
