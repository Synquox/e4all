package link.e4all.p2p;

import com.sun.net.httpserver.HttpServer;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.atomic.AtomicInteger;

public final class DirectP2PTestRunner {
    private static int passed = 0;
    private static int failed = 0;

    public static void main(String[] args) {
        testGlobalIpv6Classification();
        testIpv4AndCgnatClassification();
        testLongConnectionCodePreservesIpv6AndIpv4();
        testStaleLongConnectionCodeDetected();
        testShortInviteCodeNormalization();
        testStunRejectsHttpWorkerUrls();
        testStunRequestAndXorMappedResponseParsing();
        testStunUnavailableReturnsNull();
        testPortMapperUnavailableIsGraceful();
        testParallelConnectIpv6DirectOfflineBackends();
        testParallelConnectLanBeatsPublic();
        testParallelConnectIpv4ToIpv6FallbackCandidate();
        testNoRelayFallbackOnAllCandidatesFailed();
        testDuplicateDialPrevention();
        testStaleCandidateSkipped();
        testTimeoutEnforcedNoRelayFallback();
        testTicketSanitizationPreservesDirectCandidatesModel();
        testLocalInterfaceDiscoveryDoesNotThrow();
        testInviteCodeClientLifecycleAndErrors();
        testSignalingClientExchangeAndReady();
        testServiceIsolationBothDirections();
        testHolePunchClockSkewAndFormatting();
        testHolePunchSymmetricNatAndPendingStash();
        testSignalingClientMultiGuestAndServerNow();

        System.out.println("========================================");
        System.out.println("DirectP2PTestRunner: " + passed + " passed, " + failed + " failed");
        System.out.println("========================================");
        if (failed > 0) {
            System.exit(1);
        }
    }

    private static void testGlobalIpv6Classification() {
        run("IPv6 global vs ULA/link-local/loopback/mapped", () -> {
            assertTrue(DirectCandidate.isGlobalIpv6(InetAddress.getByName("2001:db8::1")), "global v6");
            assertTrue(DirectCandidate.isGlobalIpv6(InetAddress.getByName("2606:2800:220:1:248:1893:25c8:1946")), "public v6");
            assertFalse(DirectCandidate.isGlobalIpv6(InetAddress.getByName("::1")), "loopback v6");
            assertFalse(DirectCandidate.isGlobalIpv6(InetAddress.getByName("fe80::1")), "link-local v6");
            assertFalse(DirectCandidate.isGlobalIpv6(InetAddress.getByName("fd00::1")), "ULA v6");
            assertFalse(DirectCandidate.isGlobalIpv6(InetAddress.getByName("fc00::1")), "ULA fc00 v6");
        });
    }

    private static void testIpv4AndCgnatClassification() {
        run("IPv4 public vs private/CGNAT/loopback", () -> {
            assertTrue(DirectCandidate.isPublicIpv4(InetAddress.getByName("93.184.216.34")), "public v4");
            assertFalse(DirectCandidate.isPublicIpv4(InetAddress.getByName("192.168.1.10")), "private v4");
            assertFalse(DirectCandidate.isPublicIpv4(InetAddress.getByName("10.0.0.1")), "private 10/8");
            assertFalse(DirectCandidate.isPublicIpv4(InetAddress.getByName("100.64.0.1")), "CGNAT 100.64.0.1");
            assertFalse(DirectCandidate.isPublicIpv4(InetAddress.getByName("100.127.255.254")), "CGNAT 100.127.255.254");
            assertTrue(DirectCandidate.isCgnatIpv4(new byte[]{100, 64, 1, 2}), "isCgnatIpv4");
            assertFalse(DirectCandidate.isPublicIpv4(InetAddress.getByName("127.0.0.1")), "loopback v4");
        });
    }

