package link.e4mc.mixin;

import io.netty.bootstrap.Bootstrap;
import io.netty.channel.Channel;
import io.netty.channel.ChannelFuture;
import io.netty.channel.ChannelHandler;
import io.netty.channel.EventLoopGroup;
import io.netty.channel.SimpleChannelInboundHandler;
import io.netty.util.concurrent.Future;
import io.netty.util.concurrent.GenericFutureListener;
import link.e4all.DialtoneConnectionExtensions;
import link.e4all.dialtone.DialtoneAddress;
import link.e4all.dialtone.DialtoneAmbientSession;
import link.e4all.dialtone.DialtoneChannel;
import link.e4all.dialtone.DialtoneConnectHelper;
import link.e4all.dialtone.DialtoneTicketResolver;
import link.e4all.natives.DesktopNatives;
import link.e4all.voice.Mc116VoiceBridge;
import link.e4all.voice.VoiceBridge;
import link.e4mc.E4mcClient;
import net.minecraft.network.Connection;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.TextComponent;
import net.minecraft.network.protocol.Packet;
import net.minecraft.network.protocol.PacketFlow;
import net.minecraft.network.protocol.login.ClientboundLoginCompressionPacket;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.ModifyArg;
import org.spongepowered.asm.mixin.injection.Redirect;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

import javax.crypto.Cipher;
import java.net.InetAddress;
import java.net.InetSocketAddress;

@Mixin(Connection.class)
public abstract class ConnectionMixin extends SimpleChannelInboundHandler<Packet<?>> implements DialtoneConnectionExtensions {
    @Shadow
    private Channel channel;

    @Unique
    private volatile boolean e4all$allowReattach = false;

    @Unique
    private static final ThreadLocal<DialtoneTicketResolver.PendingTarget> e4mc$pendingTarget = new ThreadLocal<DialtoneTicketResolver.PendingTarget>();
    @Unique
    private static final ThreadLocal<Connection> e4mc$connectingConnection = new ThreadLocal<Connection>();
    @Unique
    private static final ThreadLocal<Class<?>> e4mc$originalChannelClass = new ThreadLocal<Class<?>>();
    @Unique
    private static final ThreadLocal<EventLoopGroup> e4mc$originalGroup = new ThreadLocal<EventLoopGroup>();
    @Unique
    private static final ThreadLocal<ChannelHandler> e4mc$originalHandler = new ThreadLocal<ChannelHandler>();

    @Override
    public byte[] e4mc$exportKeyingMaterial(byte[] label, byte[] context, int length) {
        if (channel instanceof DialtoneChannel) {
            return ((DialtoneChannel) channel).exportKeyingMaterial(label, context, length);
        }
        return null;
    }

    @Override
    public String e4mc$connInfo() {
        if (channel instanceof DialtoneChannel) {
            return ((DialtoneChannel) channel).debugInfo();
        }
        return channel == null ? "no channel" : channel.getClass().getCanonicalName();
    }

    @Override
    public void e4all$setAllowReattach(boolean allow) {
        this.e4all$allowReattach = allow;
    }

    @Override
    public boolean isSharable() {
        return e4all$allowReattach || super.isSharable();
    }

    @Inject(method = "connectToServer", at = @At("HEAD"))
    private static void e4all$capturePendingTarget(InetAddress address, int port, boolean useNativeTransport, CallbackInfoReturnable<Connection> cir) {
        DialtoneTicketResolver.PendingTarget target = DialtoneTicketResolver.consumePendingTarget();
        e4mc$pendingTarget.set(target);
        VoiceBridge.setPendingDialtoneTicket(target != null ? target.ticket : null);
    }

    @Inject(method = "<init>", at = @At("RETURN"))
    private void e4all$captureConnectionInstance(PacketFlow receiving, CallbackInfo ci) {
        if (e4mc$pendingTarget.get() != null) {
            e4mc$connectingConnection.set((Connection) (Object) this);
        }
    }

    @SuppressWarnings("unchecked")
    @ModifyArg(
            method = "connectToServer",
            at = @At(value = "INVOKE", target = "Lio/netty/bootstrap/Bootstrap;channel(Ljava/lang/Class;)Lio/netty/bootstrap/AbstractBootstrap;", remap = false)
    )
    private static Class hijackChannel(Class clazz) {
        if (e4mc$pendingTarget.get() != null) {
            e4mc$originalChannelClass.set(clazz);
            return DialtoneChannel.class;
        }
        return clazz;
    }

    @ModifyArg(
            method = "connectToServer",
            at = @At(value = "INVOKE", target = "Lio/netty/bootstrap/Bootstrap;handler(Lio/netty/channel/ChannelHandler;)Lio/netty/bootstrap/AbstractBootstrap;", remap = false)
    )
    private static ChannelHandler captureOriginalHandler(ChannelHandler handler) {
        if (e4mc$pendingTarget.get() != null) {
            e4mc$originalHandler.set(handler);
        }
        return handler;
    }

    @ModifyArg(
            method = "connectToServer",
            at = @At(value = "INVOKE", target = "Lio/netty/bootstrap/Bootstrap;group(Lio/netty/channel/EventLoopGroup;)Lio/netty/bootstrap/AbstractBootstrap;", remap = false)
    )
    private static EventLoopGroup hijackGroup(EventLoopGroup group) {
        if (e4mc$pendingTarget.get() != null) {
            e4mc$originalGroup.set(group);
            return DialtoneAmbientSession.INSTANCE.group;
        }
        return group;
    }

