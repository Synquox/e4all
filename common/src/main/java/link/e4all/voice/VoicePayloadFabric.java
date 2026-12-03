package link.e4all.voice;

import io.netty.buffer.Unpooled;
import link.e4all.E4allClient;
import link.e4all.RawPayload;
import link.e4all.ResourceLocReflector;
import net.minecraft.network.FriendlyByteBuf;
import net.minecraft.server.level.ServerPlayer;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.lang.reflect.Proxy;
import java.util.function.BiConsumer;

// Reflective Fabric PayloadTypeRegistry and ServerPlayNetworking / ClientPlayNetworking bridge.
final class VoicePayloadFabric {
    private static final String SERVER_PLAY_NETWORKING = "net.fabricmc.fabric.api.networking.v1.ServerPlayNetworking";
    private static final String CLIENT_PLAY_NETWORKING = "net.fabricmc.fabric.api.client.networking.v1.ClientPlayNetworking";

    private static volatile boolean fabricSendResolved;
    private static volatile Method cachedServerSendPayloadMethod;
    private static volatile Method cachedServerSendUntypedMethod;
    private static volatile Method cachedClientSendPayloadMethod;
    private static volatile Method cachedClientSendUntypedMethod;

    private VoicePayloadFabric() {}

    static void registerFabric() {
        ClassLoader cl = VoicePayloadFabric.class.getClassLoader();
        Class<?> registryCls = ResourceLocReflector.findClass(cl, "net.fabricmc.fabric.api.networking.v1.PayloadTypeRegistry");
        if (registryCls == null) {
            return;
        }
        try {
            Class<?> payloadIf = VoiceControlPayload.getPayloadInterface();
            if (payloadIf == null) return;
            Class<?> typeCls = VoiceControlPayload.getTypeClass(payloadIf);
            if (typeCls == null) return;

            Class<?> encIf = ResourceLocReflector.findClass(cl, "net.minecraft.network.codec.StreamMemberEncoder", "net.minecraft.class_9142");
            Class<?> vfeIf = ResourceLocReflector.findClass(cl, "net.minecraft.network.codec.ValueFirstEncoder", "net.minecraft.class_9143");
            Class<?> decIf = ResourceLocReflector.findClass(cl, "net.minecraft.network.codec.StreamDecoder", "net.minecraft.class_9141");
            Class<?> codecIf = ResourceLocReflector.findClass(cl, "net.minecraft.network.codec.StreamCodec", "net.minecraft.class_9139");

            if (encIf == null || decIf == null || codecIf == null) {
                E4allClient.LOGGER.debug("e4all: payload classes missing for fabric registration");
                return;
            }

            Object type = VoiceControlPayload.getRegisteredType();
            if (type == null) {
                E4allClient.LOGGER.warn("e4all: could not construct CustomPacketPayload.Type");
                return;
            }

            Class<?>[] encoderIfs = (vfeIf != null && vfeIf != encIf)
                    ? new Class<?>[]{encIf, vfeIf}
                    : new Class<?>[]{encIf};
            Object encoder = Proxy.newProxyInstance(cl, encoderIfs, (p, m, a) -> {
                if (m.getDeclaringClass() == Object.class) return null;
                if (a == null || a.length != 2) return null;
                byte[] data = null;
                FriendlyByteBuf buf = null;
                for (Object arg : a) {
                    if (arg instanceof RawPayload raw) data = raw.data();
                    else if (arg instanceof FriendlyByteBuf b) buf = b;
                }
                if (data != null && buf != null && data.length > 0) {
                    ((io.netty.buffer.ByteBuf) buf).writeBytes(data);
                }
                return null;
            });

            Object decoder = Proxy.newProxyInstance(cl, new Class<?>[]{decIf}, (p, m, a) -> {
                if (m.getDeclaringClass() == Object.class) return null;
                if (a == null || a.length != 1 || !(a[0] instanceof FriendlyByteBuf buf)) return null;
                return VoiceControlPayload.createPayload(VoiceControlPayload.readRemaining(buf));
            });

            Method codecMethod = findCodecFactory(payloadIf, encIf, vfeIf, decIf);
            codecMethod.setAccessible(true);
            Object codec = codecMethod.invoke(null, encoder, decoder);

            registerDirection(registryCls, new String[]{"serverboundPlay", "playC2S"}, typeCls, codecIf, type, codec);
            registerDirection(registryCls, new String[]{"clientboundPlay", "playS2C"}, typeCls, codecIf, type, codec);

            registerFabricReceivers(cl, type, typeCls);

            E4allClient.LOGGER.info("e4all: voice payload channel registered");
        } catch (LinkageError e) {
            E4allClient.LOGGER.debug("e4all: payload registration unavailable, using packet sniffing", e);
        } catch (Throwable t) {
            E4allClient.LOGGER.warn("e4all: payload registration failed, guests may get kicked on join", t);
        }
    }

