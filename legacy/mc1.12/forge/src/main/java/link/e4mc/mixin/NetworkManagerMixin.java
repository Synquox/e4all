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
import link.e4all.dialtone.DialtoneAmbientSession;
import link.e4all.dialtone.DialtoneChannel;
import link.e4all.dialtone.DialtoneTicketResolver;
import link.e4all.voice.Mc112VoiceBridge;
import link.e4all.voice.VoiceBridge;
import link.e4mc.E4mcClient;
import link.e4mc.dialtone.DialtoneMixinHelper;
import net.minecraft.network.EnumPacketDirection;
import net.minecraft.network.NetworkManager;
import net.minecraft.network.Packet;
import net.minecraft.network.login.server.SPacketEnableCompression;
import net.minecraft.util.text.ITextComponent;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.ModifyArg;
import org.spongepowered.asm.mixin.injection.Redirect;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

import javax.crypto.SecretKey;
import java.net.InetAddress;

@Mixin(NetworkManager.class)
public abstract class NetworkManagerMixin extends SimpleChannelInboundHandler<Packet<?>> implements DialtoneConnectionExtensions {
    @Shadow
    private Channel channel;

    @Unique
    private volatile boolean e4all$allowReattach = false;

    @Unique
    private static final ThreadLocal<DialtoneTicketResolver.PendingTarget> e4mc$pendingTarget = new ThreadLocal<DialtoneTicketResolver.PendingTarget>();
    @Unique
    private static final ThreadLocal<NetworkManager> e4mc$connectingConnection = new ThreadLocal<NetworkManager>();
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

    @Inject(method = "createNetworkManagerAndConnect", at = @At("HEAD"))
    private static void e4all$capturePendingTarget(InetAddress address, int port, boolean useNativeTransport, CallbackInfoReturnable<NetworkManager> cir) {
        DialtoneTicketResolver.PendingTarget target = DialtoneTicketResolver.consumePendingTarget();
        e4mc$pendingTarget.set(target);
        VoiceBridge.setPendingDialtoneTicket(target != null ? target.ticket : null);
    }

    @Inject(method = "<init>", at = @At("RETURN"))
    private void e4all$captureConnectionInstance(EnumPacketDirection packetDirection, CallbackInfo ci) {
        if (e4mc$pendingTarget.get() != null) {
            e4mc$connectingConnection.set((NetworkManager) (Object) this);
        }
    }

    @SuppressWarnings("rawtypes")
    @ModifyArg(
            method = "createNetworkManagerAndConnect",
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
            method = "createNetworkManagerAndConnect",
            at = @At(value = "INVOKE", target = "Lio/netty/bootstrap/Bootstrap;handler(Lio/netty/channel/ChannelHandler;)Lio/netty/bootstrap/AbstractBootstrap;", remap = false)
    )
    private static ChannelHandler captureOriginalHandler(ChannelHandler handler) {
        if (e4mc$pendingTarget.get() != null) {
            e4mc$originalHandler.set(handler);
        }
        return handler;
    }

    @ModifyArg(
            method = "createNetworkManagerAndConnect",
            at = @At(value = "INVOKE", target = "Lio/netty/bootstrap/Bootstrap;group(Lio/netty/channel/EventLoopGroup;)Lio/netty/bootstrap/AbstractBootstrap;", remap = false)
    )
    private static EventLoopGroup hijackGroup(EventLoopGroup group) {
        if (e4mc$pendingTarget.get() != null) {
            e4mc$originalGroup.set(group);
            return DialtoneAmbientSession.INSTANCE.group;
        }
        return group;
    }