    private static void testLongConnectionCodePreservesIpv6AndIpv4() {
        run("Long Connection Code preserves IPv4 + IPv6 candidates offline", () -> {
            long now = 1_700_000_000_000L;
            List<DirectCandidate> candidates = List.of(
                    DirectCandidate.address(DirectCandidate.CandidateType.IPV6_GLOBAL, "2001:db8::42", 25565, now),
                    DirectCandidate.address(DirectCandidate.CandidateType.IPV4_PUBLIC, "203.0.113.7", 25565, now),
                    DirectCandidate.address(DirectCandidate.CandidateType.LAN, "192.168.1.50", 25565, now)
            );
            String longCode = ConnectionCode.encodeLongCode("fakeIrohTicketBase32Payload12345", candidates, now);
            assertTrue(longCode.startsWith("v1_"), "starts with v1_");
            ConnectionCode.Parsed parsed = ConnectionCode.parse(longCode, now + 10_000L, 60_000L);
            assertTrue(parsed.isValid(), "parsed valid");
            assertEquals(ConnectionCode.Kind.LONG_DIRECT, parsed.kind(), "kind LONG_DIRECT");
            assertTrue(parsed.hasGlobalIpv6(), "has global IPv6");
            assertTrue(parsed.hasDirectIpCandidates(), "has direct IP candidates");
            assertEquals(4, parsed.candidates().size(), "3 direct + 1 iroh ticket");
            assertEquals("fakeIrohTicketBase32Payload12345", parsed.irohTicket(), "ticket preserved");
        });
    }

    private static void testStaleLongConnectionCodeDetected() {
        run("Stale Long Connection Code produces readable error", () -> {
            long old = 1_700_000_000_000L;
            long now = old + 10L * 60L * 60L * 1000L;
            String code = ConnectionCode.encodeLongCode("oldTicket1234567890",
                    List.of(DirectCandidate.address(DirectCandidate.CandidateType.IPV6_GLOBAL, "2001:db8::99", 25565, old)), old);
            ConnectionCode.Parsed parsed = ConnectionCode.parse(code, now, 6L * 60L * 60L * 1000L);
            assertTrue(parsed.errorMessage() != null && parsed.errorMessage().toLowerCase().contains("stale"),
                    "stale error reported");
        });
    }

    private static void testShortInviteCodeNormalization() {
        run("Short Invite Code normalization", () -> {
            assertEquals("AB12-CD34", ConnectionCode.normalizeShortCode("ab12cd34"), "lowercase no dash");
            assertEquals("01AB-CD34", ConnectionCode.normalizeShortCode("oiab-cd34"), "O/I mapped to 0/1");
            assertEquals(null, ConnectionCode.normalizeShortCode("play.example.com"), "domain rejected");
            assertEquals(null, ConnectionCode.normalizeShortCode("2001:db8::1"), "ipv6 rejected");
        });
    }

    private static void testStunRejectsHttpWorkerUrls() {
        run("STUN parser rejects Cloudflare Worker HTTP/HTTPS URLs", () -> {
            assertEquals(null, StunClient.StunServer.parse("https://e4all-signaling.example.workers.dev"), "https rejected");
            assertEquals(null, StunClient.StunServer.parse("http://localhost:8787"), "http rejected");
            assertEquals(null, StunClient.StunServer.parse("wss://example.com"), "wss rejected");
            StunClient.StunServer ok = StunClient.StunServer.parse("stun:stun.cloudflare.com:3478");
            assertTrue(ok != null && ok.host().equals("stun.cloudflare.com") && ok.port() == 3478, "valid UDP STUN");
        });
    }

    private static void testStunRequestAndXorMappedResponseParsing() {
        run("STUN RFC 5389 Binding Request & XOR-MAPPED-ADDRESS parsing", () -> {
            byte[] txId = new byte[]{1, 2, 3, 4, 5, 6, 7, 8, 9, 10, 11, 12};
            byte[] req = StunClient.buildBindingRequest(txId);
            assertEquals(20, req.length, "request len");
            int cookie = 0x2112A442;
            int port = 54321;
            int xPort = port ^ ((cookie >>> 16) & 0xFFFF);
            byte[] ip = new byte[]{(byte) 203, 0, 113, 42};
            ByteBuffer resp = ByteBuffer.allocate(32);
            resp.putShort((short) 0x0101);
            resp.putShort((short) 12);
            resp.putInt(cookie);
            resp.put(txId);
            resp.putShort((short) 0x0020);
            resp.putShort((short) 8);
            resp.put((byte) 0);
            resp.put((byte) 0x01);
            resp.putShort((short) xPort);
            resp.put((byte) (ip[0] ^ ((cookie >>> 24) & 0xFF)));
            resp.put((byte) (ip[1] ^ ((cookie >>> 16) & 0xFF)));
            resp.put((byte) (ip[2] ^ ((cookie >>> 8) & 0xFF)));
            resp.put((byte) (ip[3] ^ (cookie & 0xFF)));
            var parsed = StunClient.parseBindingResponse(resp.array(), 32, txId);
            assertTrue(parsed != null, "parsed non-null");
            assertEquals("203.0.113.42", parsed.getAddress().getHostAddress(), "ip matches");
            assertEquals(port, parsed.getPort(), "port matches");
        });
    }