    @SuppressWarnings("unchecked")
    @Redirect(
            method = "connectToServer",
            at = @At(value = "INVOKE", target = "Lio/netty/bootstrap/Bootstrap;connect(Ljava/net/InetAddress;I)Lio/netty/channel/ChannelFuture;", remap = false)
    )
    private static ChannelFuture hijackConnect(Bootstrap instance, InetAddress inetHost, int inetPort) {
        DialtoneTicketResolver.PendingTarget pending = e4mc$pendingTarget.get();
        if (pending == null) {
            return instance.connect(inetHost, inetPort);
        }

        Class<? extends Channel> originalChannelClass = (Class<? extends Channel>) e4mc$originalChannelClass.get();
        EventLoopGroup originalGroup = e4mc$originalGroup.get();
        ChannelHandler originalHandler = e4mc$originalHandler.get();
        Connection conn = e4mc$connectingConnection.get();
        e4mc$pendingTarget.remove();
        e4mc$originalChannelClass.remove();
        e4mc$originalGroup.remove();
        e4mc$originalHandler.remove();
        e4mc$connectingConnection.remove();

        if (!DesktopNatives.ensureIrohLoaded()) {
            String err = DesktopNatives.lastError();
            E4mcClient.LOGGER.warn("e4all: P2P native failed to load during join: {}", err);
            E4mcClient.sendClientMessage(new TextComponent(
                    "\u00A7c[e4all]\u00A7r P2P native library could not be loaded (" + err + ")."));
            if (pending.hasRelayFallback && originalChannelClass != null && originalGroup != null && originalHandler != null) {
                return new Bootstrap()
                        .group(originalGroup)
                        .channel(originalChannelClass)
                        .handler(originalHandler)
                        .connect(new InetSocketAddress(inetHost, inetPort));
            }
            Channel ch = instance.register().channel();
            return ch.newFailedFuture(
                    new UnsupportedOperationException("e4all P2P native library failed to load: " + err));
        }

        E4mcClient.LOGGER.info("e4all: Dialtone ticket found; attempting Direct First game connection");
        if (!pending.hasRelayFallback) {
            return DialtoneConnectHelper.connectDirectFirst(instance, pending, link.e4mc.Config.INSTANCE.toP2PConfig());
        }

        ChannelFuture directFuture = instance.connect(new DialtoneAddress(pending.ticket));
        return DialtoneConnectHelper.withRelayFallback(
                directFuture,
                new InetSocketAddress(inetHost, inetPort),
                originalChannelClass,
                originalGroup,
                originalHandler,
                conn,
                () -> E4mcClient.sendClientMessage(new TextComponent(
                        "\u00A76[e4all]\u00A7r Direct connection unavailable - joining through the relay instead."))
        );
    }

    @Inject(method = "connectToServer", at = @At("RETURN"))
    private static void e4all$cleanupConnectLocals(InetAddress address, int port, boolean useNativeTransport, CallbackInfoReturnable<Connection> cir) {
        e4mc$pendingTarget.remove();
        e4mc$originalChannelClass.remove();
        e4mc$originalGroup.remove();
        e4mc$originalHandler.remove();
        e4mc$connectingConnection.remove();
    }

    @Inject(method = "setEncryptionKey", at = @At("HEAD"), cancellable = true)
    private void e4all$killDoubleEncryption(Cipher decryptCipher, Cipher encryptCipher, CallbackInfo ci) {
        if (channel instanceof DialtoneChannel) {
            ci.cancel();
        }
    }

    @Inject(method = "setupCompression", at = @At("HEAD"), cancellable = true)
    private void e4all$disableDialtoneCompression(int threshold, CallbackInfo ci) {
        if (channel instanceof DialtoneChannel) {
            E4mcClient.LOGGER.info("e4all: disabled Minecraft compression for Dialtone connection");
            ci.cancel();
        }
    }

    @Inject(method = "send", at = @At("HEAD"), cancellable = true)
    private void e4all$suppressDialtoneCompressionPacket(
            Packet<?> packet,
            GenericFutureListener<? extends Future<? super Void>> listener,
            CallbackInfo ci) {
        if (channel instanceof DialtoneChannel && packet instanceof ClientboundLoginCompressionPacket) {
            E4mcClient.LOGGER.info("e4all: suppressed login compression packet for Dialtone connection");
            ci.cancel();
        }
    }

    @Inject(method = "disconnect", at = @At("HEAD"))
    private void e4all$cleanupVoiceOnDisconnect(Component reason, CallbackInfo ci) {
        try {
            Mc116VoiceBridge.onClientDisconnect(this);
        } catch (Throwable t) {
            E4mcClient.LOGGER.debug(t, "e4all voice: client voice cleanup failed");
        }
    }

    @Redirect(
            method = "exceptionCaught",
            at = @At(value = "INVOKE", target = "Lnet/minecraft/network/Connection;disconnect(Lnet/minecraft/network/chat/Component;)V")
    )
    private void e4all$friendlyIoDisconnectReason(Connection instance, Component reason) {
        if (reason != null) {
            String text = reason.getString();
            if (text.contains("SocketException") || text.contains("IOException")
                    || text.contains("NativeException") || text.contains("CompletionException")) {
                String detail = text.substring(text.lastIndexOf(':') + 1).trim();
                if (detail.isEmpty() || detail.equals(text)) {
                    detail = text;
                }
                E4mcClient.LOGGER.warn("e4all: replaced raw IO disconnect reason '{}' with a friendly message", text);
                instance.disconnect(new TextComponent("e4all: Connection lost (" + detail + ")."));
                return;
            }
        }
        instance.disconnect(reason);
    }
}
