package link.e4all.p2p;

import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLSocket;
import javax.net.ssl.SSLSocketFactory;
import java.io.ByteArrayOutputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.Base64;
import java.util.Locale;
import java.util.concurrent.atomic.AtomicBoolean;

public final class LegacyWebSocketClient implements AutoCloseable {
    private static final int MAX_MESSAGE_BYTES = 256 * 1024;
    private static final String WS_MAGIC_GUID = "258EAFA5-E914-47DA-95CA-C5AB0DC85B11";
    private static final SecureRandom RNG = new SecureRandom();

    public interface Listener {
        void onOpen(LegacyWebSocketClient client);
        void onText(LegacyWebSocketClient client, String text);
        void onClose(LegacyWebSocketClient client, int statusCode, String reason);
        void onError(LegacyWebSocketClient client, Throwable error);
    }

    public static final class HandshakeException extends IOException {
        public final int httpStatus;

        public HandshakeException(int httpStatus, String message) {
            super(message);
            this.httpStatus = httpStatus;
        }
    }

    private final Socket socket;
    private final InputStream in;
    private final OutputStream out;
    private final Object writeLock = new Object();
    private final AtomicBoolean closed = new AtomicBoolean(false);
    private volatile Listener listener;

    private LegacyWebSocketClient(Socket socket, InputStream in, OutputStream out) {
        this.socket = socket;
        this.in = in;
        this.out = out;
    }

    public static LegacyWebSocketClient connect(URI uri, int connectTimeoutMs, boolean useInsecureTLS, Listener listener) throws Exception {
        if (uri == null) {
            throw new IllegalArgumentException("WebSocket URI is null");
        }
        String scheme = uri.getScheme() == null ? "" : uri.getScheme().toLowerCase(Locale.ROOT);
        boolean tls;
        if ("wss".equals(scheme)) {
            tls = true;
        } else if ("ws".equals(scheme)) {
            tls = false;
        } else {
            throw new IllegalArgumentException("Unsupported WebSocket scheme: " + scheme);
        }
        String host = uri.getHost();
        if (host == null || host.isEmpty()) {
            throw new IllegalArgumentException("WebSocket host is missing: " + uri);
        }
        int port = uri.getPort() > 0 ? uri.getPort() : (tls ? 443 : 80);
        String path = uri.getRawPath();
        if (path == null || path.isEmpty()) {
            path = "/";
        }
        if (uri.getRawQuery() != null && !uri.getRawQuery().isEmpty()) {
            path = path + "?" + uri.getRawQuery();
        }

        Socket raw = new Socket();
        raw.connect(new InetSocketAddress(host, port), Math.max(500, connectTimeoutMs));
        raw.setSoTimeout(0);
        raw.setTcpNoDelay(true);
        Socket transport = raw;
        if (tls) {
            SSLSocketFactory factory;
            if (useInsecureTLS) {
                SSLContext ctx = LegacySignalingClient.createInsecureSslContext();
                factory = ctx.getSocketFactory();
            } else {
                factory = (SSLSocketFactory) SSLSocketFactory.getDefault();
            }
            SSLSocket ssl = (SSLSocket) factory.createSocket(raw, host, port, true);
            ssl.setSoTimeout(0);
            ssl.startHandshake();
            transport = ssl;
        }

        InputStream in = transport.getInputStream();
        OutputStream out = transport.getOutputStream();

        byte[] keyBytes = new byte[16];
        RNG.nextBytes(keyBytes);
        String wsKey = Base64.getEncoder().encodeToString(keyBytes);
        String hostHeader = (port == 80 && !tls) || (port == 443 && tls) ? host : host + ":" + port;

        String request = "GET " + path + " HTTP/1.1\r\n"
                + "Host: " + hostHeader + "\r\n"
                + "Upgrade: websocket\r\n"
                + "Connection: Upgrade\r\n"
                + "Sec-WebSocket-Key: " + wsKey + "\r\n"
                + "Sec-WebSocket-Version: 13\r\n"
                + "\r\n";
        out.write(request.getBytes(StandardCharsets.ISO_8859_1));
        out.flush();

        // Read HTTP response headers line by line with a handshake timeout.
        transport.setSoTimeout(Math.max(1_000, connectTimeoutMs));
        String statusLine = readHeaderLine(in);
        if (statusLine == null || statusLine.isEmpty()) {
            safeClose(transport);
            throw new HandshakeException(-1, "Empty WebSocket handshake response");
        }
        int statusCode = parseHttpStatus(statusLine);
        String acceptHeader = null;
        while (true) {
            String line = readHeaderLine(in);
            if (line == null || line.isEmpty()) {
                break;
            }
            int colon = line.indexOf(':');
            if (colon > 0) {
                String name = line.substring(0, colon).trim().toLowerCase(Locale.ROOT);
                if ("sec-websocket-accept".equals(name)) {
                    acceptHeader = line.substring(colon + 1).trim();
                }
            }
        }
        if (statusCode != 101) {
            safeClose(transport);
            throw new HandshakeException(statusCode, "WebSocket upgrade rejected with HTTP " + statusCode);
        }
        String expectedAccept = computeAcceptKey(wsKey);
        if (!expectedAccept.equals(acceptHeader)) {
            safeClose(transport);
            throw new HandshakeException(101, "Invalid Sec-WebSocket-Accept header");
        }
        transport.setSoTimeout(0);

        LegacyWebSocketClient client = new LegacyWebSocketClient(transport, in, out);
        client.listener = listener;
        Thread reader = new Thread(client::readLoop, "e4all-legacy-ws-reader");
        reader.setDaemon(true);
        if (listener != null) {
            listener.onOpen(client);
        }
        reader.start();
        return client;
    }

