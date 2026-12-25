package link.e4all.auth;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.Arrays;

public final class PasswordHandshake {
    public static final byte[] MAGIC = {'E', '4', 'A', 'U', 'T', 'H', '0', '1'};
    public static final int VERSION = 1;
    public static final int HEADER_LEN = MAGIC.length + 4;
    public static final int NONCE_LEN = 16;
    public static final int RESPONSE_LEN = 32;
    public static final int MAX_PAYLOAD = 64;

    public static final int TYPE_CHALLENGE = 1;
    public static final int TYPE_RESPONSE = 2;
    public static final int TYPE_OK = 3;
    public static final int TYPE_FAIL = 4;
    public static final int TYPE_HELLO = 5;

    public static final int FAIL_BAD_PASSWORD = 1;
    public static final int FAIL_PROTOCOL = 2;
    public static final int FAIL_RATE_LIMITED = 3;

    private static final SecureRandom RANDOM = new SecureRandom();
    private static final byte[] KEY_SALT = "e4all-password-auth-v1\u0000".getBytes(StandardCharsets.UTF_8);

    private PasswordHandshake() {}

    public static byte[] newNonce() {
        byte[] nonce = new byte[NONCE_LEN];
        RANDOM.nextBytes(nonce);
        return nonce;
    }

    public static byte[] encodeFrame(int type, byte[] payload) {
        byte[] body = payload == null ? new byte[0] : payload;
        if (body.length > MAX_PAYLOAD) {
            throw new IllegalArgumentException("auth payload too large");
        }
        ByteArrayOutputStream out = new ByteArrayOutputStream(HEADER_LEN + body.length);
        out.writeBytes(MAGIC);
        out.write(VERSION & 0xff);
        out.write(type & 0xff);
        out.write((body.length >>> 8) & 0xff);
        out.write(body.length & 0xff);
        out.writeBytes(body);
        return out.toByteArray();
    }

    public static byte[] frameChallenge(byte[] nonce) {
        return encodeFrame(TYPE_CHALLENGE, nonce);
    }

    public static byte[] frameResponse(byte[] response) {
        return encodeFrame(TYPE_RESPONSE, response);
    }

    public static byte[] frameOk() {
        return encodeFrame(TYPE_OK, new byte[0]);
    }

    public static byte[] frameFail(int reason) {
        return encodeFrame(TYPE_FAIL, new byte[]{(byte) reason});
    }

    // quinn/iroh acceptBi() waits for at least one frame from the peer, send this so we don't stall for 10s
    public static byte[] frameHello() {
        return encodeFrame(TYPE_HELLO, new byte[0]);
    }

    public static boolean looksLikeAuthMagic(byte[] prefix) {
        if (prefix == null || prefix.length < MAGIC.length) return false;
        for (int i = 0; i < MAGIC.length; i++) {
            if (prefix[i] != MAGIC[i]) return false;
        }
        return true;
    }

    public static byte[] responseFor(char[] password, byte[] nonce) {
        if (password == null || password.length == 0) {
            throw new IllegalArgumentException("password is empty");
        }
        if (nonce == null || nonce.length != NONCE_LEN) {
            throw new IllegalArgumentException("invalid nonce");
        }
        byte[] passwordBytes = utf8Bytes(password);
        byte[] keyBytes = null;
        try {
            MessageDigest sha = MessageDigest.getInstance("SHA-256");
            sha.update(KEY_SALT);
            sha.update(passwordBytes);
            keyBytes = sha.digest();
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(keyBytes, "HmacSHA256"));
            return mac.doFinal(nonce);
        } catch (Throwable t) {
            throw new IllegalStateException("credential hashing unavailable", t);
        } finally {
            Arrays.fill(passwordBytes, (byte) 0);
            if (keyBytes != null) Arrays.fill(keyBytes, (byte) 0);
        }
    }

    private static byte[] utf8Bytes(char[] password) {
        java.nio.ByteBuffer encoded = StandardCharsets.UTF_8.encode(java.nio.CharBuffer.wrap(password));
        byte[] out = new byte[encoded.remaining()];
        encoded.get(out);
        if (encoded.hasArray()) {
            Arrays.fill(encoded.array(), (byte) 0);
        }
        return out;
    }

    public static boolean constantTimeEquals(byte[] expected, byte[] actual) {
        if (expected == null || actual == null) return false;
        return MessageDigest.isEqual(expected, actual);
    }

    public static int failReason(byte[] payload) {
        return payload != null && payload.length > 0 ? (payload[0] & 0xff) : FAIL_BAD_PASSWORD;
    }
}
