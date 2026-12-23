package link.e4all.mixin;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.llamalad7.mixinextras.sugar.Local;
import io.netty.bootstrap.Bootstrap;
import io.netty.channel.*;
import link.e4all.DialtoneConnectionExtensions;
import link.e4all.E4allClient;
import link.e4all.E4allTunnels;
import link.e4all.SmugglersInetSocketAddress;
import link.e4all.voice.LegacyPayloadBridge;
import link.e4all.voice.VoiceBridge;
import link.e4all.dialtone.DialtoneAddress;
import link.e4all.dialtone.DialtoneAmbientSession;
import link.e4all.dialtone.DialtoneChannel;
import net.minecraft.network.Connection;
import net.minecraft.network.chat.Component;
import net.minecraft.network.protocol.Packet;

import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.*;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

import javax.crypto.Cipher;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.SocketAddress;

@Mixin(Connection.class)
public abstract class ConnectionMixin implements DialtoneConnectionExtensions {

    @Shadow(aliases = {"f_129468_", "field_11651"}, remap = false) private Channel channel;

    @Unique
    private static final ThreadLocal<DialtoneAddress> e4mc$smuggledDialtoneAddress = new ThreadLocal<>();
    @Unique
    private static final ThreadLocal<Class<?>> e4mc$originalChannelClass = new ThreadLocal<>();
    @Unique
    private static final ThreadLocal<EventLoopGroup> e4mc$originalGroup = new ThreadLocal<>();
    @Unique
    private static final ThreadLocal<ChannelHandler> e4mc$originalHandler = new ThreadLocal<>();
    @Unique
    private static final java.util.concurrent.atomic.AtomicLong e4all$swallowedDecodeErrors =
            new java.util.concurrent.atomic.AtomicLong();

    @Override
    public byte[] e4mc$exportKeyingMaterial(byte[] label, byte[] context, int length) {
        if (channel instanceof DialtoneChannel dialtoneChannel) {
            return dialtoneChannel.exportKeyingMaterial(label, context, length);
        }
        return null;
    }

    @Override
    public String e4mc$connInfo() {
        if (channel instanceof DialtoneChannel dialtoneChannel) {
            return dialtoneChannel.debugInfo();
        }
        if (channel == null) {
            return "no channel";
        }
        if (channel instanceof io.netty.channel.local.LocalChannel) {
            return "Local host connection (" + channel.getClass().getSimpleName() + ")";
        }
        String simple = channel.getClass().getSimpleName();
        if (simple.contains("QuicStream")) {
            return "Relay tunnel (" + simple + ", active=" + channel.isActive() + ")";
        }
        return "Direct connection (" + simple + ", remote=" + channel.remoteAddress() + ", active=" + channel.isActive() + ")";
    }

    @Override
    public Channel e4mc$channel() {
        return channel;
    }

    @Unique
    private static void e4all$onConnectHead(InetSocketAddress inetSocketAddress, Connection connection) {
        if (inetSocketAddress instanceof SmugglersInetSocketAddress smuggledAddress) {
            e4mc$smuggledDialtoneAddress.set(new DialtoneAddress(smuggledAddress.ticket));
            E4allTunnels.register(connection);
        } else {
            VoiceBridge.setPendingDialtoneTicket(null);
        }
    }

    @Unique
    private static void e4all$onConnectReturn(Connection connection) {
        try {
            LegacyPayloadBridge.install(connection);
        } catch (Throwable ignored) {}
    }

    @Unique
    private static void e4all$cleanupThreadLocals() {
        e4mc$smuggledDialtoneAddress.remove();
        e4mc$originalChannelClass.remove();
        e4mc$originalGroup.remove();
        e4mc$originalHandler.remove();
    }

    @Inject(method = {"connect", "m_290025_"}, at = @At("HEAD"), require = 0)
    private static void hijackStart(InetSocketAddress inetSocketAddress, @Coerce Object obj, Connection connection, CallbackInfoReturnable<ChannelFuture> cir) {
        e4all$onConnectHead(inetSocketAddress, connection);
    }

