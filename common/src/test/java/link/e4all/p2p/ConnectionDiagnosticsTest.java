package link.e4all.p2p;

import org.junit.jupiter.api.Test;

import java.nio.channels.ClosedChannelException;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class ConnectionDiagnosticsTest {

    @Test
    void detectsHostIpv6OnlyVsGuestIpv4Only() {
        var guest = new DirectAddressDiscovery.Report(List.of(), false, true, true, false);
        var hostCandidates = List.of(
                DirectCandidate.address(DirectCandidate.CandidateType.IPV6_GLOBAL, "2001:db8::1", 25565, 1000L)
        );
        var diag = ConnectionDiagnostics.diagnose(guest, hostCandidates, false, null, true, List.of());
        assertEquals(ConnectionDiagnostics.Reason.IPV6_IPV4_MISMATCH, diag.reason());
        assertTrue(diag.suggestSwapHost());
        assertTrue(diag.message().contains("IPv6"));
        assertTrue(diag.message().contains("IPv4"));
        assertTrue(diag.message().contains("hosting the world yourself"));
    }

    @Test
    void detectsGuestIpv6OnlyVsHostIpv4Only() {
        var guest = new DirectAddressDiscovery.Report(List.of(), true, false, false, false);
        var hostCandidates = List.of(
                DirectCandidate.address(DirectCandidate.CandidateType.IPV4_PUBLIC, "203.0.113.10", 25565, 1000L)
        );
        var diag = ConnectionDiagnostics.diagnose(guest, hostCandidates, false, null, true, List.of());
        assertEquals(ConnectionDiagnostics.Reason.IPV6_IPV4_MISMATCH, diag.reason());
        assertTrue(diag.suggestSwapHost());
        assertTrue(diag.message().contains("IPv6 only"));
    }

    @Test
    void doesNotBlameIpv6MismatchWhenBothHaveIpv6() {
        var guest = new DirectAddressDiscovery.Report(List.of(), true, false, true, false);
        var hostCandidates = List.of(
                DirectCandidate.address(DirectCandidate.CandidateType.IPV6_GLOBAL, "2001:db8::1", 25565, 1000L)
        );
        var diag = ConnectionDiagnostics.diagnose(guest, hostCandidates, false, null, true, List.of());
        assertEquals(ConnectionDiagnostics.Reason.TIMEOUT, diag.reason());
        assertFalse(diag.message().toLowerCase().contains("cgnat"));
        assertFalse(diag.message().toLowerCase().contains("mismatch"));
    }

    @Test
    void detectsCgnatOnBothSides() {
        var guest = new DirectAddressDiscovery.Report(List.of(), false, false, true, true);
        var hostCandidates = List.of(
                DirectCandidate.address(DirectCandidate.CandidateType.IPV4_PUBLIC, "100.64.12.34", 25565, 1000L)
        );
        var diag = ConnectionDiagnostics.diagnose(guest, hostCandidates, false, null, true, List.of());
        assertEquals(ConnectionDiagnostics.Reason.CGNAT_BOTH, diag.reason());
        assertTrue(diag.message().contains("CGNAT"));
    }

    @Test
    void detectsCgnatOnHostAndSuggestsGuestHostWhenRoutable() {
        var guest = new DirectAddressDiscovery.Report(List.of(), true, false, true, false);
        var hostCandidates = List.of(
                DirectCandidate.address(DirectCandidate.CandidateType.IPV4_STUN, "100.100.5.5", 25565, 1000L)
        );
        var diag = ConnectionDiagnostics.diagnose(guest, hostCandidates, false, null, true, List.of());
        assertEquals(ConnectionDiagnostics.Reason.CGNAT_HOST, diag.reason());
        assertTrue(diag.suggestSwapHost());
        assertTrue(diag.message().contains("CGNAT"));
        assertTrue(diag.message().contains("hosting the world yourself"));
    }

    @Test
    void detectsCgnatOnGuestOnly() {
        var guest = new DirectAddressDiscovery.Report(List.of(), false, false, true, true);
        var hostCandidates = List.of(
                DirectCandidate.address(DirectCandidate.CandidateType.IPV4_PUBLIC, "203.0.113.5", 25565, 1000L)
        );
        var diag = ConnectionDiagnostics.diagnose(guest, hostCandidates, false, null, true, List.of());
        assertEquals(ConnectionDiagnostics.Reason.CGNAT_GUEST, diag.reason());
        assertTrue(diag.message().contains("CGNAT"));
    }

    @Test
    void detectsSymmetricNatOnGuest() {
        var guest = new DirectAddressDiscovery.Report(List.of(), false, false, true, false);
        var hostCandidates = List.of(
                DirectCandidate.address(DirectCandidate.CandidateType.IPV4_PUBLIC, "203.0.113.5", 25565, 1000L)
        );
        var diag = ConnectionDiagnostics.diagnose(guest, hostCandidates, true, null, true, List.of());
        assertEquals(ConnectionDiagnostics.Reason.SYMMETRIC_NAT, diag.reason());
        assertTrue(diag.message().contains("strict NAT"));
    }

    @Test
    void recommendsSwappingHostWhenOnlyGuestIsRoutable() {
        var guest = new DirectAddressDiscovery.Report(List.of(), true, false, true, false);
        var hostCandidates = List.of(
                DirectCandidate.address(DirectCandidate.CandidateType.LAN, "192.168.1.20", 25565, 1000L)
        );
        var diag = ConnectionDiagnostics.diagnose(guest, hostCandidates, false, null, true, List.of());
        assertEquals(ConnectionDiagnostics.Reason.SWAP_HOST_RECOMMENDED, diag.reason());
        assertTrue(diag.suggestSwapHost());
        assertTrue(diag.message().contains("hosting the world yourself"));
    }

    @Test
    void doesNotRecommendSwappingHostWhenHostHasPublicStunCandidate() {
        var guest = new DirectAddressDiscovery.Report(List.of(), true, false, true, false);
        var hostCandidates = List.of(
                DirectCandidate.address(DirectCandidate.CandidateType.LAN, "192.168.1.20", 25565, 1000L),
                DirectCandidate.address(DirectCandidate.CandidateType.IPV4_STUN, "198.51.100.9", 40000, 1000L)
        );
        var diag = ConnectionDiagnostics.diagnose(guest, hostCandidates, false, null, true, List.of());
        assertEquals(ConnectionDiagnostics.Reason.TIMEOUT, diag.reason());
        assertFalse(diag.message().contains("host's network blocks incoming"));
    }

    @Test
    void doesNotBlameNoPublicAddressWhenHostHasStunCandidate() {
        var guest = new DirectAddressDiscovery.Report(List.of(), false, false, true, false);
        var hostCandidates = List.of(
                DirectCandidate.address(DirectCandidate.CandidateType.LAN, "192.168.1.20", 25565, 1000L),
                DirectCandidate.address(DirectCandidate.CandidateType.IPV4_STUN, "203.0.113.9", 57785, 1000L)
        );
        var diag = ConnectionDiagnostics.diagnose(guest, hostCandidates, false, null, true, List.of());
        assertEquals(ConnectionDiagnostics.Reason.TIMEOUT, diag.reason());
    }

    @Test
    void reportsNoPublicAddressWhenNeitherSideIsRoutable() {
        var guest = new DirectAddressDiscovery.Report(List.of(), false, false, true, false);
        var hostCandidates = List.of(
                DirectCandidate.address(DirectCandidate.CandidateType.LAN, "192.168.1.20", 25565, 1000L)
        );
        var diag = ConnectionDiagnostics.diagnose(guest, hostCandidates, false, null, true, List.of());
        assertEquals(ConnectionDiagnostics.Reason.NO_PUBLIC_ADDRESS, diag.reason());
        assertTrue(diag.message().contains("Both your network and the host's network"));
    }

    @Test
    void classifiesOsErrorsAndClosedChannel() {
        var guest = new DirectAddressDiscovery.Report(List.of(), true, true, true, false);
        var hostCandidates = List.of(
                DirectCandidate.address(DirectCandidate.CandidateType.IPV6_GLOBAL, "2001:db8::1", 25565, 1000L)
        );
        assertEquals(ConnectionDiagnostics.Reason.CONNECTION_REFUSED,
                ConnectionDiagnostics.diagnose(guest, hostCandidates, false, new RuntimeException("Connection refused"), false, List.of()).reason());
        assertEquals(ConnectionDiagnostics.Reason.FIREWALL_BLOCKED,
                ConnectionDiagnostics.diagnose(guest, hostCandidates, false, new RuntimeException("Permission denied"), false, List.of()).reason());
        assertEquals(ConnectionDiagnostics.Reason.NETWORK_UNREACHABLE,
                ConnectionDiagnostics.diagnose(guest, hostCandidates, false, new RuntimeException("Network is unreachable"), false, List.of()).reason());
        assertEquals(ConnectionDiagnostics.Reason.CLOSED_EARLY,
                ConnectionDiagnostics.diagnose(guest, hostCandidates, false, new ClosedChannelException(), false, List.of()).reason());
    }

    @Test
    void detectsHostIpv6PlusLanIpv4VsGuestIpv4Only() {
        var guest = new DirectAddressDiscovery.Report(List.of(), false, true, true, false);
        var hostCandidates = List.of(
                DirectCandidate.address(DirectCandidate.CandidateType.IPV6_GLOBAL, "2001:db8::1", 25565, 1000L),
                DirectCandidate.address(DirectCandidate.CandidateType.LAN, "192.168.1.50", 25565, 1000L)
        );
        var diag = ConnectionDiagnostics.diagnose(guest, hostCandidates, false, null, true, List.of());
        assertEquals(ConnectionDiagnostics.Reason.IPV6_IPV4_MISMATCH, diag.reason());
        assertTrue(diag.suggestSwapHost());
    }

    @Test
    void ignoresVpnCgnatWhenPublicAddressExists() {
        var guest = new DirectAddressDiscovery.Report(List.of(), true, true, true, true);
        var hostCandidates = List.of(
                DirectCandidate.address(DirectCandidate.CandidateType.IPV6_GLOBAL, "2001:db8::1", 25565, 1000L),
                DirectCandidate.address(DirectCandidate.CandidateType.IPV4_PUBLIC, "203.0.113.5", 25565, 1000L)
        );
        var diag = ConnectionDiagnostics.diagnose(guest, hostCandidates, false, null, true, List.of());
        assertEquals(ConnectionDiagnostics.Reason.TIMEOUT, diag.reason());
        assertFalse(diag.message().toLowerCase().contains("cgnat"));
    }

    @Test
    void cgnatLiteralCheckIsExact() {
        assertTrue(ConnectionDiagnostics.isCgnatLiteral("100.64.0.1"));
        assertTrue(ConnectionDiagnostics.isCgnatLiteral("100.127.255.254"));
        assertFalse(ConnectionDiagnostics.isCgnatLiteral("100.63.255.255"));
        assertFalse(ConnectionDiagnostics.isCgnatLiteral("100.128.0.1"));
        assertFalse(ConnectionDiagnostics.isCgnatLiteral("2001:db8::1"));
        assertFalse(ConnectionDiagnostics.isCgnatLiteral("not-an-ip"));
    }
}