    private static void testStunUnavailableReturnsNull() {
        run("STUN offline/unreachable fails cleanly without hanging", () -> {
            DirectCandidate c = StunClient.queryServer(new StunClient.StunServer("127.0.0.1", 1), 300);
            assertEquals(null, c, "offline STUN returns null");
        });
    }

    private static void testPortMapperUnavailableIsGraceful() {
        run("PortMapper unavailable PCP/NAT-PMP/UPnP returns UNAVAILABLE", () -> {
            PortMapper.MappingResult res = PortMapper.tryMapUdp("127.0.0.1", 25565, 60, true, true, false, 300);
            assertFalse(res.isSuccess(), "no mapping on closed port");
        });
    }

    private static void testParallelConnectIpv6DirectOfflineBackends() {
        run("CRITICAL: IPv6 direct succeeds with Invite offline, Signaling offline, STUN offline, Relays disabled", () -> {
            long now = System.currentTimeMillis();
            BackendClients.InviteCodeClient inviteOffline = new BackendClients.InviteCodeClient("");
            BackendClients.SignalingClient sigOffline = new BackendClients.SignalingClient("");
            assertFalse(inviteOffline.isConfigured(), "invite offline");
            assertFalse(sigOffline.isConfigured(), "signaling offline");

            String hostCode = ConnectionCode.encodeLongCode("ipv6DirectTicket123456",
                    List.of(DirectCandidate.address(DirectCandidate.CandidateType.IPV6_GLOBAL, "2001:db8::10", 25565, now)), now);
            ConnectionCode.Parsed parsed = ConnectionCode.parse(hostCode, now, 60_000L);
            assertTrue(parsed.isValid() && parsed.hasGlobalIpv6(), "parsed IPv6 long code offline");

            DirectConnectionManager mgr = new DirectConnectionManager();
            var result = mgr.connectParallel(parsed.candidates(), candidate -> {
                if (candidate.type() == DirectCandidate.CandidateType.IPV6_GLOBAL) {
                    return CompletableFuture.completedFuture("DIRECT_QUIC_IPV6_OK");
                }
                return CompletableFuture.failedFuture(new RuntimeException("not needed"));
            }, 2000L, now, null).get();
            assertEquals("DIRECT_QUIC_IPV6_OK", result.connection(), "connected directly over IPv6");
            assertEquals(DirectCandidate.CandidateType.IPV6_GLOBAL, result.winner().type(), "winner is IPv6 direct");
        });
    }

    private static void testParallelConnectLanBeatsPublic() {
        run("LAN candidate has higher priority than WAN candidates", () -> {
            long now = System.currentTimeMillis();
            DirectConnectionManager mgr = new DirectConnectionManager();
            List<DirectCandidate> sorted = mgr.filterAndSort(List.of(
                    DirectCandidate.address(DirectCandidate.CandidateType.IPV4_STUN, "203.0.113.5", 25565, now),
                    DirectCandidate.address(DirectCandidate.CandidateType.IPV6_GLOBAL, "2001:db8::5", 25565, now),
                    DirectCandidate.address(DirectCandidate.CandidateType.LAN, "192.168.1.5", 25565, now)
            ), now);
            assertEquals(DirectCandidate.CandidateType.LAN, sorted.get(0).type(), "LAN first");
            assertEquals(DirectCandidate.CandidateType.IPV6_GLOBAL, sorted.get(1).type(), "IPv6 second");
            assertEquals(DirectCandidate.CandidateType.IPV4_STUN, sorted.get(2).type(), "STUN third");
        });
    }

    private static void testParallelConnectIpv4ToIpv6FallbackCandidate() {
        run("Parallel dial succeeds when one family fails and another succeeds", () -> {
            long now = System.currentTimeMillis();
            DirectConnectionManager mgr = new DirectConnectionManager();
            var res = mgr.connectParallel(List.of(
                    DirectCandidate.address(DirectCandidate.CandidateType.IPV4_PUBLIC, "203.0.113.8", 25565, now),
                    DirectCandidate.address(DirectCandidate.CandidateType.IPV6_GLOBAL, "2001:db8::8", 25565, now)
            ), c -> c.isIpv4()
                    ? CompletableFuture.failedFuture(new RuntimeException("UDP blocked on IPv4"))
                    : CompletableFuture.completedFuture("IPV6_OK"), 2000L, now, null).get();
            assertEquals("IPV6_OK", res.connection(), "IPv6 succeeded when IPv4 blocked");
        });
    }