    @Surrogate
    private static void hijackStart(InetSocketAddress inetSocketAddress, boolean bl, Connection connection, CallbackInfoReturnable<ChannelFuture> cir) {
        e4all$onConnectHead(inetSocketAddress, connection);
    }

    @Surrogate
    private static void hijackStart(InetSocketAddress inetSocketAddress, @Coerce Object obj, Connection connection, CallbackInfo ci) {
        e4all$onConnectHead(inetSocketAddress, connection);
    }

    @Surrogate
    private static void hijackStart(InetSocketAddress inetSocketAddress, boolean bl, Connection connection, CallbackInfo ci) {
        e4all$onConnectHead(inetSocketAddress, connection);
    }

    @Inject(method = {"connectToServer", "m_129493_"}, at = @At("HEAD"), require = 0)
    private static void hijackStartAlt(CallbackInfoReturnable<Connection> cir,
                                       @Local(argsOnly = true, ordinal = 0) InetSocketAddress inetSocketAddress) {
        e4all$prepareConnectToServer(inetSocketAddress);
    }

    @Surrogate
    private static void hijackStartAlt(CallbackInfo ci,
                                       @Local(argsOnly = true, ordinal = 0) InetSocketAddress inetSocketAddress) {
        e4all$prepareConnectToServer(inetSocketAddress);
    }

    @Unique
    private static void e4all$prepareConnectToServer(InetSocketAddress inetSocketAddress) {
        if (inetSocketAddress instanceof SmugglersInetSocketAddress smuggledAddress) {
            e4mc$smuggledDialtoneAddress.set(new DialtoneAddress(smuggledAddress.ticket));
        } else {
            VoiceBridge.setPendingDialtoneTicket(null);
        }
    }

    // install legacy payload sniffer (1.18 - 1.20.1) on connect
    @Inject(method = {"connect", "m_290025_"}, at = @At("RETURN"), require = 0)
    private static void e4all$installLegacyPayloadSnifferOnConnect(InetSocketAddress inetSocketAddress, @Coerce Object obj, Connection connection, CallbackInfoReturnable<?> cir) {
        e4all$onConnectReturn(connection);
    }

    @Surrogate
    private static void e4all$installLegacyPayloadSnifferOnConnect(InetSocketAddress inetSocketAddress, boolean bl, Connection connection, CallbackInfoReturnable<?> cir) {
        e4all$onConnectReturn(connection);
    }

    @Surrogate
    private static void e4all$installLegacyPayloadSnifferOnConnect(InetSocketAddress inetSocketAddress, @Coerce Object obj, Connection connection, CallbackInfo ci) {
        e4all$onConnectReturn(connection);
    }

    @Surrogate
    private static void e4all$installLegacyPayloadSnifferOnConnect(InetSocketAddress inetSocketAddress, boolean bl, Connection connection, CallbackInfo ci) {
        e4all$onConnectReturn(connection);
    }

    @ModifyArg(method = {"connect", "connectToServer", "m_290025_", "m_129493_"}, at = @At(value = "INVOKE", target = "Lio/netty/bootstrap/Bootstrap;channel(Ljava/lang/Class;)Lio/netty/bootstrap/AbstractBootstrap;"), require = 0)
    private static Class hijackChannel(Class clazz) {
        if (e4mc$smuggledDialtoneAddress.get() != null) {
            e4mc$originalChannelClass.set(clazz);
            return DialtoneChannel.class;
        } else {
            return clazz;
        }
    }

    @ModifyArg(method = {"connect", "connectToServer", "m_290025_", "m_129493_"},
            at = @At(value = "INVOKE", target = "Lio/netty/bootstrap/Bootstrap;handler(Lio/netty/channel/ChannelHandler;)Lio/netty/bootstrap/AbstractBootstrap;"),
            require = 0)
    private static ChannelHandler captureOriginalHandler(ChannelHandler handler) {
        if (e4mc$smuggledDialtoneAddress.get() != null) {
            e4mc$originalHandler.set(handler);
        }
        return handler;
    }

