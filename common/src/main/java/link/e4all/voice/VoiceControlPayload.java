package link.e4all.voice;

import io.netty.buffer.ByteBuf;
import link.e4all.RawPayload;
import link.e4all.ResourceLocReflector;
import net.minecraft.network.FriendlyByteBuf;
import net.minecraft.server.level.ServerPlayer;

import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.lang.reflect.Proxy;
import java.util.concurrent.atomic.AtomicBoolean;

// Reflective payload facade and Channel/Type discovery for e4all:voice
public final class VoiceControlPayload {
    public static final byte[] ALREADY_HANDLED = new byte[0];

    private VoiceControlPayload() {}

    @FunctionalInterface
    interface Accessor<R> {
        R read(Object target) throws Throwable;
    }

    private static final String[] PAYLOAD_INTERFACE_NAMES = {
            "net.minecraft.network.protocol.common.custom.CustomPacketPayload",
            "net.minecraft.class_8710"
    };

    private static final String[] TYPE_CLASS_NAMES = {
            "net.minecraft.network.protocol.common.custom.CustomPacketPayload$Type",
            "net.minecraft.network.protocol.common.custom.CustomPacketPayload$Id",
            "net.minecraft.class_8710$class_9154"
    };

    private static volatile Object registeredType;
    private static volatile boolean payloadInterfaceResolved;
    private static volatile Class<?> cachedPayloadInterface;
    private static volatile boolean typeClassResolved;
    private static volatile Class<?> cachedTypeClass;

    // ---- Capture delegation ----

    public static void beginCapture(Object id, FriendlyByteBuf buf) {
        VoicePayloadCapture.beginCapture(id, buf);
    }

    public static void finishCapture(Object payload) {
        VoicePayloadCapture.finishCapture(payload);
    }

    public static boolean tryMarkPayloadHandled(Object payload) {
        return VoicePayloadCapture.tryMarkPayloadHandled(payload);
    }

    public static byte[] consumePacketData(Object packet) {
        return VoicePayloadCapture.consumePacketData(packet);
    }

    // ---- Loader bridge delegation ----

    public static void registerForge() {
        VoicePayloadForge.registerForge();
    }

    public static boolean sendServerboundForge(byte[] data) {
        return VoicePayloadForge.sendServerboundForge(data);
    }

    public static boolean sendClientboundForge(ServerPlayer player, byte[] data) {
        return VoicePayloadForge.sendClientboundForge(player, data);
    }

    public static void registerFabric() {
        VoicePayloadFabric.registerFabric();
    }

    public static boolean sendClientboundFabric(ServerPlayer player, byte[] data) {
        return VoicePayloadFabric.sendClientboundFabric(player, data);
    }

    public static boolean sendServerboundFabric(byte[] data) {
        return VoicePayloadFabric.sendServerboundFabric(data);
    }

    public static ServerPlayer extractPlayerFromContext(Object contextArg) {
        return VoicePayloadFabric.extractPlayerFromContext(contextArg);
    }

    // ---- Shared CustomPacketPayload type & proxy factory ----

    public static Object getRegisteredType() {
        Object existing = registeredType;
        if (existing != null) return existing;
        synchronized (VoiceControlPayload.class) {
            if (registeredType != null) return registeredType;
            Class<?> payloadIf = getPayloadInterface();
            if (payloadIf == null) return null;
            Class<?> typeCls = getTypeClass(payloadIf);
            Object channel = channel();
            Object typeTmp = null;
            if (typeCls != null) {
                for (Constructor<?> ctor : typeCls.getDeclaredConstructors()) {
                    try {
                        ctor.setAccessible(true);
                        Class<?>[] p = ctor.getParameterTypes();
                        if (p.length == 1 && ((channel != null && p[0].isInstance(channel)) || ResourceLocReflector.isAssignableFrom(p[0]))) {
                            typeTmp = ctor.newInstance(channel);
                            break;
                        }
                    } catch (Throwable ignored) {}
                }
            }
            if (typeTmp == null) {
                for (Method m : payloadIf.getMethods()) {
                    if (Modifier.isStatic(m.getModifiers()) && m.getParameterCount() == 1
                            && (m.getReturnType().equals(typeCls) || (typeCls != null && typeCls.isAssignableFrom(m.getReturnType())))) {
                        try {
                            if (m.getParameterTypes()[0].equals(String.class)) {
                                typeTmp = m.invoke(null, "e4all:voice");
                                break;
                            } else if (channel != null && m.getParameterTypes()[0].isInstance(channel)) {
                                typeTmp = m.invoke(null, channel);
                                break;
                            }
                        } catch (Throwable ignored) {}
                    }
                }
            }
            registeredType = typeTmp;
            return registeredType;
        }
    }