    private static void testNoRelayFallbackOnAllCandidatesFailed() {
        run("CGNAT/Symmetric NAT/Blocked UDP fails cleanly with NO relay fallback", () -> {
            long now = System.currentTimeMillis();
            DirectConnectionManager mgr = new DirectConnectionManager();
            AtomicInteger attempts = new AtomicInteger();
            try {
                mgr.connectParallel(List.of(
                        DirectCandidate.address(DirectCandidate.CandidateType.IPV4_STUN, "203.0.113.9", 25565, now),
                        DirectCandidate.address(DirectCandidate.CandidateType.IPV4_PUBLIC, "198.51.100.9", 25565, now)
                ), c -> {
                    attempts.incrementAndGet();
                    return CompletableFuture.failedFuture(new RuntimeException("symmetric NAT / UDP blocked"));
                }, 2000L, now, null).get();
                throw new AssertionError("Expected DirectConnectionException");
            } catch (ExecutionException ex) {
                assertTrue(ex.getCause() instanceof DirectConnectionManager.DirectConnectionException, "DirectConnectionException");
                assertTrue(ex.getCause().getMessage().contains("relays are disabled"), "mentions relays disabled");
                assertEquals(2, attempts.get(), "exactly 2 direct attempts, zero relay attempts");
            }
        });
    }

    private static void testDuplicateDialPrevention() {
        run("Duplicate simultaneous dials are rejected", () -> {
            long now = System.currentTimeMillis();
            DirectConnectionManager mgr = new DirectConnectionManager();
            CompletableFuture<String> pending = new CompletableFuture<>();
            DirectCandidate c = DirectCandidate.address(DirectCandidate.CandidateType.IPV6_GLOBAL, "2001:db8::77", 25565, now);
            var first = mgr.connectParallel(List.of(c), x -> pending, 2000L, now, null);
            try {
                mgr.connectParallel(List.of(c), x -> CompletableFuture.completedFuture("dup"), 2000L, now, null).get();
                throw new AssertionError("Expected duplicate rejection");
            } catch (ExecutionException ex) {
                assertTrue(ex.getCause().getMessage().contains("already in progress"), "duplicate rejected");
            } finally {
                pending.complete("ok");
                first.get();
            }
        });
    }

    private static void testStaleCandidateSkipped() {
        run("All-stale candidate list fails fast without dialing", () -> {
            long old = 1_700_000_000_000L;
            long now = old + 24L * 60L * 60L * 1000L;
            DirectConnectionManager mgr = new DirectConnectionManager(60_000L);
            try {
                mgr.connectParallel(
                        List.of(DirectCandidate.address(DirectCandidate.CandidateType.IPV6_GLOBAL, "2001:db8::55", 25565, old)),
                        c -> CompletableFuture.completedFuture("should-not-run"),
                        1000L, now, null).get();
                throw new AssertionError("Expected stale failure");
            } catch (ExecutionException ex) {
                assertTrue(ex.getCause().getMessage().toLowerCase().contains("stale"), "stale failure message");
            }
        });
    }

    private static void testTimeoutEnforcedNoRelayFallback() {
        run("Hard timeout triggers cleanly with no relay fallback", () -> {
            long now = System.currentTimeMillis();
            DirectConnectionManager mgr = new DirectConnectionManager();
            try {
                mgr.connectParallel(
                        List.of(DirectCandidate.address(DirectCandidate.CandidateType.IPV4_PUBLIC, "203.0.113.10", 25565, now)),
                        c -> new CompletableFuture<>(),
                        250L, now, null).get();
                throw new AssertionError("Expected timeout");
            } catch (ExecutionException ex) {
                assertTrue(ex.getCause().getMessage().toLowerCase().contains("timed out"), "timeout message");
                assertTrue(ex.getCause().getMessage().toLowerCase().contains("relays are disabled"), "no relay");
            }
        });
    }