    @ModifyArg(method = {"connect", "connectToServer", "m_290025_", "m_129493_"}, at = @At(value = "INVOKE", target = "Lio/netty/bootstrap/Bootstrap;group(Lio/netty/channel/EventLoopGroup;)Lio/netty/bootstrap/AbstractBootstrap;"), require = 0)
    private static EventLoopGroup hijackGroup(EventLoopGroup group) {
        if (e4mc$smuggledDialtoneAddress.get() != null) {
            e4mc$originalGroup.set(group);
            return DialtoneAmbientSession.INSTANCE.group;
        } else {
            return group;
        }
    }

    @WrapOperation(method = {"connect", "connectToServer", "m_290025_", "m_129493_"}, at = @At(value = "INVOKE", target = "Lio/netty/bootstrap/Bootstrap;connect(Ljava/net/InetAddress;I)Lio/netty/channel/ChannelFuture;"), require = 0)
    private static ChannelFuture hijackConnect(Bootstrap instance, InetAddress inetHost, int inetPort, Operation<ChannelFuture> operation) {
        DialtoneAddress dialtoneAddress = e4mc$smuggledDialtoneAddress.get();
        if (dialtoneAddress != null) {
            E4allClient.LOGGER.info("e4all: Dialtone ticket found; attempting direct-only P2P game connection");
            var ret = instance.connect(dialtoneAddress);
            return e4all$withDirectOnlyFailure(ret);
        } else {
            return operation.call(instance, inetHost, inetPort);
        }
    }

    @WrapOperation(method = {"connect", "connectToServer", "m_290025_", "m_129493_"}, at = @At(value = "INVOKE", target = "Lio/netty/bootstrap/Bootstrap;connect(Ljava/net/SocketAddress;)Lio/netty/channel/ChannelFuture;"), require = 0)
    private static ChannelFuture hijackConnectSocketAddress(Bootstrap instance, SocketAddress remoteAddress, Operation<ChannelFuture> operation) {
        DialtoneAddress dialtoneAddress = e4mc$smuggledDialtoneAddress.get();
        if (dialtoneAddress != null) {
            E4allClient.LOGGER.info("e4all: Dialtone ticket found; attempting direct-only P2P game connection");
            var ret = instance.connect(dialtoneAddress);
            return e4all$withDirectOnlyFailure(ret);
        } else {
            return operation.call(instance, remoteAddress);
        }
    }

    @Unique
    private static ChannelFuture e4all$withDirectOnlyFailure(ChannelFuture directFuture) {
        e4mc$originalChannelClass.remove();
        e4mc$originalGroup.remove();
        e4mc$originalHandler.remove();
        EventLoop eventLoop = directFuture.channel().eventLoop();
        DefaultChannelPromise result = new DefaultChannelPromise(directFuture.channel(), eventLoop);
        java.util.concurrent.atomic.AtomicBoolean timedOut = new java.util.concurrent.atomic.AtomicBoolean(false);
        long connectTimeoutMs = 15_000L;
        java.util.concurrent.ScheduledFuture<?> timeout = eventLoop.schedule(() -> {
            if (directFuture.isDone() || result.isDone()) {
                return;
            }
            timedOut.set(true);
            String msg = "Direct P2P connection timed out after " + connectTimeoutMs
                    + " ms (relays are disabled). If the host is on a mobile hotspot/CGNAT and you are on a different IPv4-only network, direct P2P cannot punch through without IPv6, UPnP/NAT-PMP/PCP, or UDP port forwarding.";
            E4allClient.LOGGER.warn("e4all: {}", msg);
            // fail promise before closing so ConnectScreen doesn't hit an NPE on ClosedChannelException
            result.tryFailure(new java.io.IOException(msg));
            try {
                directFuture.cancel(false);
                directFuture.channel().close();
            } catch (Throwable ignored) {}
        }, connectTimeoutMs, java.util.concurrent.TimeUnit.MILLISECONDS);
        directFuture.addListener(f -> {
            try {
                if (!timeout.isDone()) timeout.cancel(false);
            } catch (Throwable ignored) {}
            if (f.isSuccess()) {
                if (timedOut.get() || result.isDone()) {
                    try {
                        directFuture.channel().close();
                    } catch (Throwable ignored) {}
                    return;
                }
                E4allClient.LOGGER.info("e4all: direct P2P game connection established");
                result.trySuccess();
            } else {
                if (timedOut.get() || result.isDone()) {
                    return;
                }
                Throwable cause = f.cause();
                String detail = e4all$describeConnectFailure(cause);
                E4allClient.LOGGER.warn("e4all: direct P2P connection failed (relays are disabled): {}", detail);
                result.tryFailure(e4all$ensureNonNullMessage(cause, detail));
                try {
                    directFuture.channel().close();
                } catch (Throwable ignored) {}
            }
        });
        return result;
    }

