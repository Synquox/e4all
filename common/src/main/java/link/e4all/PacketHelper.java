package link.e4all;

import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;
import link.e4all.voice.VoiceControlPayload;
import net.minecraft.network.Connection;
import net.minecraft.network.FriendlyByteBuf;
import net.minecraft.network.protocol.Packet;
import net.minecraft.server.level.ServerPlayer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;

public final class PacketHelper {
    private static final Logger LOGGER = LoggerFactory.getLogger("e4all");

    private static final String[] CLIENTBOUND_PACKET_CLASS_NAMES = {
            "net.minecraft.network.protocol.common.ClientboundCustomPayloadPacket",
            "net.minecraft.network.packet.s2c.common.CustomPayloadS2CPacket",
            "net.minecraft.class_8708",
            "net.minecraft.network.protocol.game.ClientboundCustomPayloadPacket",
            "net.minecraft.network.protocol.play.ClientboundCustomPayloadPacket",
            "net.minecraft.network.packet.s2c.play.CustomPayloadS2CPacket",
            "net.minecraft.class_2658"
    };

    private static final String[] SERVERBOUND_PACKET_CLASS_NAMES = {
            "net.minecraft.network.protocol.common.ServerboundCustomPayloadPacket",
            "net.minecraft.network.packet.c2s.common.CustomPayloadC2SPacket",
            "net.minecraft.class_8709",
            "net.minecraft.network.protocol.play.ServerboundCustomPayloadPacket",
            "net.minecraft.network.protocol.game.ServerboundCustomPayloadPacket",
            "net.minecraft.network.packet.c2s.play.CustomPayloadC2SPacket",
            "net.minecraft.class_2817"
    };

    private static final String[] PAYLOAD_INTERFACE_NAMES = {
            "net.minecraft.network.protocol.common.custom.CustomPacketPayload",
            "net.minecraft.network.packet.CustomPayload",
            "net.minecraft.class_8710"
    };

    private static final String[] TYPE_CLASS_NAMES = {
            "net.minecraft.network.protocol.common.custom.CustomPacketPayload$Type",
            "net.minecraft.network.protocol.common.custom.CustomPacketPayload$Id",
            "net.minecraft.class_8710$class_9154"
    };

    private static final String[] DISCARDED_PAYLOAD_CLASS_NAMES = {
            "net.minecraft.network.protocol.common.custom.DiscardedPayload",
            "net.minecraft.network.packet.s2c.common.custom.DiscardedCustomPayload",
            "net.minecraft.network.protocol.common.custom.DiscardedCustomPayload",
            "net.minecraft.class_9006"
    };

    private static final Object CLASS_CACHE_LOCK = new Object();
    private static volatile Class<?> cachedClientboundPacketClass;
    private static volatile Class<?> cachedServerboundPacketClass;
    private static volatile Class<?> cachedPayloadInterface;
    private static volatile Class<?> cachedTypeClass;
    private static volatile Class<?> cachedDiscardedPayloadClass;
    private static volatile boolean clientboundResolved;
    private static volatile boolean serverboundResolved;
    private static volatile boolean payloadInterfaceResolved;
    private static volatile boolean typeClassResolved;
    private static volatile boolean discardedResolved;

    private PacketHelper() {}

    private static Class<?> findClass(String[] candidateNames) {
        return ResourceLocReflector.findClass(candidateNames);
    }

    private static Class<?> getClientboundPacketClass() {
        if (clientboundResolved) return cachedClientboundPacketClass;
        synchronized (CLASS_CACHE_LOCK) {
            if (!clientboundResolved) {
                cachedClientboundPacketClass = findClass(CLIENTBOUND_PACKET_CLASS_NAMES);
                clientboundResolved = true;
            }
            return cachedClientboundPacketClass;
        }
    }

    private static Class<?> getServerboundPacketClass() {
        if (serverboundResolved) return cachedServerboundPacketClass;
        synchronized (CLASS_CACHE_LOCK) {
            if (!serverboundResolved) {
                cachedServerboundPacketClass = findClass(SERVERBOUND_PACKET_CLASS_NAMES);
                serverboundResolved = true;
            }
            return cachedServerboundPacketClass;
        }
    }