    private static void testTicketSanitizationPreservesDirectCandidatesModel() {
        run("Ticket candidate model preserves IPv4 + IPv6 metadata through encode/decode", () -> {
            long now = System.currentTimeMillis();
            String code = ConnectionCode.encodeLongCode("ticketX", List.of(
                    DirectCandidate.address(DirectCandidate.CandidateType.IPV6_GLOBAL, "2001:db8:abcd::1", 25565, now),
                    DirectCandidate.address(DirectCandidate.CandidateType.IPV4_PUBLIC, "198.51.100.1", 25565, now)
            ), now);
            ConnectionCode.Parsed p = ConnectionCode.parse(code, now, 60_000L);
            assertTrue(p.candidates().stream().anyMatch(DirectCandidate::isIpv6), "IPv6 preserved");
            assertTrue(p.candidates().stream().anyMatch(DirectCandidate::isIpv4), "IPv4 preserved");
        });
    }

    private static void testLocalInterfaceDiscoveryDoesNotThrow() {
        run("DirectAddressDiscovery.discover() runs cleanly", () -> {
            DirectAddressDiscovery.Report report = DirectAddressDiscovery.discover(25565);
            assertTrue(report != null && report.candidates() != null, "report non-null");
        });
    }

    private static void testInviteCodeClientLifecycleAndErrors() {
        run("InviteCodeClient create/resolve/delete + 404/410/429/unreachable", () -> {
            HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            int port = server.getAddress().getPort();
            AtomicInteger deleteAuthOk = new AtomicInteger(0);
            server.createContext("/api/v1/codes", ex -> {
                String path = ex.getRequestURI().getPath();
                String method = ex.getRequestMethod();
                byte[] resp;
                int status;
                if ("POST".equals(method) && "/api/v1/codes".equals(path)) {
                    status = 201;
                    resp = "{\"code\":\"AB12-CD34\",\"sessionId\":\"sess_01\",\"expiresAt\":9999999999999,\"deleteToken\":\"tok_secret\"}"
                            .getBytes(StandardCharsets.UTF_8);
                } else if ("GET".equals(method) && "/api/v1/codes/AB12-CD34".equals(path)) {
                    status = 200;
                    resp = "{\"code\":\"AB12-CD34\",\"invite\":\"v1_TESTTICKET123456\",\"sessionId\":\"sess_01\",\"expiresAt\":9999999999999}"
                            .getBytes(StandardCharsets.UTF_8);
                } else if ("GET".equals(method) && "/api/v1/codes/EXP0-0000".equals(path)) {
                    status = 410;
                    resp = "{\"error\":\"code_expired\",\"message\":\"expired\"}".getBytes(StandardCharsets.UTF_8);
                } else if ("GET".equals(method) && "/api/v1/codes/RATE-0000".equals(path)) {
                    status = 429;
                    resp = "{\"error\":\"rate_limited\"}".getBytes(StandardCharsets.UTF_8);
                } else if ("DELETE".equals(method) && "/api/v1/codes/AB12-CD34".equals(path)) {
                    String auth = ex.getRequestHeaders().getFirst("Authorization");
                    if ("Bearer tok_secret".equals(auth)) {
                        deleteAuthOk.incrementAndGet();
                        status = 200;
                        resp = "{\"deleted\":true}".getBytes(StandardCharsets.UTF_8);
                    } else {
                        status = 403;
                        resp = "{\"error\":\"forbidden\"}".getBytes(StandardCharsets.UTF_8);
                    }
                } else {
                    status = 404;
                    resp = "{\"error\":\"not_found\"}".getBytes(StandardCharsets.UTF_8);
                }
                ex.getResponseHeaders().add("Content-Type", "application/json");
                ex.sendResponseHeaders(status, resp.length);
                try (OutputStream out = ex.getResponseBody()) {
                    out.write(resp);
                }
            });
            server.start();
            try {
                BackendClients.InviteCodeClient client = new BackendClients.InviteCodeClient("http://127.0.0.1:" + port, 2000, 0);
                BackendClients.CreatedInvite created = client.createInviteRecord("v1_TESTTICKET123456", "sess_01", 300);
                assertEquals("AB12-CD34", created.code(), "created code");
                assertEquals("sess_01", created.sessionId(), "sessionId");
                assertEquals("tok_secret", created.deleteToken(), "deleteToken");

                BackendClients.ResolvedInvite resolved = client.resolveInviteRecord("ab12cd34");
                assertEquals("v1_TESTTICKET123456", resolved.invite(), "resolved invite");
                assertEquals("sess_01", resolved.sessionId(), "resolved sessionId");

                boolean expiredThrew = false;
                try {
                    client.resolveInviteRecord("EXP0-0000");
                } catch (BackendClients.BackendException be) {
                    expiredThrew = be.httpStatus() == 410 && "code_expired".equals(be.errorCode());
                }
                assertTrue(expiredThrew, "410 code_expired handled");

                boolean rateThrew = false;
                try {
                    client.resolveInviteRecord("RATE-0000");
                } catch (BackendClients.BackendException be) {
                    rateThrew = be.httpStatus() == 429 && "rate_limited".equals(be.errorCode());
                }
                assertTrue(rateThrew, "429 rate_limited handled");

                assertTrue(client.deleteInvite("AB12-CD34", "tok_secret"), "delete succeeded");
                assertEquals(1, deleteAuthOk.get(), "Bearer token sent");

                BackendClients.InviteCodeClient unreachable = new BackendClients.InviteCodeClient("http://127.0.0.1:1", 600, 0);
                boolean connFailed = false;
                try {
                    unreachable.resolveInviteRecord("AB12-CD34");
                } catch (Exception e) {
                    connFailed = true;
                }
                assertTrue(connFailed, "unreachable invite server throws cleanly");
            } finally {
                server.stop(0);
            }
        });
    }