    public static Class<?> getPayloadInterface() {
        if (payloadInterfaceResolved) return cachedPayloadInterface;
        synchronized (VoiceControlPayload.class) {
            if (payloadInterfaceResolved) return cachedPayloadInterface;
            cachedPayloadInterface = ResourceLocReflector.findClass(VoiceControlPayload.class.getClassLoader(), PAYLOAD_INTERFACE_NAMES);
            payloadInterfaceResolved = true;
            return cachedPayloadInterface;
        }
    }

    public static Class<?> getTypeClass(Class<?> payloadIf) {
        if (typeClassResolved) return cachedTypeClass;
        synchronized (VoiceControlPayload.class) {
            if (typeClassResolved) return cachedTypeClass;
            Class<?> resolved = ResourceLocReflector.findClass(VoiceControlPayload.class.getClassLoader(), TYPE_CLASS_NAMES);
            if (resolved == null && payloadIf != null) {
                for (Class<?> inner : payloadIf.getDeclaredClasses()) {
                    String simpleName = inner.getSimpleName();
                    if ("Type".equals(simpleName) || "Id".equals(simpleName) || "class_9154".equals(simpleName)) {
                        resolved = inner;
                        break;
                    }
                    for (Constructor<?> c : inner.getDeclaredConstructors()) {
                        Class<?>[] p = c.getParameterTypes();
                        if (p.length == 1 && ResourceLocReflector.isAssignableFrom(p[0])) {
                            resolved = inner;
                            break;
                        }
                    }
                    if (resolved != null) break;
                }
            }
            cachedTypeClass = resolved;
            typeClassResolved = true;
            return cachedTypeClass;
        }
    }

    public static Object createPayload(byte[] data) {
        Class<?> payloadIf = getPayloadInterface();
        if (payloadIf == null) return null;
        ClassLoader cl = payloadIf.getClassLoader();
        final byte[] finalData = data != null ? data : new byte[0];
        final Object type = getRegisteredType();
        final Object channel = channel();
        final AtomicBoolean handled = new AtomicBoolean(false);

        return Proxy.newProxyInstance(cl, new Class<?>[]{payloadIf, RawPayload.class}, (p, m, a) -> {
            if (m.getDeclaringClass() == Object.class) {
                if ("hashCode".equals(m.getName())) return System.identityHashCode(p);
                if ("equals".equals(m.getName())) return a != null && a.length == 1 && p == a[0];
                return "VoiceControlPayload[" + (channel != null ? channel : "voice") + "]";
            }
            if (m.getDeclaringClass() == RawPayload.class) {
                if ("data".equals(m.getName())) return finalData;
                if ("channel".equals(m.getName())) return channel;
                if ("tryMarkHandled".equals(m.getName())) return handled.compareAndSet(false, true);
                return null;
            }

            int pCount = m.getParameterCount();
            Class<?> ret = m.getReturnType();

            if (pCount == 0 && type != null && ret.isInstance(type)) {
                return type;
            }
            if (pCount == 0 && ("type".equals(m.getName()) || "id".equals(m.getName())
                    || "getType".equals(m.getName()) || "getId".equals(m.getName())
                    || "method_56479".equals(m.getName()))) {
                return type;
            }

            if (pCount == 0 && channel != null && ret.isInstance(channel)) {
                return channel;
            }

            if (pCount == 1 && (ret == void.class || ret.isAssignableFrom(payloadIf))) {
                if (a != null && a.length == 1 && a[0] instanceof ByteBuf buf) {
                    if (finalData.length > 0) {
                        buf.writeBytes(finalData);
                    }
                    return ret == void.class ? null : p;
                }
            }

            return null;
        });
    }

    // ---- Shared channel & payload extraction ----