    private static Class<?> getPayloadInterface() {
        if (payloadInterfaceResolved) return cachedPayloadInterface;
        synchronized (CLASS_CACHE_LOCK) {
            if (!payloadInterfaceResolved) {
                cachedPayloadInterface = findClass(PAYLOAD_INTERFACE_NAMES);
                payloadInterfaceResolved = true;
            }
            return cachedPayloadInterface;
        }
    }

    private static Class<?> getDiscardedPayloadClass() {
        if (discardedResolved) return cachedDiscardedPayloadClass;
        synchronized (CLASS_CACHE_LOCK) {
            if (!discardedResolved) {
                cachedDiscardedPayloadClass = findClass(DISCARDED_PAYLOAD_CLASS_NAMES);
                discardedResolved = true;
            }
            return cachedDiscardedPayloadClass;
        }
    }

    // version detection across mojmap/intermediary/srg
    public static boolean hasClass(String[] candidateNames) {
        return findClass(candidateNames) != null;
    }

    // legacy payloads are matched by class name, mojmap on forge and intermediary on fabric
    public static boolean isClientboundCustomPayloadPacket(Object packet) {
        return matchesPacketClass(packet, CLIENTBOUND_PACKET_CLASS_NAMES);
    }

    public static boolean isServerboundCustomPayloadPacket(Object packet) {
        return matchesPacketClass(packet, SERVERBOUND_PACKET_CLASS_NAMES);
    }

    private static boolean matchesPacketClass(Object packet, String[] candidates) {
        if (packet == null) return false;
        String name = packet.getClass().getName();
        String simple = packet.getClass().getSimpleName();
        for (String candidate : candidates) {
            if (name.equals(candidate)) return true;
            int dot = candidate.lastIndexOf('.');
            if (dot > 0 && simple.equals(candidate.substring(dot + 1))) return true;
        }
        return false;
    }

    public static Object extractPayloadId(Object payload) {
        if (payload == null) return null;
        Class<?> cls = payload.getClass();
        for (Method m : cls.getMethods()) {
            if (m.getParameterCount() != 0) continue;
            Class<?> ret = m.getReturnType();
            if (isResourceLoc(ret)) {
                try {
                    return m.invoke(payload);
                } catch (Throwable ignored) {}
            }
        }
        for (Method m : cls.getMethods()) {
            if (m.getParameterCount() != 0) continue;
            Class<?> ret = m.getReturnType();
            if (ret == Object.class || ret.isPrimitive() || ret == String.class
                    || ret == void.class || ret == Class.class) continue;
            try {
                Object typeObj = m.invoke(payload);
                if (typeObj == null) continue;
                for (Method tm : typeObj.getClass().getMethods()) {
                    if (tm.getParameterCount() != 0) continue;
                    Class<?> tret = tm.getReturnType();
                    if (isResourceLoc(tret)) {
                        try {
                            return tm.invoke(typeObj);
                        } catch (Throwable ignored) {}
                    }
                }
            } catch (Throwable ignored) {}
        }
        return null;
    }

    public static Object createCustomPayloadType(Object channel) {
        if (channel == null) return null;
        if (VoiceControlPayload.isOwnChannel(channel)) {
            Object registered = VoiceControlPayload.getRegisteredType();
            if (registered != null) return registered;
        }
        Class<?> payloadClass = getPayloadInterface();
        if (payloadClass == null) return null;
        Class<?> typeClass = cachedTypeClass;
        if (!typeClassResolved) {
            synchronized (CLASS_CACHE_LOCK) {
                if (!typeClassResolved) {
                    Class<?> found = findClass(TYPE_CLASS_NAMES);
                    if (found == null) {
                        for (Class<?> inner : payloadClass.getDeclaredClasses()) {
                            String simpleName = inner.getSimpleName();
                            if ("Type".equals(simpleName) || "Id".equals(simpleName) || "class_9154".equals(simpleName)) {
                                found = inner;
                                break;
                            }
                            for (Constructor<?> c : inner.getDeclaredConstructors()) {
                                Class<?>[] p = c.getParameterTypes();
                                if (p.length == 1 && isResourceLoc(p[0])) {
                                    found = inner;
                                    break;
                                }
                            }
                            if (found != null) break;
                        }
                    }
                    cachedTypeClass = found;
                    typeClassResolved = true;
                }
                typeClass = cachedTypeClass;
            }
        }
        if (typeClass != null) {
            for (Constructor<?> c : typeClass.getDeclaredConstructors()) {
                try {
                    c.setAccessible(true);
                    Class<?>[] p = c.getParameterTypes();
                    if (p.length == 1 && isResourceLoc(p[0])) {
                        return c.newInstance(channel);
                    }
                } catch (Throwable ignored) {}
            }
        }
        return null;
    }

