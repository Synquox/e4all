package link.e4all.p2p;

import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.Inet4Address;
import java.net.Inet6Address;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.SocketTimeoutException;
import java.nio.ByteBuffer;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

public final class StunClient {
    private static final int BINDING_REQUEST = 0x0001;
    private static final int BINDING_RESPONSE = 0x0101;
    private static final int MAGIC_COOKIE = 0x2112A442;
    private static final int ATTR_MAPPED_ADDRESS = 0x0001;
    private static final int ATTR_XOR_MAPPED_ADDRESS = 0x0020;
    private static final int HEADER_LEN = 20;
    private static final SecureRandom RANDOM = new SecureRandom();

    private StunClient() {}

    public record StunServer(String host, int port) {
        public static StunServer parse(String raw) {
            if (raw == null || raw.isBlank()) return null;
            String s = raw.trim();
            if (s.startsWith("http://") || s.startsWith("https://") || s.startsWith("ws://") || s.startsWith("wss://")) {
                // stun needs udp, not http/ws
                return null;
            }
            if (s.startsWith("stun:")) {
                s = s.substring(5);
            }
            int port = 3478;
            String host = s;
            if (s.startsWith("[")) {
                int close = s.indexOf(']');
                if (close < 0) return null;
                host = s.substring(1, close);
                if (close + 1 < s.length() && s.charAt(close + 1) == ':') {
                    port = parsePort(s.substring(close + 2), 3478);
                }
            } else {
                int colon = s.lastIndexOf(':');
                if (colon > 0) {
                    host = s.substring(0, colon);
                    port = parsePort(s.substring(colon + 1), 3478);
                }
            }
            if (host.isBlank() || port <= 0 || port > 65535) return null;
            return new StunServer(host, port);
        }

        private static int parsePort(String raw, int fallback) {
            try {
                int p = Integer.parseInt(raw.trim());
                return (p > 0 && p <= 65535) ? p : fallback;
            } catch (NumberFormatException ignored) {
                return fallback;
            }
        }
    }

    public static List<StunServer> parseServerList(String csv) {
        List<StunServer> out = new ArrayList<>();
        if (csv == null || csv.isBlank()) return out;
        for (String part : csv.split(",")) {
            StunServer parsed = StunServer.parse(part);
            if (parsed != null) {
                out.add(parsed);
            }
        }
        return out;
    }

    public static DirectCandidate discoverReflexive(List<StunServer> servers, int timeoutMs) {
        if (servers == null || servers.isEmpty()) {
            return null;
        }
        int effectiveTimeout = Math.max(300, Math.min(timeoutMs, 5000));
        for (StunServer server : servers) {
            DirectCandidate candidate = queryServer(server, effectiveTimeout);
            if (candidate != null) {
                return candidate;
            }
        }
        return null;
    }

    public static DirectCandidate queryServer(StunServer server, int timeoutMs) {
        if (server == null) return null;
        try (DatagramSocket socket = new DatagramSocket()) {
            socket.setSoTimeout(timeoutMs);
            byte[] txId = new byte[12];
            RANDOM.nextBytes(txId);
            byte[] request = buildBindingRequest(txId);
            InetAddress remote = InetAddress.getByName(server.host());
            socket.send(new DatagramPacket(request, request.length, new InetSocketAddress(remote, server.port())));
            byte[] buf = new byte[512];
            DatagramPacket response = new DatagramPacket(buf, buf.length);
            socket.receive(response);
            InetSocketAddress mapped = parseBindingResponse(buf, response.getLength(), txId);
            if (mapped != null) {
                return DirectCandidate.address(DirectCandidate.CandidateType.IPV4_STUN, mapped.getAddress(), mapped.getPort(), null);
            }
        } catch (SocketTimeoutException ignored) {
            return null;
        } catch (Throwable ignored) {
            return null;
        }
        return null;
    }