    private static void testSignalingClientExchangeAndReady() {
        run("SignalingClient publishCandidates, signalReady, fetchSnapshot, clearSession", () -> {
            HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            int port = server.getAddress().getPort();
            AtomicInteger postCount = new AtomicInteger(0);
            AtomicInteger readyCount = new AtomicInteger(0);
            AtomicInteger deleteCount = new AtomicInteger(0);
            server.createContext("/api/v1/sessions/", ex -> {
                String path = ex.getRequestURI().getPath();
                String method = ex.getRequestMethod();
                byte[] resp;
                int status = 200;
                if ("POST".equals(method) && path.endsWith("/candidates")) {
                    postCount.incrementAndGet();
                    resp = "{\"stored\":1,\"rejected\":0}".getBytes(StandardCharsets.UTF_8);
                } else if ("POST".equals(method) && path.endsWith("/ready")) {
                    readyCount.incrementAndGet();
                    resp = "{\"punchAtMs\":1700000001000}".getBytes(StandardCharsets.UTF_8);
                } else if ("GET".equals(method) && path.endsWith("/candidates")) {
                    resp = "{\"sessionId\":\"sess_sig1\",\"role\":\"host\",\"punchAtMs\":1700000001000,\"candidates\":[{\"type\":\"IPV6_GLOBAL\",\"host\":\"2001:db8::42\",\"port\":25565,\"ts\":1700000000000}]}"
                            .getBytes(StandardCharsets.UTF_8);
                } else if ("DELETE".equals(method) && path.endsWith("/candidates")) {
                    deleteCount.incrementAndGet();
                    resp = "{\"deleted\":true}".getBytes(StandardCharsets.UTF_8);
                } else {
                    status = 404;
                    resp = "{\"error\":\"not_found\"}".getBytes(StandardCharsets.UTF_8);
                }
                ex.getResponseHeaders().add("Content-Type", "application/json");
                ex.sendResponseHeaders(status, resp.length);
                try (OutputStream out = ex.getResponseBody()) {
                    out.write(resp);
                }
            });
            server.start();
            try {
                BackendClients.SignalingClient sig = new BackendClients.SignalingClient("http://127.0.0.1:" + port, 2000, 0);
                sig.publishCandidates("sess_sig1", "host", List.of(
                        DirectCandidate.address(DirectCandidate.CandidateType.IPV6_GLOBAL, "2001:db8::42", 25565, 1700000000000L)
                ));
                long punchAt = sig.signalReady("sess_sig1", "guest");
                assertEquals(1700000001000L, punchAt, "punchAtMs returned");
                BackendClients.SignalingSnapshot snap = sig.fetchSnapshot("sess_sig1", "host");
                assertEquals(1, snap.candidates().size(), "1 host candidate fetched");
                assertEquals("2001:db8::42", snap.candidates().get(0).host(), "host IPv6 matches");
                assertEquals(1700000001000L, snap.punchAtMs(), "snapshot punchAtMs");
                sig.clearSession("sess_sig1");
                assertEquals(1, postCount.get(), "post count");
                assertEquals(1, readyCount.get(), "ready count");
                assertEquals(1, deleteCount.get(), "delete count");
            } finally {
                server.stop(0);
            }
        });
    }

