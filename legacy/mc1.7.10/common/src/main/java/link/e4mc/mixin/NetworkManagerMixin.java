package link.e4mc.mixin;

import io.netty.bootstrap.Bootstrap;
import io.netty.channel.Channel;
import io.netty.channel.ChannelFuture;
import io.netty.channel.ChannelHandler;
import io.netty.channel.EventLoopGroup;
import io.netty.channel.SimpleChannelInboundHandler;
import link.e4all.DialtoneConnectionExtensions;
import link.e4all.dialtone.DialtoneAmbientSession;
import link.e4all.dialtone.DialtoneChannel;
import link.e4all.dialtone.DialtoneTicketResolver;
import link.e4mc.dialtone.DialtoneMixinHelper;
import net.minecraft.network.NetworkManager;
import net.minecraft.network.Packet;
import net.minecraft.util.IChatComponent;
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
public abstract class NetworkManagerMixin extends SimpleChannelInboundHandler<Packet> implements DialtoneConnectionExtensions {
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

    @Inject(method = "provideLanClient", at = @At("HEAD"))
    private static void e4all$capturePendingTarget(InetAddress address, int port, CallbackInfoReturnable<NetworkManager> cir) {
        e4mc$pendingTarget.set(DialtoneTicketResolver.consumePendingTarget());
    }

    @Inject(method = "<init>", at = @At("RETURN"))
    private void e4all$captureConnectionInstance(boolean isClientSide, CallbackInfo ci) {
        if (e4mc$pendingTarget.get() != null) {
            e4mc$connectingConnection.set((NetworkManager) (Object) this);
        }
    }

    @SuppressWarnings("rawtypes")
    @ModifyArg(
            method = "provideLanClient",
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
            method = "provideLanClient",
            at = @At(value = "INVOKE", target = "Lio/netty/bootstrap/Bootstrap;handler(Lio/netty/channel/ChannelHandler;)Lio/netty/bootstrap/AbstractBootstrap;", remap = false)
    )
    private static ChannelHandler captureOriginalHandler(ChannelHandler handler) {
        if (e4mc$pendingTarget.get() != null) {
            e4mc$originalHandler.set(handler);
        }
        return handler;
    }

    @ModifyArg(
            method = "provideLanClient",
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
            method = "provideLanClient",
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

    @Inject(method = "provideLanClient", at = @At("RETURN"))
    private static void e4all$cleanupConnectLocals(InetAddress address, int port, CallbackInfoReturnable<NetworkManager> cir) {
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

    @Redirect(
            method = "exceptionCaught",
            at = @At(value = "INVOKE", target = "Lnet/minecraft/network/NetworkManager;closeChannel(Lnet/minecraft/util/IChatComponent;)V")
    )
    private void e4all$friendlyIoDisconnectReason(NetworkManager instance, IChatComponent reason) {
        instance.closeChannel(DialtoneMixinHelper.sanitizeDisconnectReason(reason));
    }
}