    public static void sendClientbound(ServerPlayer player, Object channel, byte[] data) {
        try {
            Packet<?> pkt = makePacket(true, channel, data);
            if (pkt == null) {
                if (VoiceControlPayload.isOwnChannel(channel)) {
                    LOGGER.warn("e4all: could not build a clientbound packet for {} - control payload dropped", channel);
                }
                return;
            }
            if (!sendPacket(connectionOf(player), pkt)) {
                LOGGER.warn("e4all: could not deliver clientbound payload {} to {}", channel, player.getScoreboardName());
            }
        } catch (Throwable t) {
            LOGGER.warn("e4all: failed to send clientbound payload {}", channel, t);
        }
    }

    public static void sendServerbound(Connection connection, Object channel, byte[] data) {
        try {
            Packet<?> pkt = makePacket(false, channel, data);
            if (pkt == null) {
                if (VoiceControlPayload.isOwnChannel(channel)) {
                    LOGGER.warn("e4all: could not build a serverbound packet for {} - control payload dropped", channel);
                }
                return;
            }
            sendPacket(connection, pkt);
        } catch (Throwable t) {
            LOGGER.warn("e4all: failed to send serverbound payload {}", channel, t);
        }
    }

    private static final ClassValue<Method> SEND_PACKET_METHOD = new ClassValue<>() {
        @Override
        protected Method computeValue(Class<?> type) {
            for (String name : new String[]{"send", "m_141995_", "m_9829_", "method_14364"}) {
                try {
                    Method m = type.getMethod(name, Packet.class);
                    if (m.getReturnType() == void.class) {
                        m.setAccessible(true);
                        return m;
                    }
                } catch (Throwable ignored) {}
            }
            for (Method m : type.getMethods()) {
                if (m.getReturnType() == void.class && m.getParameterCount() == 1
                        && m.getParameterTypes()[0] == Packet.class) {
                    m.setAccessible(true);
                    return m;
                }
            }
            for (Method m : type.getMethods()) {
                if (m.getReturnType() == void.class && m.getParameterCount() == 1
                        && m.getParameterTypes()[0].isAssignableFrom(Packet.class)) {
                    m.setAccessible(true);
                    return m;
                }
            }
            return null;
        }
    };

    public static boolean sendPacket(Object connection, Packet<?> pkt) {
        if (connection == null || pkt == null) return false;
        try {
            link.e4all.voice.LegacyPayloadBridge.installFromConnectionLike(connection);
        } catch (Throwable ignored) {}
        if (connection instanceof Connection c) {
            c.send(pkt);
            return true;
        }
        try {
            Method m = SEND_PACKET_METHOD.get(connection.getClass());
            if (m != null) {
                m.invoke(connection, pkt);
                return true;
            }
        } catch (Throwable t) {
            LOGGER.warn("e4all: packet send via {} failed", connection.getClass().getName(), t);
        }
        try {
            Connection unwrapped = link.e4all.voice.VoiceControl.getConnectionFromListener(connection);
            if (unwrapped != null) {
                unwrapped.send(pkt);
                return true;
            }
        } catch (Throwable t) {
            LOGGER.warn("e4all: unwrapped connection send via {} failed", connection.getClass().getName(), t);
        }
        return false;
    }

    public static Object connectionOf(ServerPlayer player) {
        return player != null ? player.connection : null;
    }

