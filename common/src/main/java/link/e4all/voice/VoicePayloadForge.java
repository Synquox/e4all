package link.e4all.voice;

import io.netty.buffer.Unpooled;
import link.e4all.E4allClient;
import link.e4all.ResourceLocReflector;
import net.minecraft.network.FriendlyByteBuf;
import net.minecraft.server.level.ServerPlayer;

import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.util.function.Consumer;

// Forge EventNetworkChannel bridge shared across forge-legacy and forge-modern.
final class VoicePayloadForge {
    private static volatile Object forgeChannel;
    private static volatile Method forgeSendMethod;
    private static volatile Object forgeServerTarget;
    private static volatile Object forgePlayerDistributor;
    private static volatile Method forgePlayerWithMethod;

    private VoicePayloadForge() {}

    static synchronized void registerForge() {
        if (forgeChannel != null) return;
        try {
            ClassLoader cl = VoicePayloadForge.class.getClassLoader();
            Class<?> builderCls = ResourceLocReflector.findClass(cl, "net.minecraftforge.network.ChannelBuilder");
            if (builderCls == null) return;

            Class<?> versionTestCls = ResourceLocReflector.findClass(cl, "net.minecraftforge.network.Channel$VersionTest");
            Class<?> eventCls = ResourceLocReflector.findClass(cl, "net.minecraftforge.event.network.CustomPayloadEvent");
            Class<?> distCls = ResourceLocReflector.findClass(cl, "net.minecraftforge.network.PacketDistributor");
            Class<?> targetCls = ResourceLocReflector.findClass(cl, "net.minecraftforge.network.PacketDistributor$PacketTarget");
            if (versionTestCls == null || eventCls == null || distCls == null || targetCls == null) {
                return;
            }

            Object builder = builderCls.getMethod("named", String.class).invoke(null, "e4all:voice");
            Object acceptAll = Proxy.newProxyInstance(cl, new Class<?>[]{versionTestCls}, (proxy, method, args) -> {
                if (method.getDeclaringClass() == Object.class) {
                    return switch (method.getName()) {
                        case "equals" -> args != null && args.length == 1 && proxy == args[0];
                        case "hashCode" -> System.identityHashCode(proxy);
                        case "toString" -> "e4all:voice[acceptAll]";
                        default -> null;
                    };
                }
                return Boolean.TRUE;
            });
            builder = builderCls.getMethod("acceptedVersions", versionTestCls).invoke(builder, acceptAll);
            builder = builderCls.getMethod("optional").invoke(builder);
            builder = builderCls.getMethod("networkProtocolVersion", int.class).invoke(builder, 1);
            Object ch = builderCls.getMethod("eventNetworkChannel").invoke(builder);

            final Method getSource = eventCls.getMethod("getSource");
            final Method getPayload = eventCls.getMethod("getPayload");
            final Class<?> ctxCls = getSource.getReturnType();
            final Method setHandled = ctxCls.getMethod("setPacketHandled", boolean.class);
            final Method isServerSide = ctxCls.getMethod("isServerSide");
            final Method getSender = ctxCls.getMethod("getSender");

            Consumer<Object> listener = event -> handleForgeEvent(event, getSource, getPayload, setHandled, isServerSide, getSender);
            ch.getClass().getMethod("addListener", Consumer.class).invoke(ch, listener);

            Object serverDist = distCls.getField("SERVER").get(null);
            Object serverTarget = distCls.getMethod("noArg").invoke(serverDist);
            Object playerDist = distCls.getField("PLAYER").get(null);
            Method playerWith = distCls.getMethod("with", Object.class);
            Method sendMethod = ch.getClass().getMethod("send", Object.class, targetCls);

            forgeServerTarget = serverTarget;
            forgePlayerDistributor = playerDist;
            forgePlayerWithMethod = playerWith;
            forgeSendMethod = sendMethod;
            forgeChannel = ch;
            E4allClient.LOGGER.info("e4all voice: Forge voice control channel registered");
        } catch (Throwable t) {
            E4allClient.LOGGER.warn("e4all voice: Failed to register Forge voice control channel", t);
        }
    }

    private static void handleForgeEvent(Object event, Method getSource, Method getPayload,
                                         Method setHandled, Method isServerSide, Method getSender) {
        try {
            Object ctx = getSource.invoke(event);
            setHandled.invoke(ctx, true);

            Object payloadObj = getPayload.invoke(event);
            if (!(payloadObj instanceof FriendlyByteBuf payload)) {
                E4allClient.LOGGER.warn("e4all voice: Forge control event had no payload");
                return;
            }
            io.netty.buffer.ByteBuf rawBuf = payload;
            byte[] data = new byte[rawBuf.readableBytes()];
            rawBuf.readBytes(data);
            if (data.length == 0) {
                E4allClient.LOGGER.warn("e4all voice: received an empty Forge control payload");
                return;
            }

            boolean serverSide = Boolean.TRUE.equals(isServerSide.invoke(ctx));
            E4allClient.LOGGER.info("e4all voice: Forge {} control payload received (type=0x{}, bytes={})",
                    serverSide ? "serverbound" : "clientbound",
                    Integer.toHexString(data[0] & 0xFF), data.length);
            if (serverSide) {
                Object senderObj = getSender.invoke(ctx);
                if (!(senderObj instanceof ServerPlayer sender)) {
                    E4allClient.LOGGER.warn("e4all voice: Forge serverbound packet missing sender");
                    return;
                }
                VoiceControl.handleServerPayloadDirect(sender, data);
            } else {
                VoiceControl.handleClientPayload(data);
            }
        } catch (Throwable t) {
            E4allClient.LOGGER.warn("e4all voice: Forge control payload handling failed", t);
        }
    }

    static boolean sendServerboundForge(byte[] data) {
        Object ch = forgeChannel;
        Method send = forgeSendMethod;
        Object target = forgeServerTarget;
        if (ch == null || send == null || target == null || data == null) return false;
        try {
            FriendlyByteBuf payload = new FriendlyByteBuf(Unpooled.wrappedBuffer(data));
            send.invoke(ch, payload, target);
            E4allClient.LOGGER.info("e4all voice: Forge sent serverbound control payload (type=0x{}, bytes={})",
                    data.length > 0 ? Integer.toHexString(data[0] & 0xFF) : "empty", data.length);
            return true;
        } catch (Throwable t) {
            E4allClient.LOGGER.warn("e4all voice: Forge serverbound control send failed", t);
            return false;
        }
    }

    static boolean sendClientboundForge(ServerPlayer player, byte[] data) {
        Object ch = forgeChannel;
        Method send = forgeSendMethod;
        Object playerDist = forgePlayerDistributor;
        Method playerWith = forgePlayerWithMethod;
        if (ch == null || send == null || playerDist == null || playerWith == null || player == null || data == null) {
            return false;
        }
        try {
            FriendlyByteBuf payload = new FriendlyByteBuf(Unpooled.wrappedBuffer(data));
            Object target = playerWith.invoke(playerDist, player);
            send.invoke(ch, payload, target);
            E4allClient.LOGGER.info("e4all voice: Forge sent clientbound control payload to {} (type=0x{}, bytes={})",
                    player.getScoreboardName(),
                    data.length > 0 ? Integer.toHexString(data[0] & 0xFF) : "empty", data.length);
            return true;
        } catch (Throwable t) {
            E4allClient.LOGGER.warn("e4all voice: Forge clientbound control send failed", t);
            return false;
        }
    }
}