    private static Method findCodecFactory(Class<?> payloadIf, Class<?> encIf, Class<?> vfeIf, Class<?> decIf)
            throws NoSuchMethodException {
        for (Method m : payloadIf.getMethods()) {
            if (Modifier.isStatic(m.getModifiers()) && m.getParameterCount() == 2) {
                Class<?>[] p = m.getParameterTypes();
                boolean firstOk = (p[0].isAssignableFrom(encIf) || encIf.isAssignableFrom(p[0]))
                        || (vfeIf != null && (p[0].isAssignableFrom(vfeIf) || vfeIf.isAssignableFrom(p[0])));
                boolean secondOk = p[1].isAssignableFrom(decIf) || decIf.isAssignableFrom(p[1]);
                if (firstOk && secondOk) {
                    return m;
                }
            }
        }
        for (String name : new String[]{"codec", "codecOf", "method_56484"}) {
            if (vfeIf != null) {
                try { return payloadIf.getMethod(name, vfeIf, decIf); } catch (NoSuchMethodException ignored) {}
            }
            try { return payloadIf.getMethod(name, encIf, decIf); } catch (NoSuchMethodException ignored) {}
        }
        return payloadIf.getMethod("codec", encIf, decIf);
    }

    private static void registerFabricReceivers(ClassLoader cl, Object type, Class<?> typeCls) {
        registerReceiver(cl, SERVER_PLAY_NETWORKING, type, typeCls, "ServerPlayNetworking", (payloadArg, contextArg) -> {
            byte[] data = (payloadArg instanceof RawPayload raw)
                    ? raw.data()
                    : VoiceControlPayload.extractDataFromPayload(payloadArg);
            ServerPlayer player = extractPlayerFromContext(contextArg);
            if (player != null && data != null) {
                VoiceControl.handleServerPayloadDirect(player, data);
            } else if (player == null) {
                E4allClient.LOGGER.warn("e4all voice: could not extract ServerPlayer from Fabric context {}",
                        contextArg != null ? contextArg.getClass().getName() : "null");
            }
        });

        registerReceiver(cl, CLIENT_PLAY_NETWORKING, type, typeCls, "ClientPlayNetworking", (payloadArg, contextArg) -> {
            byte[] data = (payloadArg instanceof RawPayload raw)
                    ? raw.data()
                    : VoiceControlPayload.extractDataFromPayload(payloadArg);
            if (data != null) {
                VoiceControl.handleClientPayload(data);
            }
        });
    }