    @Unique
    private static String e4all$describeConnectFailure(Throwable cause) {
        if (cause == null) {
            return "Direct P2P connection failed (relays are disabled).";
        }
        String msg = cause.getMessage();
        if (msg != null && !msg.isBlank()) {
            return msg;
        }
        Throwable curr = cause.getCause();
        while (curr != null) {
            String nested = curr.getMessage();
            if (nested != null && !nested.isBlank()) {
                return nested;
            }
            curr = curr.getCause();
        }
        return cause instanceof java.nio.channels.ClosedChannelException
                ? "Direct P2P connection closed before establishing (relays are disabled)."
                : "Direct P2P connection failed (" + cause.getClass().getSimpleName() + "; relays are disabled).";
    }

    @Unique
    private static Throwable e4all$ensureNonNullMessage(Throwable cause, String fallbackDetail) {
        if (cause != null && cause.getMessage() != null && !cause.getMessage().isBlank()) {
            return cause;
        }
        java.io.IOException wrapped = new java.io.IOException(fallbackDetail);
        if (cause != null) {
            wrapped.initCause(cause);
        }
        return wrapped;
    }

    @Inject(method = {"connect", "connectToServer", "m_290025_", "m_129493_"}, at = @At("RETURN"), require = 0)
    private static void e4all$cleanupSmuggledAddress(CallbackInfoReturnable<?> cir) {
        if (cir != null && cir.getReturnValue() instanceof Connection conn) {
            if (e4mc$smuggledDialtoneAddress.get() != null) {
                E4allTunnels.register(conn);
            }
            e4all$onConnectReturn(conn);
        }
        e4all$cleanupThreadLocals();
    }

    @Surrogate
    private static void e4all$cleanupSmuggledAddress(CallbackInfo ci) {
        e4all$cleanupThreadLocals();
    }

    @Inject(method = {"setEncryptionKey", "m_129495_"}, at = @At("HEAD"), cancellable = true, require = 0)
    private void killDoubleEncryption(Cipher cipher, Cipher cipher2, CallbackInfo ci) {
        if (channel instanceof DialtoneChannel) {
            ci.cancel();
        }
    }

    @Inject(method = "setInboundEncryptionKey", at = @At("HEAD"), cancellable = true, require = 0, remap = false)
    private void e4all$killInboundDoubleEncryption(Cipher cipher, CallbackInfo ci) {
        if (channel instanceof DialtoneChannel) {
            ci.cancel();
        }
    }

    @Inject(method = "setOutboundEncryptionKey", at = @At("HEAD"), cancellable = true, require = 0, remap = false)
    private void e4all$killOutboundDoubleEncryption(Cipher cipher, CallbackInfo ci) {
        if (channel instanceof DialtoneChannel) {
            ci.cancel();
        }
    }

    @Inject(method = {"setupCompression", "m_129484_"}, at = @At("HEAD"), cancellable = true, require = 0)
    private void e4all$disableDialtoneCompression(int threshold, boolean validate, CallbackInfo ci) {
        if (channel instanceof DialtoneChannel) {
            E4allClient.LOGGER.info("e4all: disabled Minecraft compression for Dialtone connection");
            ci.cancel();
        }
    }

    @Surrogate
    private void e4all$disableDialtoneCompression(int threshold, CallbackInfo ci) {
        if (channel instanceof DialtoneChannel) {
            E4allClient.LOGGER.info("e4all: disabled Minecraft compression for Dialtone connection");
            ci.cancel();
        }
    }

    @Inject(method = "setupInboundCompression", at = @At("HEAD"), cancellable = true, require = 0, remap = false)
    private void e4all$disableDialtoneInboundCompression(int threshold, boolean validate, CallbackInfo ci) {
        if (channel instanceof DialtoneChannel) {
            E4allClient.LOGGER.info("e4all: disabled inbound Minecraft compression for Dialtone connection");
            ci.cancel();
        }
    }

