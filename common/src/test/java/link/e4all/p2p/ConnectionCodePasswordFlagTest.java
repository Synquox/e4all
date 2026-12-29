package link.e4all.p2p;

import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class ConnectionCodePasswordFlagTest {

    @Test
    void passwordFlagRoundTripsThroughLongCode() {
        long now = 1_700_000_000_000L;
        String code = ConnectionCode.encodeLongCode("ticketABC123", List.of(), now, true);
        assertTrue(code.startsWith("v1_ticketABC123#"), "uses metadata suffix");
        assertTrue(code.contains("#"), "must carry metadata when p=1");

        ConnectionCode.Parsed parsed = ConnectionCode.parse(code, now + 1000L, 60_000L);
        assertTrue(parsed.isValid());
        assertEquals(ConnectionCode.Kind.LONG_DIRECT, parsed.kind());
        assertEquals("ticketABC123", parsed.irohTicket());
        assertEquals(now, parsed.createdAtMs());
        assertTrue(parsed.passwordRequired());
    }

    @Test
    void passwordFlagStaysSetWhenCandidatesPresent() {
        long now = 1_700_000_000_000L;
        List<DirectCandidate> candidates = List.of(
                DirectCandidate.address(DirectCandidate.CandidateType.IPV4_PUBLIC, "203.0.113.7", 25565, now)
        );
        String code = ConnectionCode.encodeLongCode("ticketXYZ", candidates, now, true);
        ConnectionCode.Parsed parsed = ConnectionCode.parse(code, now + 1000L, 60_000L);
        assertTrue(parsed.isValid());
        assertTrue(parsed.passwordRequired());
        assertEquals(2, parsed.candidates().size());
    }

    @Test
    void legacyEncodingWithoutPasswordFlagHasNoMetadataSuffix() {
        long now = 1_700_000_000_000L;
        String code = ConnectionCode.encodeLongCode("ticketPLAIN", List.of(), now, false);
        assertEquals("v1_ticketPLAIN", code);
        ConnectionCode.Parsed parsed = ConnectionCode.parse(code, now, 60_000L);
        assertTrue(parsed.isValid());
        assertFalse(parsed.passwordRequired());
        assertEquals(0L, parsed.createdAtMs());
    }

    @Test
    void legacyMetadataWithoutPasswordFieldDefaultsToFalse() {
        String meta = Base64.getUrlEncoder().withoutPadding()
                .encodeToString("t=1700000000000".getBytes(StandardCharsets.UTF_8));
        ConnectionCode.Parsed parsed = ConnectionCode.parse("v1_legacyTicket#" + meta, 1_700_000_001_000L, 60_000L);
        assertTrue(parsed.isValid());
        assertFalse(parsed.passwordRequired());
        assertEquals(1_700_000_000_000L, parsed.createdAtMs());
    }

    @Test
    void passwordFlagSurvivesStaleCodeReporting() {
        long old = 1_700_000_000_000L;
        long now = old + 10L * 60L * 60L * 1000L;
        String code = ConnectionCode.encodeLongCode("oldTicket", List.of(), old, true);
        ConnectionCode.Parsed parsed = ConnectionCode.parse(code, now, 60_000L);
        assertTrue(parsed.passwordRequired());
        assertNotNull(parsed.errorMessage());
        assertTrue(parsed.errorMessage().toLowerCase().contains("stale"));
    }

    @Test
    void shortCodesNeverRequirePasswordFromCodeAlone() {
        ConnectionCode.Parsed parsed = ConnectionCode.parse("AB12-CD34");
        assertEquals(ConnectionCode.Kind.SHORT_INVITE, parsed.kind());
        assertEquals("AB12-CD34", parsed.shortCode());
        assertFalse(parsed.passwordRequired());
        assertNull(parsed.sessionId());
    }

    @Test
    void sessionIdRoundTripsThroughLongCode() {
        long now = 1_700_000_000_000L;
        List<DirectCandidate> candidates = List.of(
                DirectCandidate.address(DirectCandidate.CandidateType.IPV4_PUBLIC, "203.0.113.7", 25565, now)
        );
        String code = ConnectionCode.encodeLongCode("ticketSESS", candidates, now, true, "e4a_abcDEF-123_456");
        ConnectionCode.Parsed parsed = ConnectionCode.parse(code, now + 1000L, 60_000L);
        assertTrue(parsed.isValid());
        assertEquals("ticketSESS", parsed.irohTicket());
        assertTrue(parsed.passwordRequired());
        assertEquals("e4a_abcDEF-123_456", parsed.sessionId());
        assertEquals(2, parsed.candidates().size());
    }

    @Test
    void sessionIdAloneCreatesMetadataSuffixAndSurvivesStale() {
        long old = 1_700_000_000_000L;
        long now = old + 10L * 60L * 60L * 1000L;
        String code = ConnectionCode.encodeLongCode("ticketONLYSESS", List.of(), old, false, "e4a_session99");
        assertTrue(code.contains("#"));
        ConnectionCode.Parsed parsed = ConnectionCode.parse(code, now, 60_000L);
        assertEquals("e4a_session99", parsed.sessionId());
        assertFalse(parsed.passwordRequired());
        assertNotNull(parsed.errorMessage());
    }

    @Test
    void invalidSessionIdIsRejectedWithoutCorruptingLongCode() {
        long now = 1_700_000_000_000L;
        String code = ConnectionCode.encodeLongCode("ticketBAD", List.of(), now, false, "bad;p=1");
        assertEquals("v1_ticketBAD", code);
        ConnectionCode.Parsed parsed = ConnectionCode.parse(code, now, 60_000L);
        assertTrue(parsed.isValid());
        assertFalse(parsed.passwordRequired());
        assertNull(parsed.sessionId());
    }
}