    public boolean isOpen() {
        return !closed.get() && !socket.isClosed();
    }

    public void sendText(String text) throws IOException {
        byte[] payload = (text == null ? "" : text).getBytes(StandardCharsets.UTF_8);
        sendFrame(0x1, payload);
    }

    public void sendPing(byte[] payload) throws IOException {
        sendFrame(0x9, payload == null ? new byte[0] : payload);
    }

    public void sendPong(byte[] payload) throws IOException {
        sendFrame(0xA, payload == null ? new byte[0] : payload);
    }

    public void sendClose(int code, String reason) {
        if (!closed.compareAndSet(false, true)) {
            return;
        }
        try {
            byte[] reasonBytes = reason == null ? new byte[0] : reason.getBytes(StandardCharsets.UTF_8);
            byte[] payload = new byte[2 + reasonBytes.length];
            payload[0] = (byte) ((code >> 8) & 0xFF);
            payload[1] = (byte) (code & 0xFF);
            System.arraycopy(reasonBytes, 0, payload, 2, reasonBytes.length);
            sendFrame(0x8, payload);
        } catch (Throwable ignored) {
        } finally {
            safeClose(socket);
        }
    }

    @Override
    public void close() {
        sendClose(1000, "session closed");
    }

    private void sendFrame(int opcode, byte[] payload) throws IOException {
        synchronized (writeLock) {
            byte[] mask = new byte[4];
            RNG.nextBytes(mask);
            out.write(0x80 | (opcode & 0x0F));
            int len = payload.length;
            if (len <= 125) {
                out.write(0x80 | len);
            } else if (len <= 65535) {
                out.write(0x80 | 126);
                out.write((len >> 8) & 0xFF);
                out.write(len & 0xFF);
            } else {
                out.write(0x80 | 127);
                long longLen = len;
                for (int i = 7; i >= 0; i--) {
                    out.write((int) ((longLen >> (i * 8)) & 0xFF));
                }
            }
            out.write(mask);
            byte[] masked = new byte[len];
            for (int i = 0; i < len; i++) {
                masked[i] = (byte) (payload[i] ^ mask[i & 3]);
            }
            out.write(masked);
            out.flush();
        }
    }