    @Redirect(
            method = "createNetworkManagerAndConnect",
            at = @At(value = "INVOKE", target = "Lio/netty/bootstrap/Bootstrap;connect(Ljava/net/InetAddress;I)Lio/netty/channel/ChannelFuture;", remap = false)
    )
    private static ChannelFuture hijackConnect(Bootstrap instance, InetAddress inetHost, int inetPort) {
        DialtoneTicketResolver.PendingTarget pending = e4mc$pendingTarget.get();
        if (pending == null) {
            return instance.connect(inetHost, inetPort);
        }

        Class<?> originalChannelClass = e4mc$originalChannelClass.get();
        EventLoopGroup originalGroup = e4mc$originalGroup.get();
        ChannelHandler originalHandler = e4mc$originalHandler.get();
        NetworkManager conn = e4mc$connectingConnection.get();
        e4mc$clearConnectLocals();

        return DialtoneMixinHelper.handleHijackedConnect(
                pending, instance, inetHost, inetPort, originalChannelClass, originalGroup, originalHandler, conn);
    }

    @Inject(method = "createNetworkManagerAndConnect", at = @At("RETURN"))
    private static void e4all$cleanupConnectLocals(InetAddress address, int port, boolean useNativeTransport, CallbackInfoReturnable<NetworkManager> cir) {
        e4mc$clearConnectLocals();
    }

    @Unique
    private static void e4mc$clearConnectLocals() {
        e4mc$pendingTarget.remove();
        e4mc$originalChannelClass.remove();
        e4mc$originalGroup.remove();
        e4mc$originalHandler.remove();
        e4mc$connectingConnection.remove();
    }

    @Inject(method = "enableEncryption", at = @At("HEAD"), cancellable = true)
    private void e4all$killDoubleEncryption(SecretKey key, CallbackInfo ci) {
        if (channel instanceof DialtoneChannel) {
            ci.cancel();
        }
    }

    @Inject(method = "setCompressionThreshold", at = @At("HEAD"), cancellable = true)
    private void e4all$disableDialtoneCompression(int threshold, CallbackInfo ci) {
        if (channel instanceof DialtoneChannel) {
            E4mcClient.LOGGER.info("e4all: disabled Minecraft compression for Dialtone connection");
            ci.cancel();
        }
    }

    @Inject(method = "sendPacket(Lnet/minecraft/network/Packet;)V", at = @At("HEAD"), cancellable = true)
    private void e4all$suppressDialtoneCompressionPacketSimple(Packet<?> packet, CallbackInfo ci) {
        if (channel instanceof DialtoneChannel && packet instanceof SPacketEnableCompression) {
            E4mcClient.LOGGER.info("e4all: suppressed login compression packet for Dialtone connection");
            ci.cancel();
        }
    }

    @Inject(method = "sendPacket(Lnet/minecraft/network/Packet;Lio/netty/util/concurrent/GenericFutureListener;[Lio/netty/util/concurrent/GenericFutureListener;)V", at = @At("HEAD"), cancellable = true)
    private void e4all$suppressDialtoneCompressionPacket(
            Packet<?> packet,
            GenericFutureListener<? extends Future<? super Void>> listener,
            GenericFutureListener<? extends Future<? super Void>>[] listeners,
            CallbackInfo ci) {
        if (channel instanceof DialtoneChannel && packet instanceof SPacketEnableCompression) {
            E4mcClient.LOGGER.info("e4all: suppressed login compression packet for Dialtone connection");
            ci.cancel();
        }
    }

    @Inject(method = "closeChannel", at = @At("HEAD"))
    private void e4all$cleanupVoiceOnDisconnect(ITextComponent reason, CallbackInfo ci) {
        try {
            Mc112VoiceBridge.onClientDisconnect(this);
        } catch (Throwable t) {
            E4mcClient.LOGGER.debug(t, "e4all voice: client voice cleanup failed");
        }
    }

    @Redirect(
            method = "exceptionCaught",
            at = @At(value = "INVOKE", target = "Lnet/minecraft/network/NetworkManager;closeChannel(Lnet/minecraft/util/text/ITextComponent;)V")
    )
    private void e4all$friendlyIoDisconnectReason(NetworkManager instance, ITextComponent reason) {
        instance.closeChannel(DialtoneMixinHelper.sanitizeDisconnectReason(reason));
    }
}
