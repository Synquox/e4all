package link.e4all.voice;

import link.e4all.E4allClient;
import link.e4all.Mirror;
import link.e4all.PacketHelper;
import net.minecraft.network.Connection;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerPlayer;

import java.io.*;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.ArrayList;
import java.util.List;

// Voice control signaling over e4all:voice
public final class VoiceControl {

    public static final byte MSG_HELLO         = 0x01;
    public static final byte MSG_OFFER         = 0x02;
    public static final byte MSG_RESULT        = 0x03;
    public static final byte MSG_READY         = 0x04;
    public static final byte MSG_RETRY_REQUEST = 0x05;
    public static final byte MSG_PUNCH         = 0x06;

    public static final byte TRANSPORT_DIALTONE = 0;
    public static final byte TRANSPORT_UDP      = 1;
    public static final byte TRANSPORT_NONE     = 2;

    private VoiceControl() {}

    public static byte[] encodeHello(boolean hasVoiceClient) {
        try {
            ByteArrayOutputStream bos = new ByteArrayOutputStream(2);
            DataOutputStream out = new DataOutputStream(bos);
            out.writeByte(MSG_HELLO);
            out.writeBoolean(hasVoiceClient);
            out.flush();
            return bos.toByteArray();
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    public static byte[] encodeOffer(byte transport, String ticket,
                                     List<String> candidates, VoiceFailure failure) {
        try {
            ByteArrayOutputStream bos = new ByteArrayOutputStream(64);
            DataOutputStream out = new DataOutputStream(bos);
            out.writeByte(MSG_OFFER);
            out.writeByte(transport);
            out.writeUTF(ticket != null ? ticket : "");
            out.writeShort(candidates != null ? candidates.size() : 0);
            if (candidates != null) {
                for (String c : candidates) out.writeUTF(c);
            }
            out.writeByte(failure != null ? failure.ordinal : -1);
            out.flush();
            return bos.toByteArray();
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    public static byte[] encodeResult(boolean ok, byte transport, int rttMs,
                                      VoiceFailure failure, List<String> candidates) {
        try {
            ByteArrayOutputStream bos = new ByteArrayOutputStream(64);
            DataOutputStream out = new DataOutputStream(bos);
            out.writeByte(MSG_RESULT);
            out.writeBoolean(ok);
            out.writeByte(transport);
            out.writeInt(rttMs);
            out.writeByte(failure != null ? failure.ordinal : -1);
            out.writeShort(candidates != null ? candidates.size() : 0);
            if (candidates != null) {
                for (String c : candidates) out.writeUTF(c);
            }
            out.flush();
            return bos.toByteArray();
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    public static byte[] encodeReady(boolean ok, byte transport, int rttMs,
                                     VoiceFailure failure) {
        try {
            ByteArrayOutputStream bos = new ByteArrayOutputStream(16);
            DataOutputStream out = new DataOutputStream(bos);
            out.writeByte(MSG_READY);
            out.writeBoolean(ok);
            out.writeByte(transport);
            out.writeInt(rttMs);
            out.writeByte(failure != null ? failure.ordinal : -1);
            out.flush();
            return bos.toByteArray();
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    public static byte[] encodeRetryRequest() {
        return new byte[]{MSG_RETRY_REQUEST};
    }

    public static byte[] encodePunch(List<String> candidates, int delayMs) {
        try {
            ByteArrayOutputStream bos = new ByteArrayOutputStream(64);
            DataOutputStream out = new DataOutputStream(bos);
            out.writeByte(MSG_PUNCH);
            out.writeInt(Math.max(0, delayMs));
            out.writeShort(candidates != null ? candidates.size() : 0);
            if (candidates != null) {
                for (String c : candidates) out.writeUTF(c);
            }
            out.flush();
            return bos.toByteArray();
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    public static void handleServerPayloadDirect(ServerPlayer player, byte[] data) {
        if (player == null || data == null || data.length < 1) return;
        MinecraftServer server = extractServer(player);
        if (server == null) {
            E4allClient.LOGGER.warn("e4all voice: could not get server from player");
            return;
        }
        server.execute(() -> {
            try {
                dispatchServerMessage(player, data);
            } catch (Throwable t) {
                E4allClient.LOGGER.warn("e4all voice: control message dispatch failed for {}", player.getScoreboardName(), t);
            }
        });
    }

    public static void handleServerPayload(Object listener, byte[] data) {
        ServerPlayer player = extractServerPlayer(listener);
        if (player == null) {
            E4allClient.LOGGER.warn("e4all voice: received voice control payload but could not extract ServerPlayer");
            return;
        }
        handleServerPayloadDirect(player, data);
    }

    public static void dispatchServerMessage(ServerPlayer player, byte[] data) {
        if (player == null || data == null || data.length < 1) return;
        try {
            DataInputStream in = new DataInputStream(new ByteArrayInputStream(data));
            byte type = in.readByte();
            switch (type) {
                case MSG_HELLO -> {
                    boolean hasVoiceClient = in.readBoolean();
                    HostVoiceNegotiator.INSTANCE.onHello(player, hasVoiceClient);
                }
                case MSG_RESULT -> {
                    boolean ok = in.readBoolean();
                    byte transport = in.readByte();
                    int rttMs = in.readInt();
                    int failOrd = in.readByte();
                    VoiceFailure failure = failOrd >= 0 ? VoiceFailure.fromOrdinal(failOrd) : null;
                    int candCount = in.readUnsignedShort();
                    List<String> candidates = new ArrayList<>(candCount);
                    for (int i = 0; i < candCount; i++) candidates.add(in.readUTF());
                    HostVoiceNegotiator.INSTANCE.onResult(player, ok, transport, rttMs, failure, candidates);
                }
                case MSG_OFFER, MSG_READY -> {
                    // Loopback on integrated server: client packet received by server listener
                }
                case MSG_PUNCH -> {
                    int delayMs = in.readInt();
                    int candCount = in.readUnsignedShort();
                    List<String> candidates = new ArrayList<>(candCount);
                    for (int i = 0; i < candCount; i++) candidates.add(in.readUTF());
                    HostVoiceNegotiator.INSTANCE.onPunch(player, candidates, delayMs);
                }
                default -> E4allClient.LOGGER.warn("e4all voice: unknown server-side control message type 0x{}",
                        Integer.toHexString(type & 0xFF));
            }
        } catch (IOException e) {
            E4allClient.LOGGER.warn("e4all voice: malformed server-side control message", e);
        }
    }

    public static void handleClientPayload(byte[] data) {
        try {
            net.minecraft.client.Minecraft.getInstance().execute(() -> dispatchClientMessage(data));
        } catch (Throwable t) {
            E4allClient.LOGGER.warn("e4all voice: could not dispatch client voice control message", t);
            if (data != null && data.length > 0 && (data[0] == MSG_OFFER || data[0] == MSG_READY)) {
                ClientVoiceNegotiator.INSTANCE.onControlPayloadFailure();
            }
        }
    }

    public static void dispatchClientMessage(byte[] data) {
        if (data == null || data.length < 1) return;
        try {
            DataInputStream in = new DataInputStream(new ByteArrayInputStream(data));
            byte type = in.readByte();
            switch (type) {
                case MSG_OFFER -> {
                    byte transport = in.readByte();
                    String ticket = in.readUTF();
                    int candCount = in.readUnsignedShort();
                    List<String> candidates = new ArrayList<>(candCount);
                    for (int i = 0; i < candCount; i++) candidates.add(in.readUTF());
                    int failOrd = in.readByte();
                    VoiceFailure failure = failOrd >= 0 ? VoiceFailure.fromOrdinal(failOrd) : null;
                    ClientVoiceNegotiator.INSTANCE.onOffer(transport, ticket, candidates, failure);
                }
                case MSG_READY -> {
                    boolean ok = in.readBoolean();
                    byte transport = in.readByte();
                    int rttMs = in.readInt();
                    int failOrd = in.readByte();
                    VoiceFailure failure = failOrd >= 0 ? VoiceFailure.fromOrdinal(failOrd) : null;
                    ClientVoiceNegotiator.INSTANCE.onReady(ok, transport, rttMs, failure);
                }
                case MSG_RETRY_REQUEST -> {
                    ClientVoiceNegotiator.INSTANCE.retry();
                }
                case MSG_HELLO, MSG_RESULT, MSG_PUNCH -> {
                    // Loopback on integrated server: host received own broadcast/client message
                }
                default -> E4allClient.LOGGER.warn("e4all voice: unknown client-side control message type 0x{}",
                        Integer.toHexString(type & 0xFF));
            }
        } catch (IOException e) {
            E4allClient.LOGGER.warn("e4all voice: malformed client-side control message", e);
            if (data[0] == MSG_OFFER || data[0] == MSG_READY) {
                ClientVoiceNegotiator.INSTANCE.onControlPayloadFailure();
            }
        }
    }

    public static void sendToPlayer(ServerPlayer player, byte[] data) {
        try {
            if (VoiceControlPayload.sendClientboundForge(player, data)) {
                return;
            }
            if (VoiceControlPayload.sendClientboundFabric(player, data)) {
                return;
            }
            PacketHelper.sendClientbound(player, VoiceControlPayload.channel(), data);
        } catch (Throwable t) {
            E4allClient.LOGGER.warn("e4all voice: failed to send voice control to player {}", player.getScoreboardName(), t);
        }
    }

    public static void sendToServer(byte[] data) {
        try {
            if (VoiceControlPayload.sendServerboundForge(data)) {
                return;
            }
            if (VoiceControlPayload.sendServerboundFabric(data)) {
                return;
            }
            Connection conn = Mirror.getClientConnection();
            if (conn == null) return;
            PacketHelper.sendServerbound(conn, VoiceControlPayload.channel(), data);
        } catch (Throwable t) {
            E4allClient.LOGGER.warn("e4all voice: failed to send voice control to server", t);
        }
    }

    @FunctionalInterface
    private interface MemberReader<R> {
        R read(Object target) throws Throwable;
    }

    private static final ClassValue<MemberReader<ServerPlayer>> PLAYER_FROM_LISTENER = new ClassValue<>() {
        @Override
        protected MemberReader<ServerPlayer> computeValue(Class<?> type) {
            MemberReader<ServerPlayer> reader = resolveFieldOrMethod(type, ServerPlayer.class,
                    new String[]{"player", "field_14898", "f_9712_"}, true);
            return reader != null ? reader : target -> null;
        }
    };

    private static final ClassValue<MemberReader<Connection>> CONNECTION_FROM_LISTENER = new ClassValue<>() {
        @Override
        protected MemberReader<Connection> computeValue(Class<?> type) {
            MemberReader<Connection> reader = resolveFieldOrMethod(type, Connection.class, new String[0], true);
            return reader != null ? reader : target -> null;
        }
    };

    private static final ClassValue<MemberReader<MinecraftServer>> SERVER_FROM_PLAYER = new ClassValue<>() {
        @Override
        protected MemberReader<MinecraftServer> computeValue(Class<?> type) {
            MemberReader<MinecraftServer> reader = resolveFieldOrMethod(type, MinecraftServer.class,
                    new String[]{"server", "field_13995", "f_8924_"}, false);
            if (reader != null) return reader;
            for (String name : new String[]{"getServer", "method_5682"}) {
                try {
                    Method m = type.getMethod(name);
                    if (m.getParameterCount() == 0 && MinecraftServer.class.isAssignableFrom(m.getReturnType())) {
                        m.setAccessible(true);
                        return target -> (MinecraftServer) m.invoke(target);
                    }
                } catch (Throwable ignored) {}
            }
            reader = resolveFieldOrMethod(type, MinecraftServer.class, new String[0], false);
            return reader != null ? reader : target -> null;
        }
    };

    private static final ClassValue<MemberReader<MinecraftServer>> SERVER_FROM_LISTENER = new ClassValue<>() {
        @Override
        protected MemberReader<MinecraftServer> computeValue(Class<?> type) {
            MemberReader<MinecraftServer> reader = resolveFieldOrMethod(type, MinecraftServer.class,
                    new String[]{"server", "field_14896", "f_9711_"}, true);
            return reader != null ? reader : target -> null;
        }
    };

    @SuppressWarnings("unchecked")
    private static <T> MemberReader<T> resolveFieldOrMethod(Class<?> type, Class<T> targetType,
                                                            String[] preferredFieldNames, boolean allowMethodFallback) {
        for (String fieldName : preferredFieldNames) {
            Field f = findField(type, fieldName);
            if (f != null && targetType.isAssignableFrom(f.getType())) {
                f.setAccessible(true);
                return target -> (T) f.get(target);
            }
        }
        Class<?> c = type;
        while (c != null && c != Object.class) {
            for (Field f : c.getDeclaredFields()) {
                if (targetType.isAssignableFrom(f.getType())) {
                    f.setAccessible(true);
                    return target -> (T) f.get(target);
                }
            }
            c = c.getSuperclass();
        }
        if (allowMethodFallback) {
            for (Method m : type.getMethods()) {
                if (m.getParameterCount() == 0 && targetType.isAssignableFrom(m.getReturnType())) {
                    m.setAccessible(true);
                    return target -> (T) m.invoke(target);
                }
            }
        }
        return null;
    }

    public static ServerPlayer extractServerPlayer(Object listener) {
        if (listener == null) return null;
        if (listener instanceof ServerPlayer sp) return sp;
        try {
            ServerPlayer sp = PLAYER_FROM_LISTENER.get(listener.getClass()).read(listener);
            if (sp != null) return sp;
        } catch (Throwable ignored) {}
        try {
            Connection conn = getConnectionFromListener(listener);
            if (conn != null) {
                MinecraftServer s = extractServerFromListener(listener);
                if (s != null) {
                    for (ServerPlayer sp : s.getPlayerList().getPlayers()) {
                        if (sp.connection != null && (sp.connection == listener || getConnectionFromListener(sp.connection) == conn)) {
                            return sp;
                        }
                    }
                }
            }
        } catch (Throwable ignored) {}
        return null;
    }

    public static Connection getConnectionFromListener(Object listener) {
        if (listener == null) return null;
        if (listener instanceof Connection cn) return cn;
        try {
            return CONNECTION_FROM_LISTENER.get(listener.getClass()).read(listener);
        } catch (Throwable ignored) {
            return null;
        }
    }

    // server field is public on old versions and private on 26.x
    public static MinecraftServer extractServer(ServerPlayer player) {
        if (player == null) return null;
        try {
            return SERVER_FROM_PLAYER.get(player.getClass()).read(player);
        } catch (Throwable ignored) {
            return null;
        }
    }

    public static MinecraftServer extractServerFromListener(Object listener) {
        if (listener == null) return null;
        try {
            return SERVER_FROM_LISTENER.get(listener.getClass()).read(listener);
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static Field findField(Class<?> clazz, String name) {
        Class<?> c = clazz;
        while (c != null && c != Object.class) {
            try {
                return c.getDeclaredField(name);
            } catch (NoSuchFieldException ignored) {}
            c = c.getSuperclass();
        }
        return null;
    }
}