    @Inject(method = "setupOutboundCompression", at = @At("HEAD"), cancellable = true, require = 0, remap = false)
    private void e4all$disableDialtoneOutboundCompression(int threshold, CallbackInfo ci) {
        if (channel instanceof DialtoneChannel) {
            E4allClient.LOGGER.info("e4all: disabled outbound Minecraft compression for Dialtone connection");
            ci.cancel();
        }
    }

    // 1.18 - 1.20.1 payloads are plain packets the payload mixins can't see, sniff them here
    @Inject(method = {"send(Lnet/minecraft/network/protocol/Packet;)V", "m_129512_"},
            at = @At("HEAD"), require = 0)
    private void e4all$installLegacyPayloadSniffer(Packet<?> packet, CallbackInfo ci) {
        LegacyPayloadBridge.install((Connection) (Object) this);
    }

    @Inject(method = {"send(Lnet/minecraft/network/protocol/Packet;)V", "m_129512_"},
            at = @At("HEAD"), cancellable = true, require = 0)
    private void e4all$suppressDialtoneCompressionPacket(Packet<?> packet, CallbackInfo ci) {
        if (e4all$shouldSuppressDialtoneCompressionPacket(packet)) {
            ci.cancel();
        }
    }

    @Inject(method = {"send(Lnet/minecraft/network/protocol/Packet;Lio/netty/channel/ChannelFutureListener;)V", "send(Lnet/minecraft/network/protocol/Packet;Lnet/minecraft/network/PacketSendListener;)V", "m_243124_", "m_129514_"},
            at = @At("HEAD"), cancellable = true, require = 0)
    private void e4all$suppressDialtoneCompressionPacketWithListener(Packet<?> packet,
                                                                    @Coerce Object listener,
                                                                    CallbackInfo ci) {
        LegacyPayloadBridge.install((Connection) (Object) this);
        if (e4all$shouldSuppressDialtoneCompressionPacket(packet)) {
            ci.cancel();
        }
    }

    @Surrogate
    private void e4all$suppressDialtoneCompressionPacketWithListener(Packet<?> packet,
                                                                    ChannelFutureListener listener,
                                                                    CallbackInfo ci) {
        LegacyPayloadBridge.install((Connection) (Object) this);
        if (e4all$shouldSuppressDialtoneCompressionPacket(packet)) {
            ci.cancel();
        }
    }

    @Unique
    private boolean e4all$shouldSuppressDialtoneCompressionPacket(Packet<?> packet) {
        if (channel instanceof DialtoneChannel && e4all$isLoginCompressionPacket(packet)) {
            E4allClient.LOGGER.info("e4all: suppressed login compression packet for Dialtone connection");
            return true;
        }
        return false;
    }

    @Unique
    private static boolean e4all$isLoginCompressionPacket(Object packet) {
        return packet != null && packet.getClass().getSimpleName().contains("Compression");
    }

    @Inject(method = {"disconnect", "m_129507_"}, at = @At("HEAD"), require = 0)
    private void e4all$onDisconnect(@Coerce Object reason, CallbackInfo ci) {
        // voice cleanup on game connection drop (clean or raw reset)
        if (link.e4all.Agnos.isClient()) {
            try {
                if ((Object) this == link.e4all.Mirror.getClientConnection()) {
                    link.e4all.voice.ClientVoiceNegotiator.INSTANCE.stop();
                    link.e4all.voice.VoiceEndpointStack.INSTANCE.stop();
                }
            } catch (Throwable t) {
                link.e4all.E4allClient.LOGGER.debug("e4all voice: client voice cleanup failed", t);
            }
        }
    }