    private static void testServiceIsolationBothDirections() {
        run("Independent failure: Invite offline does not break Signaling, Signaling offline does not break Long Code", () -> {
            BackendClients.InviteCodeClient inviteOffline = new BackendClients.InviteCodeClient("http://127.0.0.1:1", 500, 0);
            BackendClients.SignalingClient sigOffline = new BackendClients.SignalingClient("http://127.0.0.1:1", 500, 0);

            boolean inviteFailed = false;
            try {
                inviteOffline.resolveInvite("AB12-CD34");
            } catch (Exception e) {
                inviteFailed = true;
            }
            assertTrue(inviteFailed, "invite offline fails independently");

            boolean sigFailed = false;
            try {
                sigOffline.fetchCandidates("sess_01", "host");
            } catch (Exception e) {
                sigFailed = true;
            }
            assertTrue(sigFailed, "signaling offline fails independently");

            long now = System.currentTimeMillis();
            String longCode = ConnectionCode.encodeLongCode("offlineTicketABC", List.of(
                    DirectCandidate.address(DirectCandidate.CandidateType.IPV6_GLOBAL, "2001:db8::99", 25565, now)
            ), now);
            ConnectionCode.Parsed parsed = ConnectionCode.parse(longCode, now, 60_000L);
            assertTrue(parsed.isValid() && parsed.hasGlobalIpv6(), "long code works with both backends offline");
        });
    }

    private static void testHolePunchClockSkewAndFormatting() {
        run("HolePunchCoordinator clock-skew delay clamping and address formatting", () -> {
            long serverNow = 1_700_000_000_000L;
            long punchAt = serverNow + 400L;
            long skewedClientNow = serverNow + 60_000L;
            assertEquals(400L, HolePunchCoordinator.computePunchDelayMs(punchAt, serverNow, skewedClientNow), "clock skew compensated");
            assertEquals(2000L, HolePunchCoordinator.computePunchDelayMs(serverNow + 9000L, serverNow, skewedClientNow), "clamped to 2000ms");
            assertEquals(0L, HolePunchCoordinator.computePunchDelayMs(serverNow - 100L, serverNow, skewedClientNow), "past punchAt clamped to 0");

            String[] addrs = HolePunchCoordinator.toSocketAddrStrings(List.of(
                    DirectCandidate.address(DirectCandidate.CandidateType.IPV4_STUN, "203.0.113.5", 45678, serverNow),
                    DirectCandidate.address(DirectCandidate.CandidateType.IPV6_GLOBAL, "2001:db8::7", 25565, serverNow),
                    DirectCandidate.irohTicket("shouldBeIgnored", serverNow)
            ));
            assertEquals(2, addrs.length, "ticket excluded");
            assertEquals("203.0.113.5:45678", addrs[0], "ipv4 formatted");
            assertEquals("[2001:db8::7]:25565", addrs[1], "ipv6 bracketed");

            DirectCandidate parsedV4 = HolePunchCoordinator.parseReflexiveAddr("203.0.113.5:45678", serverNow);
            assertTrue(parsedV4 != null && parsedV4.host().equals("203.0.113.5") && parsedV4.port() == 45678, "reflexive v4 parsed");
            DirectCandidate parsedV6 = HolePunchCoordinator.parseReflexiveAddr("[2001:db8::7]:25565", serverNow);
            assertTrue(parsedV6 != null && parsedV6.host().equals("2001:db8::7") && parsedV6.port() == 25565, "reflexive v6 parsed");
            assertEquals(null, HolePunchCoordinator.parseReflexiveAddr("bad", serverNow), "malformed returns null");
        });
    }

    private static void testHolePunchSymmetricNatAndPendingStash() {
        run("HolePunchCoordinator Symmetric NAT detection and pending guest stash", () -> {
            long now = System.currentTimeMillis();
            DirectCandidate a = DirectCandidate.address(DirectCandidate.CandidateType.IPV4_STUN, "203.0.113.5", 40001, now);
            DirectCandidate b = DirectCandidate.address(DirectCandidate.CandidateType.IPV4_STUN, "203.0.113.5", 40001, now);
            DirectCandidate c = DirectCandidate.address(DirectCandidate.CandidateType.IPV4_STUN, "203.0.113.5", 50002, now);
            DirectCandidate d = DirectCandidate.address(DirectCandidate.CandidateType.IPV4_STUN, "203.0.113.6", 40001, now);
            assertFalse(HolePunchCoordinator.isLikelySymmetricNat(a, b), "same port is not symmetric");
            assertTrue(HolePunchCoordinator.isLikelySymmetricNat(a, c), "different port indicates symmetric NAT");
            assertTrue(HolePunchCoordinator.isLikelySymmetricNat(a, d), "different public IP indicates symmetric NAT");

            HolePunchCoordinator.stashPendingGuestPunch("ticketA", new String[]{"203.0.113.5:40001"}, now + 400L);
            assertEquals(0, HolePunchCoordinator.consumePendingHostAddrs("otherTicket").length, "wrong ticket ignored");
            HolePunchCoordinator.stashPendingGuestPunch("ticketB", new String[]{"203.0.113.5:40001"}, now + 400L);
            String[] consumed = HolePunchCoordinator.consumePendingHostAddrs("ticketB");
            assertEquals(1, consumed.length, "matching ticket consumes stash");
            assertEquals(0, HolePunchCoordinator.consumePendingHostAddrs("ticketB").length, "stash consumed only once");
        });
    }