    public static boolean isOwnChannel(Object id) {
        if (id == null) return false;
        if (id instanceof String s) {
            return "e4all:voice".equals(s);
        }
        if (registeredType != null && registeredType.equals(id)) {
            return true;
        }
        Object unwrap = unwrapTypeId(id);
        if (unwrap != null) {
            id = unwrap;
        }
        if ("e4all".equals(ResourceLocReflector.getNamespace(id))
                && "voice".equals(ResourceLocReflector.getPath(id))) {
            return true;
        }
        // getNamespace/getPath miss on srg runtimes (forge), so also compare the raw form
        try {
            Object own = channel();
            if (own != null && own.equals(id)) return true;
        } catch (Throwable ignored) {}
        return "e4all:voice".equals(String.valueOf(id));
    }

    private static final ClassValue<Accessor<Object>> TYPE_ID_UNWRAPPER = new ClassValue<>() {
        @Override
        protected Accessor<Object> computeValue(Class<?> cls) {
            for (String mName : new String[]{"id", "getId", "method_56480"}) {
                try {
                    Method m = cls.getMethod(mName);
                    if (m.getParameterCount() == 0) {
                        m.setAccessible(true);
                        return target -> {
                            Object res = m.invoke(target);
                            return (res != null && ResourceLocReflector.isInstance(res)) ? res : null;
                        };
                    }
                } catch (Throwable ignored) {}
            }
            for (Field f : cls.getDeclaredFields()) {
                if (ResourceLocReflector.isAssignableFrom(f.getType())) {
                    f.setAccessible(true);
                    return f::get;
                }
            }
            return target -> null;
        }
    };