    private void readLoop() {
        ByteArrayOutputStream fragmentBuffer = null;
        int closeCode = 1006;
        String closeReason = "";
        try {
            while (!closed.get()) {
                int b0 = in.read();
                if (b0 < 0) {
                    closeCode = 1006;
                    break;
                }
                int b1 = in.read();
                if (b1 < 0) {
                    closeCode = 1006;
                    break;
                }
                boolean fin = (b0 & 0x80) != 0;
                int opcode = b0 & 0x0F;
                boolean masked = (b1 & 0x80) != 0;
                long len = b1 & 0x7F;
                if (len == 126) {
                    len = readUnsignedShort(in);
                } else if (len == 127) {
                    len = readLong(in);
                }
                if (len < 0 || len > MAX_MESSAGE_BYTES) {
                    throw new IOException("WebSocket frame too large: " + len);
                }
                byte[] mask = null;
                if (masked) {
                    mask = readExact(in, 4);
                }
                byte[] payload = readExact(in, (int) len);
                if (masked && mask != null) {
                    for (int i = 0; i < payload.length; i++) {
                        payload[i] = (byte) (payload[i] ^ mask[i & 3]);
                    }
                }

                if (opcode == 0x8) {
                    if (payload.length >= 2) {
                        closeCode = ((payload[0] & 0xFF) << 8) | (payload[1] & 0xFF);
                        if (payload.length > 2) {
                            closeReason = new String(payload, 2, payload.length - 2, StandardCharsets.UTF_8);
                        }
                    } else {
                        closeCode = 1000;
                    }
                    break;
                } else if (opcode == 0x9) {
                    try {
                        sendPong(payload);
                    } catch (Throwable ignored) {
                    }
                } else if (opcode == 0xA) {
                    // Pong received
                } else if (opcode == 0x1 || opcode == 0x0) {
                    if (opcode == 0x1 && fin && fragmentBuffer == null) {
                        dispatchText(new String(payload, StandardCharsets.UTF_8));
                    } else {
                        if (fragmentBuffer == null) {
                            fragmentBuffer = new ByteArrayOutputStream();
                        }
                        if (fragmentBuffer.size() + payload.length > MAX_MESSAGE_BYTES) {
                            throw new IOException("Fragmented WebSocket message too large");
                        }
                        fragmentBuffer.write(payload);
                        if (fin) {
                            String full = new String(fragmentBuffer.toByteArray(), StandardCharsets.UTF_8);
                            fragmentBuffer = null;
                            dispatchText(full);
                        }
                    }
                }
            }
        } catch (Throwable t) {
            if (!closed.get()) {
                Listener l = listener;
                if (l != null) {
                    l.onError(this, t);
                }
            }
        } finally {
            boolean newlyClosed = closed.compareAndSet(false, true);
            safeClose(socket);
            if (newlyClosed) {
                Listener l = listener;
                if (l != null) {
                    l.onClose(this, closeCode, closeReason);
                }
            } else {
                Listener l = listener;
                if (l != null) {
                    l.onClose(this, closeCode, closeReason);
                }
            }
        }
    }

    private void dispatchText(String text) {
        Listener l = listener;
        if (l != null && !closed.get()) {
            l.onText(this, text);
        }
    }

    private static String readHeaderLine(InputStream in) throws IOException {
        ByteArrayOutputStream buf = new ByteArrayOutputStream();
        int prev = -1;
        while (true) {
            int b = in.read();
            if (b < 0) {
                return buf.size() == 0 ? null : new String(buf.toByteArray(), StandardCharsets.ISO_8859_1);
            }
            if (b == '\n') {
                byte[] arr = buf.toByteArray();
                int len = (prev == '\r' && arr.length > 0) ? arr.length - 1 : arr.length;
                return new String(arr, 0, len, StandardCharsets.ISO_8859_1);
            }
            if (buf.size() >= 8192) {
                throw new IOException("WebSocket handshake header line too long");
            }
            buf.write(b);
            prev = b;
        }
    }

    private static int parseHttpStatus(String statusLine) {
        String[] parts = statusLine.trim().split("\\s+");
        if (parts.length < 2) {
            return -1;
        }
        try {
            return Integer.parseInt(parts[1]);
        } catch (NumberFormatException ignored) {
            return -1;
        }
    }

    private static String computeAcceptKey(String key) throws Exception {
        MessageDigest sha1 = MessageDigest.getInstance("SHA-1");
        byte[] digest = sha1.digest((key + WS_MAGIC_GUID).getBytes(StandardCharsets.ISO_8859_1));
        return Base64.getEncoder().encodeToString(digest);
    }

    private static int readUnsignedShort(InputStream in) throws IOException {
        int hi = in.read();
        int lo = in.read();
        if ((hi | lo) < 0) {
            throw new EOFException();
        }
        return (hi << 8) | lo;
    }

    private static long readLong(InputStream in) throws IOException {
        long val = 0L;
        for (int i = 0; i < 8; i++) {
            int b = in.read();
            if (b < 0) {
                throw new EOFException();
            }
            val = (val << 8) | (b & 0xFFL);
        }
        return val;
    }

    private static byte[] readExact(InputStream in, int length) throws IOException {
        byte[] data = new byte[length];
        int offset = 0;
        while (offset < length) {
            int read = in.read(data, offset, length - offset);
            if (read < 0) {
                throw new EOFException();
            }
            offset += read;
        }
        return data;
    }

    private static void safeClose(Socket socket) {
        if (socket != null) {
            try {
                socket.close();
            } catch (Throwable ignored) {
            }
        }
    }
}
