package link.e4all.auth;

import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.util.Arrays;

import static org.junit.jupiter.api.Assertions.*;

class PasswordAuthTest {

    @Test
    void frameLayoutMatchesProtocolHeader() {
        byte[] payload = {1, 2, 3, 4};
        byte[] frame = PasswordHandshake.encodeFrame(PasswordHandshake.TYPE_RESPONSE, payload);
        assertEquals(PasswordHandshake.HEADER_LEN + payload.length, frame.length);
        assertTrue(PasswordHandshake.looksLikeAuthMagic(frame));
        assertEquals(PasswordHandshake.VERSION, frame[8] & 0xff);
        assertEquals(PasswordHandshake.TYPE_RESPONSE, frame[9] & 0xff);
        assertEquals(payload.length, ((frame[10] & 0xff) << 8) | (frame[11] & 0xff));
        assertArrayEquals(payload, Arrays.copyOfRange(frame, PasswordHandshake.HEADER_LEN, frame.length));
    }

    @Test
    void frameRejectsOversizedPayload() {
        byte[] tooBig = new byte[PasswordHandshake.MAX_PAYLOAD + 1];
        assertThrows(IllegalArgumentException.class,
                () -> PasswordHandshake.encodeFrame(PasswordHandshake.TYPE_CHALLENGE, tooBig));
    }

    @Test
    void helperFramesCarryExpectedTypesAndLengths() {
        byte[] nonce = PasswordHandshake.newNonce();
        assertEquals(PasswordHandshake.NONCE_LEN, nonce.length);

        byte[] challenge = PasswordHandshake.frameChallenge(nonce);
        assertEquals(PasswordHandshake.TYPE_CHALLENGE, challenge[9] & 0xff);
        assertEquals(PasswordHandshake.NONCE_LEN, challenge[11] & 0xff);

        byte[] ok = PasswordHandshake.frameOk();
        assertEquals(PasswordHandshake.HEADER_LEN, ok.length);
        assertEquals(PasswordHandshake.TYPE_OK, ok[9] & 0xff);

        byte[] hello = PasswordHandshake.frameHello();
        assertEquals(PasswordHandshake.HEADER_LEN, hello.length);
        assertEquals(PasswordHandshake.TYPE_HELLO, hello[9] & 0xff);
        assertEquals(0, ((hello[10] & 0xff) << 8) | (hello[11] & 0xff));

        byte[] fail = PasswordHandshake.frameFail(PasswordHandshake.FAIL_RATE_LIMITED);
        assertEquals(PasswordHandshake.TYPE_FAIL, fail[9] & 0xff);
        assertEquals(1, fail[11] & 0xff);
        assertEquals(PasswordHandshake.FAIL_RATE_LIMITED, PasswordHandshake.failReason(
                Arrays.copyOfRange(fail, PasswordHandshake.HEADER_LEN, fail.length)));
        assertEquals(PasswordHandshake.FAIL_BAD_PASSWORD, PasswordHandshake.failReason(new byte[0]));
    }

    @Test
    void responseIsDeterministicHmacAndDependsOnPasswordAndNonce() {
        byte[] nonce = new byte[PasswordHandshake.NONCE_LEN];
        for (int i = 0; i < nonce.length; i++) nonce[i] = (byte) i;

        char[] password = "correct horse battery staple".toCharArray();
        byte[] first = PasswordHandshake.responseFor(password, nonce);
        byte[] second = PasswordHandshake.responseFor(password, nonce);
        assertEquals(PasswordHandshake.RESPONSE_LEN, first.length);
        assertArrayEquals(first, second);

        byte[] wrong = PasswordHandshake.responseFor("Correct horse battery staple".toCharArray(), nonce);
        assertFalse(PasswordHandshake.constantTimeEquals(first, wrong));

        byte[] otherNonce = nonce.clone();
        otherNonce[0] ^= 0x01;
        byte[] differentNonce = PasswordHandshake.responseFor(password, otherNonce);
        assertFalse(PasswordHandshake.constantTimeEquals(first, differentNonce));
    }

