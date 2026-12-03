package link.e4mc.mixin;

import io.netty.bootstrap.AbstractBootstrap;
import io.netty.bootstrap.ServerBootstrap;
import io.netty.channel.ChannelFuture;
import io.netty.channel.ChannelFutureListener;
import io.netty.channel.ChannelHandler;
import io.netty.channel.EventLoopGroup;
import io.netty.channel.ServerChannel;
import link.e4mc.Config;
import link.e4mc.E4mcClient;
import link.e4mc.QuiclimeSession;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.network.ServerConnectionListener;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.ModifyArg;
import org.spongepowered.asm.mixin.injection.Redirect;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;

@Mixin(ServerConnectionListener.class)
public abstract class ServerConnectionListenerMixin {
    @Shadow
    @Final
    private MinecraftServer server;

    @Shadow
    public abstract void startTcpServerListener(InetAddress address, int port) throws IOException;

    @Unique
    private static final ThreadLocal<Boolean> e4mc_retro$isAddingRelay = ThreadLocal.withInitial(() -> false);
    @Unique
    private ChannelHandler e4mc$childHandler;
    @Unique
    private EventLoopGroup e4mc$group;

    @Inject(method = "startTcpServerListener", at = @At("HEAD"))
    public void startTcpServerListener(InetAddress address, int port, CallbackInfo ci) throws IOException {
        E4mcClient.activeServer = this.server;
        if (!Config.INSTANCE.hostEnabled.value()) {
            return;
        }
        if (!e4mc_retro$isAddingRelay.get()) {
            e4mc_retro$isAddingRelay.set(true);
            try {
                this.startTcpServerListener(null, 0);
            } finally {
                e4mc_retro$isAddingRelay.set(false);
            }
        }
    }

    @ModifyArg(
            method = "startTcpServerListener",
            at = @At(value = "INVOKE", target = "Lio/netty/bootstrap/ServerBootstrap;childHandler(Lio/netty/channel/ChannelHandler;)Lio/netty/bootstrap/ServerBootstrap;", remap = false)
    )
    private ChannelHandler captureChildHandler(ChannelHandler childHandler) {
        if (e4mc_retro$isAddingRelay.get()) {
            e4mc$childHandler = childHandler;
        }
        return childHandler;
    }

    @ModifyArg(
            method = "startTcpServerListener",
            at = @At(value = "INVOKE", target = "Lio/netty/bootstrap/ServerBootstrap;group(Lio/netty/channel/EventLoopGroup;)Lio/netty/bootstrap/ServerBootstrap;", remap = false)
    )
    private EventLoopGroup captureGroup(EventLoopGroup group) {
        if (e4mc_retro$isAddingRelay.get()) {
            e4mc$group = group;
        }
        return group;
    }

    @Redirect(
            method = "startTcpServerListener",
            at = @At(value = "INVOKE", target = "Lio/netty/bootstrap/ServerBootstrap;localAddress(Ljava/net/InetAddress;I)Lio/netty/bootstrap/AbstractBootstrap;", remap = false)
    )
    private AbstractBootstrap<ServerBootstrap, ServerChannel> redirectAddress(ServerBootstrap instance, InetAddress address, int port) {
        return e4mc_retro$isAddingRelay.get() ? instance.localAddress("127.0.0.1", 0) : instance.localAddress(address, port);
    }

    @Redirect(
            method = "startTcpServerListener",
            at = @At(value = "INVOKE", target = "Lio/netty/bootstrap/ServerBootstrap;bind()Lio/netty/channel/ChannelFuture;", remap = false)
    )
    private ChannelFuture onBind(ServerBootstrap instance) {
        ChannelFuture future = instance.bind();
        if (e4mc_retro$isAddingRelay.get()) {
            final ChannelHandler childHandler = e4mc$childHandler;
            final EventLoopGroup group = e4mc$group;
            e4mc$childHandler = null;
            e4mc$group = null;
            future.addListener((ChannelFutureListener) f -> {
                if (f.isSuccess()) {
                    InetSocketAddress socketAddress = (InetSocketAddress) f.channel().localAddress();
                    E4mcClient.LOGGER.info("e4all local TCP relay listening on " + socketAddress);
                    E4mcClient.localRelayPort = socketAddress.getPort();

                    synchronized (E4mcClient.SESSION_LOCK) {
                        QuiclimeSession existing = E4mcClient.session;
                        if (existing != null && existing.ownsServer(server)
                                && (existing.state == QuiclimeSession.State.STARTING
                                || existing.state == QuiclimeSession.State.STARTED)) {
                            E4mcClient.LOGGER.info("e4all: session already active for this world, keeping it");
                            return;
                        }
                        if (existing != null) {
                            E4mcClient.session = null;
                            existing.stop();
                        }
                        QuiclimeSession session = new QuiclimeSession(childHandler, group, server);
                        E4mcClient.session = session;
                        session.startAsync();
                    }
                } else {
                    E4mcClient.LOGGER.error("Failed to bind e4all local relay", f.cause());
                }
            });
        }

        return future;
    }

    @Inject(method = "stop", at = @At("HEAD"))
    private void stop(CallbackInfo ci) {
        synchronized (E4mcClient.SESSION_LOCK) {
            QuiclimeSession session = E4mcClient.session;
            if (session != null && (session.ownerServer() == null || session.ownsServer(server))) {
                if (session.state != QuiclimeSession.State.STOPPED) {
                    session.stop();
                }
            }
        }
    }
}