    private static Object makeDiscardedPayload(Object channel, byte[] data) {
        Class<?> cls = getDiscardedPayloadClass();
        if (cls == null) return null;

        byte[] payloadData = data != null ? data : new byte[0];

        for (Constructor<?> ctor : cls.getDeclaredConstructors()) {
            try {
                ctor.setAccessible(true);
                Class<?>[] p = ctor.getParameterTypes();
                if (p.length == 2 && isResourceLoc(p[0])) {
                    if (p[1] == byte[].class) {
                        return ctor.newInstance(channel, payloadData);
                    } else if (ByteBuf.class.isAssignableFrom(p[1]) || FriendlyByteBuf.class.isAssignableFrom(p[1])) {
                        return ctor.newInstance(channel, Unpooled.wrappedBuffer(payloadData));
                    }
                } else if (p.length == 1 && isResourceLoc(p[0]) && payloadData.length == 0) {
                    return ctor.newInstance(channel);
                }
            } catch (Throwable t) {
                LOGGER.debug("Failed constructing {} with ctor {}", cls.getName(), ctor, t);
            }
        }
        return null;
    }

    @SuppressWarnings("unchecked")
    private static Packet<?> makePacket(boolean clientbound, Object channel, byte[] data) {
        Class<?> pktCls = clientbound ? getClientboundPacketClass() : getServerboundPacketClass();
        if (pktCls == null) {
            LOGGER.warn("e4all: could not resolve custom payload packet class");
            return null;
        }

        Class<?> plaCls = getPayloadInterface();
        byte[] payloadData = data != null ? data : new byte[0];

        // try proxy payload first
        if (plaCls != null) {
            try {
                Object payload = makePayload(plaCls, channel, payloadData);
                if (payload != null) {
                    for (Constructor<?> ctor : pktCls.getDeclaredConstructors()) {
                        try {
                            ctor.setAccessible(true);
                            Class<?>[] p = ctor.getParameterTypes();
                            if (p.length == 1 && p[0].isAssignableFrom(plaCls)) {
                                return (Packet<?>) ctor.newInstance(payload);
                            }
                        } catch (Throwable ignored) {}
                    }
                }
            } catch (Throwable t) {
                LOGGER.warn("e4all: 1.20.2+ proxy payload construction failed for {}", channel, t);
            }
        }

        // try discarded payload (only for non-own channels, discarded payloads are rejected C2S)
        if (!VoiceControlPayload.isOwnChannel(channel)) {
            Object discarded = makeDiscardedPayload(channel, payloadData);
            if (discarded != null) {
                for (Constructor<?> ctor : pktCls.getDeclaredConstructors()) {
                    try {
                        ctor.setAccessible(true);
                        Class<?>[] p = ctor.getParameterTypes();
                        if (p.length == 1 && p[0].isAssignableFrom(discarded.getClass())) {
                            return (Packet<?>) ctor.newInstance(discarded);
                        }
                    } catch (Throwable t) {
                        LOGGER.debug("Failed constructing packet with discarded payload", t);
                    }
                }
                if (plaCls != null) {
                    try {
                        Constructor<?> ctor = pktCls.getDeclaredConstructor(plaCls);
                        ctor.setAccessible(true);
                        return (Packet<?>) ctor.newInstance(discarded);
                    } catch (Throwable ignored) {}
                }
            }
        }

        // 1.18 - 1.20.1 ctor fallback. the packet keeps the buffer by reference, so it must
        // stay alive until it is encoded (releasing it kicked guests seconds after joining)
        FriendlyByteBuf buf = new FriendlyByteBuf(Unpooled.wrappedBuffer(payloadData));
        boolean handedOff = false;
        try {
            for (Constructor<?> ctor : pktCls.getDeclaredConstructors()) {
                try {
                    ctor.setAccessible(true);
                    Class<?>[] p = ctor.getParameterTypes();
                    boolean byteData = p.length == 2 && isResourceLoc(p[0]) && p[1] == byte[].class;
                    boolean bufData = p.length == 2 && isResourceLoc(p[0]) && FriendlyByteBuf.class.isAssignableFrom(p[1]);
                    if (byteData || bufData) {
                        Packet<?> legacyPacket = (Packet<?>) ctor.newInstance(channel, byteData ? payloadData : buf);
                        handedOff = true;
                        return legacyPacket;
                    }
                } catch (Throwable t) {
                    LOGGER.debug("Failed constructing legacy packet", t);
                }
            }
        } finally {
            if (!handedOff) {
                buf.release();
            }
        }

        return null;
    }