    @Test
    void responseMatchesIndependentKnownCalculation() throws Exception {
        byte[] nonce = "0123456789abcdef".getBytes(StandardCharsets.UTF_8);
        char[] password = "pässwörd-ü".toCharArray();
        byte[] passwordBytes = new String(password).getBytes(StandardCharsets.UTF_8);
        var sha = java.security.MessageDigest.getInstance("SHA-256");
        sha.update("e4all-password-auth-v1\u0000".getBytes(StandardCharsets.UTF_8));
        sha.update(passwordBytes);
        byte[] key = sha.digest();
        var mac = javax.crypto.Mac.getInstance("HmacSHA256");
        mac.init(new javax.crypto.spec.SecretKeySpec(key, "HmacSHA256"));
        byte[] expected = mac.doFinal(nonce);
        assertArrayEquals(expected, PasswordHandshake.responseFor(password, nonce));
    }

    @Test
    void responseValidationRejectsEmptyPasswordAndBadNonce() {
        assertThrows(IllegalArgumentException.class,
                () -> PasswordHandshake.responseFor(new char[0], new byte[PasswordHandshake.NONCE_LEN]));
        assertThrows(IllegalArgumentException.class,
                () -> PasswordHandshake.responseFor("pw".toCharArray(), new byte[4]));
        assertThrows(IllegalArgumentException.class,
                () -> PasswordHandshake.responseFor(null, new byte[PasswordHandshake.NONCE_LEN]));
    }

    @Test
    void magicCheckRejectsShortAndMismatchedPrefixes() {
        assertFalse(PasswordHandshake.looksLikeAuthMagic(null));
        assertFalse(PasswordHandshake.looksLikeAuthMagic(new byte[]{'E', '4', 'A'}));
        byte[] notMagic = "E4AUTH02".getBytes(StandardCharsets.UTF_8);
        assertFalse(PasswordHandshake.looksLikeAuthMagic(notMagic));
        assertTrue(PasswordHandshake.looksLikeAuthMagic("E4AUTH01".getBytes(StandardCharsets.UTF_8)));
    }

    // ---- PasswordAuthGate ----

    @Test
    void gateVerifiesCorrectResponse() {
        char[] password = "s3cret!".toCharArray();
        PasswordAuthGate gate = new PasswordAuthGate(password);
        byte[] nonce = PasswordHandshake.newNonce();
        assertTrue(gate.tryEnterHandshake("peer-a"));
        gate.exitHandshake();
        byte[] expected = gate.expectedResponse(nonce);
        byte[] actual = PasswordHandshake.responseFor(password, nonce);
        assertTrue(PasswordHandshake.constantTimeEquals(expected, actual));
        assertFalse(gate.isExpired());
        gate.destroy();
    }

    @Test
    void gateRejectsEmptyPasswordAndClonesInput() {
        assertThrows(IllegalArgumentException.class, () -> new PasswordAuthGate(new char[0]));
        assertThrows(IllegalArgumentException.class, () -> new PasswordAuthGate(null));

        char[] source = "clone-me".toCharArray();
        PasswordAuthGate gate = new PasswordAuthGate(source);
        Arrays.fill(source, '\0');
        byte[] nonce = PasswordHandshake.newNonce();
        byte[] expected = PasswordHandshake.responseFor("clone-me".toCharArray(), nonce);
        assertArrayEquals(expected, gate.expectedResponse(nonce));
        gate.destroy();
    }

    @Test
    void gateThrottlesFailuresPerPeerWithoutAffectingOtherPeers() {
        PasswordAuthGate gate = new PasswordAuthGate("pw12345".toCharArray());
        for (int i = 0; i < 5; i++) {
            assertTrue(gate.tryEnterHandshake("peer-a"), "attempt " + i + " allowed");
            gate.exitHandshake();
            gate.recordFailure("peer-a");
        }
        assertFalse(gate.tryEnterHandshake("peer-a"), "sixth attempt throttled");
        assertTrue(gate.tryEnterHandshake("peer-b"), "other peer unaffected");
        gate.exitHandshake();
        // A success does not reset the throttle window.
        gate.recordSuccess("peer-a");
        assertFalse(gate.tryEnterHandshake("peer-a"));
        gate.destroy();
    }

