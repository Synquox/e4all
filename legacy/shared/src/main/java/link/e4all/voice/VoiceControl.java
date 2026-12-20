package link.e4all.voice;

import org.tinylog.Logger;
import org.tinylog.TaggedLogger;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

// Voice control signaling codec and dispatcher over e4all:voice
public final class VoiceControl {
    private static final TaggedLogger LOGGER = Logger.tag("e4all_legacy");
    public static final String CHANNEL_ID = "e4all:voice";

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
                for (String c : candidates) {
                    out.writeUTF(c);
                }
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
                for (String c : candidates) {
                    out.writeUTF(c);
                }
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
                for (String c : candidates) {
                    out.writeUTF(c);
                }
            }
            out.flush();
            return bos.toByteArray();
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    public static void handleServerPayload(final UUID playerUuid, final String playerName, final byte[] data) {
        if (playerUuid == null || data == null || data.length < 1) {
            return;
        }
        try {
            VoicePlatform.get().runOnServer(() -> {
                try {
                    dispatchServerMessage(playerUuid, playerName, data);
                } catch (Throwable t) {
                    LOGGER.warn(t, "e4all voice: control message dispatch failed for {}", playerName);
                }
            });
        } catch (Throwable t) {
            LOGGER.warn(t, "e4all voice: could not dispatch server voice control message for {}", playerName);
        }
    }

    public static void dispatchServerMessage(UUID playerUuid, String playerName, byte[] data) {
        if (playerUuid == null || data == null || data.length < 1) {
            return;
        }
        try {
            DataInputStream in = new DataInputStream(new ByteArrayInputStream(data));
            byte type = in.readByte();
            switch (type) {
                case MSG_HELLO: {
                    boolean hasVoiceClient = in.readBoolean();
                    HostVoiceNegotiator.INSTANCE.onHello(playerUuid, playerName, hasVoiceClient);
                    break;
                }
                case MSG_RESULT: {
                    boolean ok = in.readBoolean();
                    byte transport = in.readByte();
                    int rttMs = in.readInt();
                    int failOrd = in.readByte();
                    VoiceFailure failure = failOrd >= 0 ? VoiceFailure.fromOrdinal(failOrd) : null;
                    int candCount = in.readUnsignedShort();
                    List<String> candidates = new ArrayList<String>(candCount);
                    for (int i = 0; i < candCount; i++) {
                        candidates.add(in.readUTF());
                    }
                    HostVoiceNegotiator.INSTANCE.onResult(playerUuid, playerName, ok, transport, rttMs, failure, candidates);
                    break;
                }
                case MSG_OFFER:
                case MSG_READY:
                    // Loopback on integrated server: client packet received by server listener
                    break;
                case MSG_PUNCH: {
                    int delayMs = in.readInt();
                    int candCount = in.readUnsignedShort();
                    List<String> candidates = new ArrayList<String>(candCount);
                    for (int i = 0; i < candCount; i++) {
                        candidates.add(in.readUTF());
                    }
                    HostVoiceNegotiator.INSTANCE.onPunch(playerUuid, playerName, candidates, delayMs);
                    break;
                }
                default:
                    LOGGER.warn("e4all voice: unknown server-side control message type 0x{}",
                            Integer.toHexString(type & 0xFF));
                    break;
            }
        } catch (IOException e) {
            LOGGER.warn(e, "e4all voice: malformed server-side control message");
        }
    }

    public static void handleClientPayload(final byte[] data) {
        try {
            VoicePlatform.get().runOnClient(() -> dispatchClientMessage(data));
        } catch (Throwable t) {
            LOGGER.warn(t, "e4all voice: could not dispatch client voice control message");
            if (data != null && data.length > 0 && (data[0] == MSG_OFFER || data[0] == MSG_READY)) {
                ClientVoiceNegotiator.INSTANCE.onControlPayloadFailure();
            }
        }
    }

    public static void dispatchClientMessage(byte[] data) {
        if (data == null || data.length < 1) {
            return;
        }
        try {
            DataInputStream in = new DataInputStream(new ByteArrayInputStream(data));
            byte type = in.readByte();
            switch (type) {
                case MSG_OFFER: {
                    byte transport = in.readByte();
                    String ticket = in.readUTF();
                    int candCount = in.readUnsignedShort();
                    List<String> candidates = new ArrayList<String>(candCount);
                    for (int i = 0; i < candCount; i++) {
                        candidates.add(in.readUTF());
                    }
                    int failOrd = in.readByte();
                    VoiceFailure failure = failOrd >= 0 ? VoiceFailure.fromOrdinal(failOrd) : null;
                    ClientVoiceNegotiator.INSTANCE.onOffer(transport, ticket, candidates, failure);
                    break;
                }
                case MSG_READY: {
                    boolean ok = in.readBoolean();
                    byte transport = in.readByte();
                    int rttMs = in.readInt();
                    int failOrd = in.readByte();
                    VoiceFailure failure = failOrd >= 0 ? VoiceFailure.fromOrdinal(failOrd) : null;
                    ClientVoiceNegotiator.INSTANCE.onReady(ok, transport, rttMs, failure);
                    break;
                }
                case MSG_RETRY_REQUEST:
                    ClientVoiceNegotiator.INSTANCE.retry();
                    break;
                case MSG_HELLO:
                case MSG_RESULT:
                case MSG_PUNCH:
                    // Loopback on integrated server: host received own broadcast/client message
                    break;
                default:
                    LOGGER.warn("e4all voice: unknown client-side control message type 0x{}",
                            Integer.toHexString(type & 0xFF));
                    break;
            }
        } catch (IOException e) {
            LOGGER.warn(e, "e4all voice: malformed client-side control message");
            if (data[0] == MSG_OFFER || data[0] == MSG_READY) {
                ClientVoiceNegotiator.INSTANCE.onControlPayloadFailure();
            }
        }
    }

    public static void sendToPlayer(UUID playerUuid, byte[] data) {
        try {
            VoicePlatform.get().sendControlToPlayer(playerUuid, data);
        } catch (Throwable t) {
            LOGGER.warn(t, "e4all voice: failed to send voice control to player {}", playerUuid);
        }
    }

    public static void sendToServer(byte[] data) {
        try {
            VoicePlatform.get().sendControlToServer(data);
        } catch (Throwable t) {
            LOGGER.warn(t, "e4all voice: failed to send voice control to server");
        }
    }
}