    // replace raw "Internal Exception: Connection reset" reasons with a readable message
    @WrapOperation(method = "exceptionCaught", at = @At(value = "INVOKE", target = "Lnet/minecraft/network/Connection;disconnect(Lnet/minecraft/network/chat/Component;)V"), require = 0)
    private void e4all$friendlyIoDisconnectReason(Connection instance, Component reason, Operation<Void> original) {
        if (reason != null) {
            try {
                String text = link.e4all.Mirror.getString(reason);
                if (e4all$isRelayChannel(channel) && e4all$isSafeCustomPayloadDecodeFailure(text)) {
                    long count = e4all$swallowedDecodeErrors.incrementAndGet();
                    E4allClient.LOGGER.warn("e4all: skipped unreadable custom payload on relay connection ({} total): {}",
                            count, text);
                    return; // don't disconnect
                }
                if (text.contains("SocketException") || text.contains("IOException")
                        || text.contains("NativeException") || text.contains("CompletionException")) {
                    String detail = text.substring(text.lastIndexOf(':') + 1).trim();
                    if (detail.isEmpty() || detail.equals(text)) detail = text;
                    link.e4all.E4allClient.LOGGER.warn("e4all: replaced raw IO disconnect reason '{}' with a friendly message", text);
                    original.call(instance, Component.translatable("text.e4all_minecraft.connectionLost", detail));
                    return;
                }
            } catch (Throwable t) {
                link.e4all.E4allClient.LOGGER.debug("e4all: could not post-process disconnect reason", t);
            }
        }
        original.call(instance, reason);
    }

    @WrapOperation(method = "exceptionCaught", at = @At(value = "INVOKE", target = "Lnet/minecraft/network/Connection;disconnect(Lnet/minecraft/network/DisconnectionDetails;)V"), require = 0)
    private void e4all$friendlyIoDisconnectReasonModern(Connection instance, @Coerce Object details, Operation<Void> original) {
        if (details != null) {
            try {
                String text = null;
                // comp_2853 is the Fabric intermediary name of DisconnectionDetails.reason()
                for (String accessor : new String[]{"reason", "comp_2853"}) {
                    try {
                        Object reasonObj = details.getClass().getMethod(accessor).invoke(details);
                        if (reasonObj instanceof Component reasonComponent) {
                            text = link.e4all.Mirror.getString(reasonComponent);
                        }
                        break;
                    } catch (Throwable ignored) {}
                }
                if (text == null || text.isEmpty()) {
                    text = details.toString();
                }
                if (e4all$isRelayChannel(channel) && e4all$isSafeCustomPayloadDecodeFailure(text)) {
                    long count = e4all$swallowedDecodeErrors.incrementAndGet();
                    E4allClient.LOGGER.warn("e4all: skipped unreadable custom payload on relay connection ({} total): {}",
                            count, text);
                    return;
                }
                if (text.contains("SocketException") || text.contains("IOException")
                        || text.contains("NativeException") || text.contains("CompletionException")) {
                    String detail = text.substring(text.lastIndexOf(':') + 1).trim();
                    int reportMarker = detail.indexOf("]}, report=");
                    if (reportMarker >= 0) {
                        detail = detail.substring(0, reportMarker).trim();
                    }
                    if (detail.isEmpty() || detail.equals(text)) detail = text;
                    link.e4all.E4allClient.LOGGER.warn("e4all: replaced raw IO disconnect reason '{}' with a friendly message", text);
                    instance.disconnect(Component.translatable("text.e4all_minecraft.connectionLost", detail));
                    return;
                }
            } catch (Throwable t) {
                link.e4all.E4allClient.LOGGER.debug("e4all: could not post-process modern disconnect details", t);
            }
        }
        original.call(instance, details);
    }

    @Unique
    private static boolean e4all$isSafeCustomPayloadDecodeFailure(String text) {
        if (text == null) return false;
        String lower = text.toLowerCase(java.util.Locale.ROOT);
        return lower.contains("decoderexception")
                && (lower.contains("custom_payload") || lower.contains("custom payload"))
                && !lower.contains("dataformatexception")
                && !lower.contains("incorrect header check");
    }

    // check class name to avoid hard compile dep on netty-incubator-codec-quic
    @Unique
    private static boolean e4all$isRelayChannel(Channel ch) {
        if (ch instanceof DialtoneChannel) return true;
        if (ch == null) return false;
        try {
            return ch.getClass().getSimpleName().contains("QuicStream");
        } catch (Throwable t) {
            return false;
        }
    }
}