    static byte[] buildBindingRequest(byte[] txId) {
        if (txId == null || txId.length != 12) {
            throw new IllegalArgumentException("STUN transaction ID must be 12 bytes");
        }
        ByteBuffer buf = ByteBuffer.allocate(HEADER_LEN);
        buf.putShort((short) BINDING_REQUEST);
        buf.putShort((short) 0);
        buf.putInt(MAGIC_COOKIE);
        buf.put(txId);
        return buf.array();
    }

    static InetSocketAddress parseBindingResponse(byte[] data, int length, byte[] expectedTxId) {
        if (data == null || length < HEADER_LEN || expectedTxId == null || expectedTxId.length != 12) {
            return null;
        }
        ByteBuffer buf = ByteBuffer.wrap(data, 0, length);
        int msgType = buf.getShort() & 0xFFFF;
        int msgLen = buf.getShort() & 0xFFFF;
        int cookie = buf.getInt();
        if (msgType != BINDING_RESPONSE || cookie != MAGIC_COOKIE) {
            return null;
        }
        byte[] txId = new byte[12];
        buf.get(txId);
        if (!Arrays.equals(txId, expectedTxId)) {
            return null;
        }
        int end = Math.min(length, HEADER_LEN + msgLen);
        InetSocketAddress fallbackMapped = null;
        while (buf.position() + 4 <= end) {
            int attrType = buf.getShort() & 0xFFFF;
            int attrLen = buf.getShort() & 0xFFFF;
            int attrStart = buf.position();
            if (attrStart + attrLen > end) {
                break;
            }
            if (attrType == ATTR_XOR_MAPPED_ADDRESS) {
                InetSocketAddress parsed = parseAddressAttr(data, attrStart, attrLen, true, txId);
                if (parsed != null) return parsed;
            } else if (attrType == ATTR_MAPPED_ADDRESS && fallbackMapped == null) {
                fallbackMapped = parseAddressAttr(data, attrStart, attrLen, false, txId);
            }
            int padded = (attrLen + 3) & ~3;
            buf.position(Math.min(end, attrStart + padded));
        }
        return fallbackMapped;
    }

    private static InetSocketAddress parseAddressAttr(byte[] data, int start, int len, boolean xor, byte[] txId) {
        if (len < 8) return null;
        int family = data[start + 1] & 0xFF;
        int port = ((data[start + 2] & 0xFF) << 8) | (data[start + 3] & 0xFF);
        if (xor) {
            port ^= (MAGIC_COOKIE >>> 16) & 0xFFFF;
        }
        if (family == 0x01 && len >= 8) {
            byte[] ip = new byte[4];
            System.arraycopy(data, start + 4, ip, 0, 4);
            if (xor) {
                ip[0] ^= (byte) ((MAGIC_COOKIE >>> 24) & 0xFF);
                ip[1] ^= (byte) ((MAGIC_COOKIE >>> 16) & 0xFF);
                ip[2] ^= (byte) ((MAGIC_COOKIE >>> 8) & 0xFF);
                ip[3] ^= (byte) (MAGIC_COOKIE & 0xFF);
            }
            try {
                InetAddress addr = Inet4Address.getByAddress(ip);
                return new InetSocketAddress(addr, port);
            } catch (Throwable ignored) {
                return null;
            }
        } else if (family == 0x02 && len >= 20) {
            byte[] ip = new byte[16];
            System.arraycopy(data, start + 4, ip, 0, 16);
            if (xor) {
                byte[] mask = new byte[16];
                ByteBuffer.wrap(mask).putInt(MAGIC_COOKIE).put(txId);
                for (int i = 0; i < 16; i++) {
                    ip[i] ^= mask[i];
                }
            }
            try {
                InetAddress addr = Inet6Address.getByAddress(ip);
                return new InetSocketAddress(addr, port);
            } catch (Throwable ignored) {
                return null;
            }
        }
        return null;
    }
}