    private static void registerReceiver(ClassLoader cl, String networkingClassName, Object type, Class<?> typeCls,
                                         String label, BiConsumer<Object, Object> onReceive) {
        try {
            Class<?> netCls = ResourceLocReflector.findClass(cl, networkingClassName);
            if (netCls == null) return;
            for (Method m : netCls.getMethods()) {
                if ("registerGlobalReceiver".equals(m.getName()) && m.getParameterCount() == 2) {
                    Class<?>[] p = m.getParameterTypes();
                    if (p[0].isAssignableFrom(typeCls)) {
                        Class<?> handlerIf = p[1];
                        Object handler = Proxy.newProxyInstance(cl, new Class<?>[]{handlerIf}, (proxy, method, args) -> {
                            try {
                                if ("receive".equals(method.getName()) || (args != null && args.length == 2)) {
                                    Object payloadArg = args[0];
                                    if (!VoicePayloadCapture.tryMarkPayloadHandled(payloadArg)) return null;
                                    onReceive.accept(payloadArg, args[1]);
                                }
                            } catch (Throwable t) {
                                E4allClient.LOGGER.error("e4all voice: error in {} receiver", label, t);
                            }
                            return null;
                        });
                        m.invoke(null, type, handler);
                        E4allClient.LOGGER.info("e4all voice: registered {} receiver", label);
                        return;
                    }
                }
            }
        } catch (Throwable t) {
            E4allClient.LOGGER.debug("e4all voice: {} receiver registration skipped/failed", label, t);
        }
    }

    private static final ClassValue<VoiceControlPayload.Accessor<ServerPlayer>> PLAYER_FROM_CONTEXT = new ClassValue<>() {
        @Override
        protected VoiceControlPayload.Accessor<ServerPlayer> computeValue(Class<?> cls) {
            for (String mName : new String[]{"player", "getPlayer", "method_56447"}) {
                try {
                    Method m = cls.getMethod(mName);
                    if (m.getParameterCount() == 0 && ServerPlayer.class.isAssignableFrom(m.getReturnType())) {
                        m.setAccessible(true);
                        return target -> (ServerPlayer) m.invoke(target);
                    }
                } catch (Throwable ignored) {}
            }
            for (Method m : cls.getMethods()) {
                if (m.getParameterCount() == 0 && ServerPlayer.class.isAssignableFrom(m.getReturnType())) {
                    m.setAccessible(true);
                    return target -> (ServerPlayer) m.invoke(target);
                }
            }
            for (Class<?> c = cls; c != null && c != Object.class; c = c.getSuperclass()) {
                for (Field f : c.getDeclaredFields()) {
                    if (ServerPlayer.class.isAssignableFrom(f.getType())) {
                        f.setAccessible(true);
                        return target -> (ServerPlayer) f.get(target);
                    }
                }
            }
            return target -> null;
        }
    };