    public static Object unwrapTypeId(Object obj) {
        if (obj == null) return null;
        if (ResourceLocReflector.isInstance(obj)) return obj;
        try {
            return TYPE_ID_UNWRAPPER.get(obj.getClass()).read(obj);
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static final ClassValue<Accessor<Object>> PACKET_CHANNEL_READER = new ClassValue<>() {
        @Override
        protected Accessor<Object> computeValue(Class<?> cls) {
            for (String name : new String[]{"getName", "getIdentifier", "channel", "getId", "method_11453"}) {
                try {
                    Method m = cls.getMethod(name);
                    if (m.getParameterCount() == 0) {
                        m.setAccessible(true);
                        return target -> {
                            Object value = m.invoke(target);
                            if (value == null) return null;
                            Object id = unwrapTypeId(value);
                            return id != null ? id : value;
                        };
                    }
                } catch (Throwable ignored) {}
            }
            for (Field f : cls.getDeclaredFields()) {
                if (ResourceLocReflector.isAssignableFrom(f.getType())) {
                    f.setAccessible(true);
                    return target -> {
                        Object val = f.get(target);
                        Object id = val != null ? unwrapTypeId(val) : null;
                        return id != null ? id : val;
                    };
                }
            }
            return target -> null;
        }
    };

    private static final ClassValue<Accessor<Object>> PAYLOAD_CHANNEL_READER = new ClassValue<>() {
        @Override
        protected Accessor<Object> computeValue(Class<?> cls) {
            for (String typeMethodName : new String[]{"type", "getType", "method_56479"}) {
                try {
                    Method m = cls.getMethod(typeMethodName);
                    if (m.getParameterCount() == 0) {
                        m.setAccessible(true);
                        return target -> {
                            Object type = m.invoke(target);
                            if (type == null) return null;
                            if (registeredType != null && registeredType.equals(type)) return channel();
                            Object id = unwrapTypeId(type);
                            return id != null ? id : type;
                        };
                    }
                } catch (Throwable ignored) {}
            }
            for (String idMethodName : new String[]{"id", "getId"}) {
                try {
                    Method m = cls.getMethod(idMethodName);
                    if (m.getParameterCount() == 0) {
                        m.setAccessible(true);
                        return target -> {
                            Object value = m.invoke(target);
                            if (value == null) return null;
                            Object id = unwrapTypeId(value);
                            return id != null ? id : value;
                        };
                    }
                } catch (Throwable ignored) {}
            }
            for (Field f : cls.getDeclaredFields()) {
                if (ResourceLocReflector.isAssignableFrom(f.getType())) {
                    f.setAccessible(true);
                    return f::get;
                }
            }
            return target -> null;
        }
    };

    public static Object extractChannelFromPayload(Object payload) {
        if (payload == null) return null;
        if (payload instanceof RawPayload raw) {
            Object ch = raw.channel();
            if (ch != null) return ch;
        }
        try {
            return PAYLOAD_CHANNEL_READER.get(payload.getClass()).read(payload);
        } catch (Throwable ignored) {
            return null;
        }
    }

    public static Object extractChannelFromPacket(Object packet) {
        if (packet == null) return null;
        try {
            return PACKET_CHANNEL_READER.get(packet.getClass()).read(packet);
        } catch (Throwable ignored) {
            return null;
        }
    }

    public static boolean isOwnPacket(Object packet, Object payload) {
        if (payload != null) {
            if (payload instanceof RawPayload raw) {
                Object ch = raw.channel();
                return ch == null || isOwnChannel(ch);
            }
            Object ch = extractChannelFromPayload(payload);
            return ch != null && isOwnChannel(ch);
        }
        if (packet != null) {
            Object ch = extractChannelFromPacket(packet);
            return ch != null && isOwnChannel(ch);
        }
        return false;
    }

    public static Object channel() {
        return ResourceLocReflector.create("e4all", "voice");
    }

    public static byte[] readRemaining(FriendlyByteBuf buf) {
        ByteBuf raw = buf;
        byte[] data = new byte[raw.readableBytes()];
        raw.readBytes(data);
        return data;
    }

    private static final ClassValue<Accessor<Object>> PACKET_PAYLOAD_READER = new ClassValue<>() {
        @Override
        protected Accessor<Object> computeValue(Class<?> cls) {
            for (String mName : new String[]{"payload", "getPayload", "method_56439"}) {
                try {
                    Method m = cls.getMethod(mName);
                    if (m.getParameterCount() == 0 && m.getReturnType() != void.class && m.getReturnType() != cls) {
                        m.setAccessible(true);
                        return m::invoke;
                    }
                } catch (Throwable ignored) {}
            }
            Class<?> pIf = getPayloadInterface();
            for (Field f : cls.getDeclaredFields()) {
                if (RawPayload.class.isAssignableFrom(f.getType())
                        || (pIf != null && pIf.isAssignableFrom(f.getType()))) {
                    f.setAccessible(true);
                    return f::get;
                }
            }
            return target -> null;
        }
    };

    public static Object extractPayloadObject(Object packet) {
        if (packet == null) return null;
        try {
            return PACKET_PAYLOAD_READER.get(packet.getClass()).read(packet);
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static final ClassValue<Accessor<byte[]>> PAYLOAD_DATA_READER = new ClassValue<>() {
        @Override
        protected Accessor<byte[]> computeValue(Class<?> cls) {
            for (Method m : cls.getMethods()) {
                if (m.getParameterCount() == 0) {
                    if (m.getReturnType() == byte[].class) {
                        m.setAccessible(true);
                        return target -> (byte[]) m.invoke(target);
                    } else if (ByteBuf.class.isAssignableFrom(m.getReturnType())) {
                        m.setAccessible(true);
                        return target -> {
                            ByteBuf b = (ByteBuf) m.invoke(target);
                            if (b == null) return null;
                            byte[] d = new byte[b.readableBytes()];
                            b.getBytes(b.readerIndex(), d);
                            return d;
                        };
                    }
                }
            }
            for (Field f : cls.getDeclaredFields()) {
                if (f.getType() == byte[].class) {
                    f.setAccessible(true);
                    return target -> (byte[]) f.get(target);
                } else if (ByteBuf.class.isAssignableFrom(f.getType())) {
                    f.setAccessible(true);
                    return target -> {
                        ByteBuf b = (ByteBuf) f.get(target);
                        if (b == null) return null;
                        byte[] d = new byte[b.readableBytes()];
                        b.getBytes(b.readerIndex(), d);
                        return d;
                    };
                }
            }
            return target -> null;
        }
    };

    public static byte[] extractDataFromPayload(Object payload) {
        if (payload == null) return null;
        if (payload instanceof RawPayload raw) {
            Object ch = raw.channel();
            if (ch == null || isOwnChannel(ch)) {
                return raw.data();
            }
        }
        Object ch = extractChannelFromPayload(payload);
        if (ch == null || !isOwnChannel(ch)) return null;
        try {
            return PAYLOAD_DATA_READER.get(payload.getClass()).read(payload);
        } catch (Throwable ignored) {
            return null;
        }
    }
}