    private static void testSignalingClientMultiGuestAndServerNow() {
        run("SignalingClient parses serverNowMs, peerId, and signals array", () -> {
            HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            int port = server.getAddress().getPort();
            server.createContext("/", ex -> {
                String path = ex.getRequestURI().getPath();
                String method = ex.getRequestMethod();
                byte[] resp;
                if ("POST".equals(method) && path.endsWith("/ready")) {
                    resp = "{\"punchAtMs\":1700000000400,\"serverNowMs\":1700000000000,\"peerId\":\"p_guest1\"}".getBytes(StandardCharsets.UTF_8);
                } else if ("GET".equals(method) && path.endsWith("/candidates")) {
                    resp = ("{\"sessionId\":\"sess_m\",\"role\":\"guest\",\"serverNowMs\":1700000000100,"
                            + "\"punchAtMs\":1700000000500,"
                            + "\"signals\":[{\"peerId\":\"p_guest1\",\"punchAtMs\":1700000000400,\"readyAtMs\":1700000000000},"
                            + "{\"peerId\":\"p_guest2\",\"punchAtMs\":1700000000500,\"readyAtMs\":1700000000100}],"
                            + "\"candidates\":[{\"type\":\"IPV4_STUN\",\"host\":\"203.0.113.20\",\"port\":41000,\"ts\":1700000000000}]}")
                            .getBytes(StandardCharsets.UTF_8);
                } else {
                    resp = "{\"stored\":1}".getBytes(StandardCharsets.UTF_8);
                }
                ex.getResponseHeaders().add("Content-Type", "application/json");
                ex.sendResponseHeaders(200, resp.length);
                try (OutputStream out = ex.getResponseBody()) {
                    out.write(resp);
                }
            });
            server.start();
            try {
                BackendClients.SignalingClient sig = new BackendClients.SignalingClient("http://127.0.0.1:" + port, 2000, 0);
                BackendClients.ReadySignal rs = sig.signalReadyRecord("sess_m", "guest", "p_guest1");
                assertEquals(1700000000400L, rs.punchAtMs(), "ready punchAtMs");
                assertEquals(1700000000000L, rs.serverNowMs(), "ready serverNowMs");
                BackendClients.SignalingSnapshot snap = sig.fetchSnapshot("sess_m", "guest");
                assertEquals(1700000000100L, snap.serverNowMs(), "snapshot serverNowMs");
                assertEquals(2, snap.signals().size(), "two guest signals");
                assertEquals("p_guest1", snap.signals().get(0).peerId(), "first peerId");
                assertEquals("p_guest2", snap.signals().get(1).peerId(), "second peerId");
            } finally {
                server.stop(0);
            }
        });
    }

    @FunctionalInterface
    private interface TestCase {
        void run() throws Exception;
    }

    private static void run(String name, TestCase tc) {
        try {
            tc.run();
            passed++;
            System.out.println("[PASS] " + name);
        } catch (Throwable t) {
            failed++;
            System.out.println("[FAIL] " + name + " -> " + t);
        }
    }

    private static void assertTrue(boolean cond, String msg) {
        if (!cond) throw new AssertionError(msg);
    }

    private static void assertFalse(boolean cond, String msg) {
        if (cond) throw new AssertionError(msg);
    }

    private static void assertEquals(Object expected, Object actual, String msg) {
        if (expected == null ? actual != null : !expected.equals(actual)) {
            throw new AssertionError(msg + " (expected=" + expected + ", actual=" + actual + ")");
        }
    }
}