    static ServerPlayer extractPlayerFromContext(Object contextArg) {
        if (contextArg == null) return null;
        if (contextArg instanceof ServerPlayer sp) return sp;
        try {
            return PLAYER_FROM_CONTEXT.get(contextArg.getClass()).read(contextArg);
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static void ensureSendMethodsResolved() {
        if (fabricSendResolved) return;
        synchronized (VoicePayloadFabric.class) {
            if (fabricSendResolved) return;
            ClassLoader cl = VoicePayloadFabric.class.getClassLoader();
            Class<?> payloadIf = VoiceControlPayload.getPayloadInterface();

            Class<?> snCls = ResourceLocReflector.findClass(cl, SERVER_PLAY_NETWORKING);
            if (snCls != null) {
                for (Method m : snCls.getMethods()) {
                    if (!"send".equals(m.getName())) continue;
                    Class<?>[] p = m.getParameterTypes();
                    if (p.length == 2 && p[0].isAssignableFrom(ServerPlayer.class)
                            && payloadIf != null && p[1].isAssignableFrom(payloadIf)) {
                        cachedServerSendPayloadMethod = m;
                    } else if (p.length == 3 && p[0].isAssignableFrom(ServerPlayer.class)
                            && ResourceLocReflector.isAssignableFrom(p[1])
                            && p[2].isAssignableFrom(FriendlyByteBuf.class)) {
                        cachedServerSendUntypedMethod = m;
                    }
                }
            }

            Class<?> cnCls = ResourceLocReflector.findClass(cl, CLIENT_PLAY_NETWORKING);
            if (cnCls != null) {
                for (Method m : cnCls.getMethods()) {
                    if (!"send".equals(m.getName())) continue;
                    Class<?>[] p = m.getParameterTypes();
                    if (p.length == 1 && payloadIf != null && p[0].isAssignableFrom(payloadIf)) {
                        cachedClientSendPayloadMethod = m;
                    } else if (p.length == 2 && ResourceLocReflector.isAssignableFrom(p[0])
                            && p[1].isAssignableFrom(FriendlyByteBuf.class)) {
                        cachedClientSendUntypedMethod = m;
                    }
                }
            }
            fabricSendResolved = true;
        }
    }

    static boolean sendClientboundFabric(ServerPlayer player, byte[] data) {
        if (player == null || data == null) return false;
        ensureSendMethodsResolved();
        try {
            Method m = cachedServerSendPayloadMethod;
            if (m != null) {
                Object payload = VoiceControlPayload.createPayload(data);
                if (payload != null) {
                    m.invoke(null, player, payload);
                    return true;
                }
            }
        } catch (Throwable t) {
            E4allClient.LOGGER.debug("e4all: ServerPlayNetworking.send failed", t);
        }
        return sendClientboundUntyped(player, data);
    }

    static boolean sendServerboundFabric(byte[] data) {
        if (data == null) return false;
        ensureSendMethodsResolved();
        try {
            Method m = cachedClientSendPayloadMethod;
            if (m != null) {
                Object payload = VoiceControlPayload.createPayload(data);
                if (payload != null) {
                    m.invoke(null, payload);
                    return true;
                }
            }
        } catch (Throwable t) {
            E4allClient.LOGGER.debug("e4all: ClientPlayNetworking.send failed", t);
        }
        return sendServerboundUntyped(data);
    }

    private static boolean sendServerboundUntyped(byte[] data) {
        try {
            Method m = cachedClientSendUntypedMethod;
            if (m == null) return false;
            Object id = VoiceControlPayload.channel();
            if (id == null) return false;
            m.invoke(null, id, new FriendlyByteBuf(Unpooled.wrappedBuffer(data)));
            return true;
        } catch (Throwable t) {
            E4allClient.LOGGER.debug("e4all: untyped ClientPlayNetworking.send failed", t);
            return false;
        }
    }

    private static boolean sendClientboundUntyped(ServerPlayer player, byte[] data) {
        try {
            Method m = cachedServerSendUntypedMethod;
            if (m == null) return false;
            Object id = VoiceControlPayload.channel();
            if (id == null) return false;
            m.invoke(null, player, id, new FriendlyByteBuf(Unpooled.wrappedBuffer(data)));
            return true;
        } catch (Throwable t) {
            E4allClient.LOGGER.debug("e4all: untyped ServerPlayNetworking.send failed", t);
            return false;
        }
    }

    private static void registerDirection(Class<?> registryCls, String[] accessors,
                                          Class<?> typeCls, Class<?> codecIf,
                                          Object type, Object codec) throws Exception {
        Object registry = null;
        for (String accessor : accessors) {
            try {
                registry = registryCls.getMethod(accessor).invoke(null);
                break;
            } catch (NoSuchMethodException ignored) {}
        }
        if (registry == null) throw new NoSuchMethodException("payload registry accessor not found");
        for (Method m : registry.getClass().getMethods()) {
            if (!m.getName().equals("register") || m.getParameterCount() != 2) continue;
            Class<?>[] p = m.getParameterTypes();
            if (p[0].isAssignableFrom(typeCls) && p[1].isAssignableFrom(codecIf)) {
                m.invoke(registry, type, codec);
                return;
            }
        }
        throw new NoSuchMethodException("payload registry register method not found");
    }
}