    private static boolean isResourceLoc(Class<?> candidate) {
        if (candidate == null) return false;
        if (ResourceLocReflector.isAssignableFrom(candidate)) return true;
        return candidate.getName().equals("net.minecraft.resources.ResourceLocation")
                || candidate.getName().equals("net.minecraft.resources.Identifier")
                || candidate.getName().equals("net.minecraft.util.Identifier")
                || candidate.getName().equals("net.minecraft.class_2960");
    }

    private static Object makePayload(Class<?> payloadClass, Object channel, byte[] data)
            throws Throwable {
        if (VoiceControlPayload.isOwnChannel(channel)) {
            Object vcPayload = VoiceControlPayload.createPayload(data);
            if (vcPayload != null) return vcPayload;
        }

        Object typeInstance = createCustomPayloadType(channel);
        Class<?> typeClass = typeInstance != null ? typeInstance.getClass() : null;

        final Object finalTypeInstance = typeInstance;
        final Class<?> finalTypeClass = typeClass;
        final Object   finalChannel = channel;
        final byte[]   finalData = data;
        final Class<?> resourceLocClass = ResourceLocReflector.classOrNull();
        final java.util.concurrent.atomic.AtomicBoolean handled = new java.util.concurrent.atomic.AtomicBoolean(false);

        InvocationHandler handler = (proxy, method, args) -> {
            if (method.getDeclaringClass() == RawPayload.class) {
                if (method.getName().equals("data")) return finalData;
                if (method.getName().equals("tryMarkHandled")) return handled.compareAndSet(false, true);
                return finalChannel;
            }

            Class<?> ret = method.getReturnType();
            Class<?>[] params = method.getParameterTypes();

            if (finalTypeInstance != null && (ret.isInstance(finalTypeInstance) || (finalTypeClass != null && finalTypeClass.isAssignableFrom(ret))) && params.length == 0)
                return finalTypeInstance;

            if (params.length == 0 && ("type".equals(method.getName()) || "id".equals(method.getName()) || "method_56479".equals(method.getName())))
                return finalTypeInstance;

            if (resourceLocClass != null && resourceLocClass.isAssignableFrom(ret) && params.length == 0)
                return finalChannel;

            if (resourceLocClass == null && ret.getName().startsWith("net.minecraft.resources.") && params.length == 0) {
                return finalChannel;
            }

            if (ret == void.class && params.length == 1 && FriendlyByteBuf.class.isAssignableFrom(params[0])) {
                if (finalData.length > 0 && args != null && args.length > 0)
                    ((ByteBuf) args[0]).writeBytes(finalData);
                return null;
            }

            if (ret == boolean.class && params.length == 1 && params[0] == Object.class)
                return proxy == args[0];
            if (ret == int.class && params.length == 0)
                return System.identityHashCode(proxy);
            if (ret == String.class && params.length == 0)
                return "e4all.Payload[" + finalChannel + "]";

            return null;
        };

        return Proxy.newProxyInstance(
                payloadClass.getClassLoader(),
                new Class<?>[]{payloadClass, RawPayload.class},
                handler);
    }

    public static void writeIdAndBytes(FriendlyByteBuf buf, Object id, byte[] data) {
        if (id != null) {
            boolean wrote = false;
            for (String mName : new String[]{"writeIdentifier", "writeResourceLocation", "method_10812", "m_130085_"}) {
                try {
                    Method m = FriendlyByteBuf.class.getMethod(mName, id.getClass());
                    m.invoke(buf, id);
                    wrote = true;
                    break;
                } catch (Throwable ignored) {}
            }
            if (!wrote) {
                buf.writeUtf(id.toString());
            }
        }
        if (data != null && data.length > 0) {
            ((ByteBuf) buf).writeBytes(data);
        }
    }
}