    @Test
    void gateLimitsConcurrentHandshakesAndReleasesOnExit() {
        PasswordAuthGate gate = new PasswordAuthGate("pw12345".toCharArray());
        for (int i = 0; i < 16; i++) {
            assertTrue(gate.tryEnterHandshake("peer-" + i), "handshake " + i);
        }
        assertFalse(gate.tryEnterHandshake("peer-overflow"));
        gate.exitHandshake();
        assertTrue(gate.tryEnterHandshake("peer-after-release"));
        for (int i = 0; i < 16; i++) gate.exitHandshake();
        gate.destroy();
    }

    @Test
    void expiredGateFailsClosed() {
        PasswordAuthGate expired = new PasswordAuthGate("pw12345".toCharArray(),
                System.currentTimeMillis() - 1000L);
        assertTrue(expired.isExpired());
        assertFalse(expired.tryEnterHandshake("peer-a"));
        byte[] nonce = PasswordHandshake.newNonce();
        byte[] response = expired.expectedResponse(nonce);
        assertEquals(PasswordHandshake.RESPONSE_LEN, response.length);
        assertArrayEquals(new byte[PasswordHandshake.RESPONSE_LEN], response);
        byte[] real = PasswordHandshake.responseFor("pw12345".toCharArray(), nonce);
        assertFalse(PasswordHandshake.constantTimeEquals(response, real));

        PasswordAuthGate future = new PasswordAuthGate("pw12345".toCharArray(),
                System.currentTimeMillis() + 60_000L);
        assertFalse(future.isExpired());
        future.destroy();
    }

    @Test
    void destroyedGateNoLongerProducesValidResponseForZeroedPassword() {
        PasswordAuthGate gate = new PasswordAuthGate("pw12345".toCharArray());
        byte[] nonce = PasswordHandshake.newNonce();
        gate.destroy();
        assertFalse(gate.tryEnterHandshake("peer-a"));
        byte[] response = gate.expectedResponse(nonce);
        assertArrayEquals(new byte[PasswordHandshake.RESPONSE_LEN], response);
        // Even a bogus all-NUL credential derived from a wiped array must not match.
        byte[] zeroPassword = PasswordHandshake.responseFor(new char[]{'\0', '\0'}, nonce);
        assertFalse(PasswordHandshake.constantTimeEquals(response, zeroPassword));
    }

    // ---- PendingPasswordAuth ----

    @Test
    void pendingPasswordAuthConsumesOnceAndClearsSecrets() {
        PendingPasswordAuth.clear();
        PendingPasswordAuth.put("ticket-one", "secret-one".toCharArray());
        char[] first = PendingPasswordAuth.consume("ticket-one");
        assertNotNull(first);
        assertEquals("secret-one", new String(first));
        assertNull(PendingPasswordAuth.consume("ticket-one"), "second consume must be null");

        PendingPasswordAuth.put("ticket-a", "secret-a".toCharArray());
        PendingPasswordAuth.put("ticket-b", "secret-b".toCharArray());
        // Concurrent tickets are isolated so one join attempt cannot wipe another.
        char[] secretA = PendingPasswordAuth.consume("ticket-a");
        assertNotNull(secretA, "concurrent ticket-a must be preserved");
        assertEquals("secret-a", new String(secretA));
        PendingPasswordAuth.put("ticket-b", "secret-b-new".toCharArray());
        char[] secretB = PendingPasswordAuth.consume("ticket-b");
        assertNotNull(secretB);
        assertEquals("secret-b-new", new String(secretB), "same ticket put replaces previous secret");
        PendingPasswordAuth.put("ticket-c", "secret-c".toCharArray());
        PendingPasswordAuth.clear();
        assertNull(PendingPasswordAuth.consume("ticket-c"));
    }

    @Test
    void pendingPasswordAuthIgnoresInvalidInput() {
        PendingPasswordAuth.clear();
        PendingPasswordAuth.put(null, "x".toCharArray());
        PendingPasswordAuth.put("", "x".toCharArray());
        PendingPasswordAuth.put("ticket", new char[0]);
        PendingPasswordAuth.put("ticket", null);
        assertNull(PendingPasswordAuth.consume("ticket"));
        assertNull(PendingPasswordAuth.consume(null));
    }
}
