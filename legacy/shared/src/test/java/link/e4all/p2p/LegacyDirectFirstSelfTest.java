package link.e4all.p2p;

import com.google.gson.Gson;
import com.google.gson.JsonArray;
import com.google.gson.JsonObject;

import java.io.BufferedReader;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.lang.reflect.Field;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Base64;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

public final class LegacyDirectFirstSelfTest {
    private static final String WS_GUID = "258EAFA5-E914-47DA-95CA-C5AB0DC85B11";
    private static final Gson GSON = new Gson();
    private static int passed = 0;

    public static void main(String[] args) throws Exception {
        testDirectWinBeforeThreshold();
        testSlowDirectWinAfterThresholdKeepsDirectAlive();
        testRetryableFailureTriggersSingleAdditionalRun();
        testNonRetryableFailuresNeverTriggerSignaling();
        testBudgetExpiryAndCancel();
        testConfigMigrationAndStunParsing();
        testPendingGuestPunchCleanup();
        testWebSocketHandshakeAndMessages();
        testWebSocketIncompatibleStatus();
        testLegacyInviteTokensAndPayloads();
        testWebSocketProtocolPingAndPong();
        testGuestWebSocketFastPathAndOldWorkerError();
        testHostInviteFramesOverWebSocket();
        testHostInviteOldWorkerUnsupportedFallback();
        testHostInviteFrameErrorCodeCollision();
        testLegacyHostSessionCoordinatorOverWebSocket();
        testLegacyHostSessionCoordinatorOldWorkerHttpFallback();
        testLongCodeSessionIdRoundTrip();
        System.out.println("PASS: " + passed + " legacy Direct First tests succeeded.");
    }

    private static void testDirectWinBeforeThreshold() {
        JoinStateMachine sm = new JoinStateMachine(2_000, 30_000, true);
        assertEq(JoinState.RESOLVING, sm.state(), "initial state");
        sm.beginDirect(0L);
        assertEq(JoinState.DIRECT_CONNECTING, sm.state(), "beginDirect state");
        JoinStateMachine.Step win = sm.runSucceeded(1, 500_000_000L);
        assertTrue(win.terminal && win.success && !win.usedSignaling, "direct win before threshold");
        assertTrue(!sm.signalingStarted(), "signaling must not start");
        passed++;
    }

    private static void testSlowDirectWinAfterThresholdKeepsDirectAlive() {
        JoinStateMachine sm = new JoinStateMachine(2_000, 30_000, true);
        sm.beginDirect(0L);
        JoinStateMachine.Step thr = sm.thresholdElapsed(2_000_000_000L);
        assertEq(JoinStateMachine.Action.START_SIGNALING, thr.action, "threshold starts signaling");
        assertEq(JoinState.SIGNALING_PREPARING, thr.state, "state while signaling");
        assertTrue(!thr.terminal, "direct attempt must not be aborted");
        JoinStateMachine.Step sigDone = sm.signalingCompleted(true, false, 2_300_000_000L);
        assertEq(JoinStateMachine.Action.NONE, sigDone.action, "still waiting on direct");
        assertEq(JoinState.DIRECT_CONNECTING, sigDone.state, "back to direct connecting");
        JoinStateMachine.Step win = sm.runSucceeded(1, 2_800_000_000L);
        assertTrue(win.terminal && win.success && !win.usedSignaling, "original direct wins");
        assertEq(JoinStateMachine.Action.NONE, sm.runFailed(1, JoinStateMachine.FailureKind.RETRYABLE, 3_000_000_000L).action,
                "late event ignored");
        passed++;
    }

    private static void testRetryableFailureTriggersSingleAdditionalRun() {
        JoinStateMachine sm = new JoinStateMachine(2_000, 30_000, true);
        sm.beginDirect(0L);
        JoinStateMachine.Step fail1 = sm.runFailed(1, JoinStateMachine.FailureKind.RETRYABLE, 1_000_000_000L);
        assertEq(JoinStateMachine.Action.START_SIGNALING, fail1.action, "starts signaling on retryable failure");
        JoinStateMachine.Step sigOk = sm.signalingCompleted(true, false, 1_500_000_000L);
        assertEq(JoinStateMachine.Action.START_ADDITIONAL_RUN, sigOk.action, "starts single additional run");
        JoinStateMachine.Step win2 = sm.runSucceeded(2, 2_200_000_000L);
        assertTrue(win2.terminal && win2.success && win2.usedSignaling, "second run succeeds via signaling");
        passed++;
    }

    private static void testNonRetryableFailuresNeverTriggerSignaling() {
        JoinStateMachine.FailureKind[] kinds = {
                JoinStateMachine.FailureKind.AUTH_PASSWORD,
                JoinStateMachine.FailureKind.INVALID_CODE,
                JoinStateMachine.FailureKind.REFUSED,
                JoinStateMachine.FailureKind.INCOMPATIBLE,
                JoinStateMachine.FailureKind.CANCELLED
        };
        for (int i = 0; i < kinds.length; i++) {
            JoinStateMachine sm = new JoinStateMachine(2_000, 30_000, true);
            sm.beginDirect(0L);
            JoinStateMachine.Step step = sm.runFailed(1, kinds[i], 500_000_000L);
            assertEq(JoinStateMachine.Action.NONE == step.action || kinds[i] == JoinStateMachine.FailureKind.CANCELLED, true,
                    "no signaling for " + kinds[i]);
            assertTrue(step.terminal && !step.success, "terminal failure for " + kinds[i]);
            assertTrue(!sm.signalingStarted(), "signaling must not start for " + kinds[i]);
        }
        passed++;
    }

    private static void testBudgetExpiryAndCancel() {
        JoinStateMachine sm = new JoinStateMachine(2_000, 10_000, true);
        sm.beginDirect(0L);
        JoinStateMachine.Step exp = sm.budgetExpired(10_000_000_000L);
        assertEq(JoinStateMachine.Action.CANCEL_TRANSPORT, exp.action, "budget expiry cancels transport");
        assertTrue(exp.terminal && !exp.success, "budget expiry terminal");
        assertEq(JoinState.FAILED, exp.state, "budget expiry state FAILED");

        JoinStateMachine sm2 = new JoinStateMachine(2_000, 10_000, true);
        sm2.beginDirect(0L);
        JoinStateMachine.Step cancelled = sm2.cancel(500_000_000L);
        assertEq(JoinStateMachine.Action.CANCEL_TRANSPORT, cancelled.action, "cancel cancels transport");
        assertEq(JoinState.CANCELLED, cancelled.state, "cancel state CANCELLED");
        passed++;
    }

    private static void testConfigMigrationAndStunParsing() {
        LegacyP2PConfig cfg = new LegacyP2PConfig(
                "https://e4all-invite-code-worker.e4all.workers.dev/",
                LegacyP2PConfig.RETIRED_SIGNALING_SERVICE_URL,
                15_000,
                2_000,
                "stun.cloudflare.com, stun.l.google.com:19302",
                false
        );
        assertEq("https://e4all-invite-code-worker.e4all.workers.dev", cfg.inviteCodeServiceUrl, "invite url trimmed");
        assertEq(LegacyP2PConfig.DEFAULT_SIGNALING_SERVICE_URL, cfg.signalingServiceUrl, "retired signaling url migrated");
        assertEq(2, cfg.stunServers.length, "stun count");
        assertEq("stun.cloudflare.com:3478", cfg.stunServers[0], "default stun port appended");
        assertEq("stun.l.google.com:19302", cfg.stunServers[1], "explicit stun port preserved");
        passed++;
    }

    private static void testPendingGuestPunchCleanup() {
        LegacyHolePunchCoordinator.stashPendingGuestPunch("ticket-a", new String[]{"1.2.3.4:1234"}, System.currentTimeMillis());
        LegacyHolePunchCoordinator.clearPendingGuestPunch("ticket-b");
        String[] wrongConsume = LegacyHolePunchCoordinator.consumePendingHostAddrs("ticket-b");
        assertEq(0, wrongConsume.length, "wrong ticket returns empty");

        LegacyHolePunchCoordinator.stashPendingGuestPunch("ticket-a", new String[]{"1.2.3.4:1234"}, System.currentTimeMillis());
        String[] rightConsume = LegacyHolePunchCoordinator.consumePendingHostAddrs("ticket-a");
        assertEq(1, rightConsume.length, "matching ticket consumes host addrs");
        assertEq(0, LegacyHolePunchCoordinator.consumePendingHostAddrs("ticket-a").length, "consumed once");
        passed++;
    }

    private static void testWebSocketHandshakeAndMessages() throws Exception {
        final ServerSocket server = new ServerSocket(0);
        final int port = server.getLocalPort();
        final CountDownLatch gotWelcome = new CountDownLatch(1);
        final CountDownLatch serverGotText = new CountDownLatch(1);
        final AtomicReference<String> receivedByClient = new AtomicReference<String>();

        Thread t = new Thread(() -> {
            try {
                Socket s = server.accept();
                BufferedReader r = new BufferedReader(new InputStreamReader(s.getInputStream(), StandardCharsets.ISO_8859_1));
                String line;
                String wsKey = null;
                while ((line = r.readLine()) != null && !line.isEmpty()) {
                    if (line.toLowerCase().startsWith("sec-websocket-key:")) {
                        wsKey = line.substring(line.indexOf(':') + 1).trim();
                    }
                }
                MessageDigest sha1 = MessageDigest.getInstance("SHA-1");
                String accept = Base64.getEncoder().encodeToString(
                        sha1.digest((wsKey + WS_GUID).getBytes(StandardCharsets.ISO_8859_1)));
                OutputStream out = s.getOutputStream();
                String resp = "HTTP/1.1 101 Switching Protocols\r\n"
                        + "Upgrade: websocket\r\n"
                        + "Connection: Upgrade\r\n"
                        + "Sec-WebSocket-Accept: " + accept + "\r\n\r\n";
                out.write(resp.getBytes(StandardCharsets.ISO_8859_1));
                out.flush();

                // Send unmasked text frame "welcome" to client
                byte[] msg = "{\"type\":\"welcome\"}".getBytes(StandardCharsets.UTF_8);
                out.write(0x81);
                out.write(msg.length);
                out.write(msg);
                out.flush();

                // Read masked client frame header (enough to confirm client sent a valid text frame)
                InputStream in = s.getInputStream();
                int b0 = in.read();
                int b1 = in.read();
                if ((b0 & 0x0F) == 0x1 && (b1 & 0x80) != 0) {
                    serverGotText.countDown();
                }
                s.close();
            } catch (Throwable ignored) {
            } finally {
                try { server.close(); } catch (Throwable ignored) {}
            }
        }, "ws-mock-server");
        t.setDaemon(true);
        t.start();

        LegacyWebSocketClient ws = LegacyWebSocketClient.connect(
                URI.create("ws://127.0.0.1:" + port + "/api/v1/sessions/test/ws?role=host"),
                3_000,
                false,
                new LegacyWebSocketClient.Listener() {
                    @Override
                    public void onOpen(LegacyWebSocketClient client) {}
                    @Override
                    public void onText(LegacyWebSocketClient client, String text) {
                        receivedByClient.set(text);
                        gotWelcome.countDown();
                    }
                    @Override
                    public void onClose(LegacyWebSocketClient client, int statusCode, String reason) {}
                    @Override
                    public void onError(LegacyWebSocketClient client, Throwable error) {}
                });
        try {
            assertTrue(gotWelcome.await(3, TimeUnit.SECONDS), "client received welcome frame");
            assertEq("{\"type\":\"welcome\"}", receivedByClient.get(), "welcome payload");
            ws.sendText("{\"type\":\"ping\",\"seq\":1}");
            assertTrue(serverGotText.await(3, TimeUnit.SECONDS), "server received masked text frame");
        } finally {
            ws.close();
        }
        passed++;
    }

    private static void testWebSocketIncompatibleStatus() throws Exception {
        final ServerSocket server = new ServerSocket(0);
        final int port = server.getLocalPort();
        Thread t = new Thread(() -> {
            try {
                Socket s = server.accept();
                BufferedReader r = new BufferedReader(new InputStreamReader(s.getInputStream(), StandardCharsets.ISO_8859_1));
                String line;
                while ((line = r.readLine()) != null && !line.isEmpty()) {}
                OutputStream out = s.getOutputStream();
                out.write("HTTP/1.1 426 Upgrade Required\r\nContent-Length: 0\r\n\r\n".getBytes(StandardCharsets.ISO_8859_1));
                out.flush();
                s.close();
            } catch (Throwable ignored) {
            } finally {
                try { server.close(); } catch (Throwable ignored) {}
            }
        }, "ws-mock-426");
        t.setDaemon(true);
        t.start();

        boolean got426 = false;
        try {
            LegacyWebSocketClient.connect(URI.create("ws://127.0.0.1:" + port + "/ws"), 3_000, false, null);
        } catch (LegacyWebSocketClient.HandshakeException he) {
            got426 = he.httpStatus == 426 && LegacyHolePunchCoordinator.isIncompatibleWorkerStatus(he.httpStatus);
        }
        assertTrue(got426, "426 handshake rejected as incompatible");
        passed++;
    }

    private static void testLegacyInviteTokensAndPayloads() {
        Set<String> seenCodes = new HashSet<String>();
        for (int i = 0; i < 100; i++) {
            String code = LegacyInviteTokens.generateShortCode();
            assertTrue(code.matches("[0-9A-HJKMNP-TV-Z]{4}-[0-9A-HJKMNP-TV-Z]{4}"),
                    "short code format: " + code);
            seenCodes.add(code);
        }
        assertTrue(seenCodes.size() > 50, "short codes should be random");
        String token = LegacyInviteTokens.generateDeleteToken();
        assertTrue(token.matches("[A-Za-z0-9_-]{32}"), "delete token format: " + token);
        String requestId = LegacyInviteTokens.generateRequestId();
        assertTrue(requestId.length() >= 16, "requestId length");

        JsonObject payload = LegacySignalingClient.buildCreatePayload(
                "v1_abcdefghij", "sess123", 999_999, 999_999,
                "AB12-CD34", token, requestId);
        assertEq("v1_abcdefghij", payload.get("invite").getAsString(), "invite payload");
        assertEq("session", payload.get("mode").getAsString(), "mode");
        assertEq(86_400, payload.get("ttlSeconds").getAsInt(), "ttl clamped");
        assertEq(43_200, payload.get("leaseSeconds").getAsInt(), "lease clamped");
        assertEq("AB12-CD34", payload.get("code").getAsString(), "requested code");
        assertEq(token, payload.get("deleteToken").getAsString(), "requested token");
        assertEq(requestId, payload.get("requestId").getAsString(), "requestId");

        JsonObject oldResponse = new JsonObject();
        oldResponse.addProperty("code", "ZZ99-YY88");
        oldResponse.addProperty("sessionId", "server-session");
        oldResponse.addProperty("expiresAt", 123_456L);
        oldResponse.addProperty("deleteToken", "server-token");
        LegacySignalingClient.CreatedInvite oldParsed =
                LegacySignalingClient.parseCreated(oldResponse, "fallback-session", "client-token");
        assertEq("ZZ99-YY88", oldParsed.code, "old worker code");
        assertEq("server-session", oldParsed.sessionId, "old worker session");
        assertEq("server-token", oldParsed.deleteToken, "old worker token");
        assertEq(123_456L, oldParsed.expiresAtMs, "old worker expiry");

        JsonObject minimal = new JsonObject();
        minimal.addProperty("code", "AB12-CD34");
        LegacySignalingClient.CreatedInvite fallback =
                LegacySignalingClient.parseCreated(minimal, "fallback-session", "client-token");
        assertEq("fallback-session", fallback.sessionId, "session fallback");
        assertEq("client-token", fallback.deleteToken, "token fallback");

        JsonObject end = LegacySignalingClient.buildSessionEndPayload(
                "AB12-CD34", token, "delete", "sess123", "session");
        assertEq("AB12-CD34", end.get("code").getAsString(), "end code");
        assertEq(token, end.get("deleteToken").getAsString(), "end token");
        assertEq("delete", end.get("action").getAsString(), "end action");
        assertEq("sess123", end.get("expectedSessionId").getAsString(), "end expectedSessionId");
        assertEq("session", end.get("mode").getAsString(), "end mode");
        passed++;
    }

    private static void testWebSocketProtocolPingAndPong() throws Exception {
        final AtomicReference<Boolean> gotPong = new AtomicReference<Boolean>(false);
        final AtomicReference<Boolean> gotPing = new AtomicReference<Boolean>(false);
        final CountDownLatch serverDone = new CountDownLatch(1);
        MockServer server = new MockServer(conn -> {
            try {
                conn.sendFrame(0x9, "pi".getBytes(StandardCharsets.UTF_8));
                conn.sendText("{\"type\":\"welcome\"}");
                for (int i = 0; i < 6 && !(gotPong.get() && gotPing.get()); i++) {
                    WsFrame frame = conn.read();
                    if (frame == null) break;
                    if (frame.opcode == 0xA && "pi".equals(new String(frame.payload, StandardCharsets.UTF_8))) {
                        gotPong.set(true);
                    }
                    if (frame.opcode == 0x9 && frame.payload.length == 3
                            && frame.payload[0] == 1 && frame.payload[1] == 2 && frame.payload[2] == 3) {
                        gotPing.set(true);
                    }
                }
                conn.sendFrame(0xA, new byte[]{7});
            } finally {
                serverDone.countDown();
            }
        });
        final CountDownLatch gotWelcome = new CountDownLatch(1);
        final AtomicReference<String> receivedText = new AtomicReference<String>();
        LegacyWebSocketClient ws = null;
        try {
            ws = LegacyWebSocketClient.connect(
                    URI.create("ws://127.0.0.1:" + server.port() + "/ws"),
                    2_000,
                    false,
                    new LegacyWebSocketClient.Listener() {
                        @Override
                        public void onOpen(LegacyWebSocketClient client) {}
                        @Override
                        public void onText(LegacyWebSocketClient client, String text) {
                            receivedText.set(text);
                            gotWelcome.countDown();
                        }
                        @Override
                        public void onClose(LegacyWebSocketClient client, int statusCode, String reason) {}
                        @Override
                        public void onError(LegacyWebSocketClient client, Throwable error) {}
                    });
            assertTrue(gotWelcome.await(3, TimeUnit.SECONDS), "welcome after protocol ping");
            assertEq("{\"type\":\"welcome\"}", receivedText.get(), "welcome text only");
            ws.sendPing(new byte[]{1, 2, 3});
            assertTrue(serverDone.await(3, TimeUnit.SECONDS), "mock server observed pong and client ping");
            assertTrue(gotPong.get(), "client answered protocol ping with pong");
            assertTrue(gotPing.get(), "client sent protocol ping frame");
        } finally {
            if (ws != null) ws.close();
            server.close();
        }
        assertNoServerError(server);
        passed++;
    }

    private static void testGuestWebSocketFastPathAndOldWorkerError() throws Exception {
        final AtomicReference<String> initFrame = new AtomicReference<String>();
        MockServer server = new MockServer(conn -> {
            WsFrame frame = conn.read();
            if (frame == null || frame.opcode != 0x1) return;
            String text = new String(frame.payload, StandardCharsets.UTF_8);
            initFrame.set(text);
            JsonObject req = GSON.fromJson(text, JsonObject.class);
            long now = System.currentTimeMillis();
            JsonObject ready = new JsonObject();
            ready.addProperty("type", "guest_ready");
            ready.addProperty("requestId", req.get("requestId").getAsString());
            JsonArray hostCandidates = new JsonArray();
            JsonObject host = new JsonObject();
            host.addProperty("type", "IPV4_STUN");
            host.addProperty("host", "192.0.2.10");
            host.addProperty("port", 12345);
            host.addProperty("ts", 111L);
            hostCandidates.add(host);
            ready.add("candidates", hostCandidates);
            ready.addProperty("punchAtMs", now + 1200L);
            ready.addProperty("serverNowMs", now);
            conn.sendJson(ready);
        });
        Method method = LegacyHolePunchCoordinator.class.getDeclaredMethod(
                "tryGuestJoinOverWebSocket",
                LegacySignalingClient.class, String.class, String.class, List.class);
        method.setAccessible(true);
        LegacySignalingClient signaling = new LegacySignalingClient(
                "http://127.0.0.1:" + server.port(), 2_000, false);
        List<DirectCandidate> guestCandidates = Collections.singletonList(
                DirectCandidate.address(DirectCandidate.CandidateType.IPV4_STUN, "198.51.100.7", 5555, 222L));
        Object result;
        try {
            result = method.invoke(null, signaling, "sess123", "peer-1", guestCandidates);
        } finally {
            server.close();
        }
        JsonObject sent = GSON.fromJson(initFrame.get(), JsonObject.class);
        assertEq("guest_init", sent.get("type").getAsString(), "guest_init type");
        assertTrue(!sent.get("requestId").getAsString().isEmpty(), "guest_init requestId");
        JsonArray sentCandidates = sent.getAsJsonArray("candidates");
        assertEq(1, sentCandidates.size(), "guest candidate count");
        JsonObject sentCandidate = sentCandidates.get(0).getAsJsonObject();
        assertEq("IPV4_STUN", sentCandidate.get("type").getAsString(), "guest candidate type");
        assertEq("198.51.100.7", sentCandidate.get("host").getAsString(), "guest candidate host");
        assertEq(5555, sentCandidate.get("port").getAsInt(), "guest candidate port");
        assertEq(222L, sentCandidate.get("ts").getAsLong(), "guest candidate ts");

        @SuppressWarnings("unchecked")
        List<DirectCandidate> hostCandidates = (List<DirectCandidate>) getPrivateField(result, "hostCandidates");
        assertEq(1, hostCandidates.size(), "guest_ready host candidates");
        DirectCandidate host = hostCandidates.get(0);
        assertEq("192.0.2.10", host.host(), "host candidate host");
        assertEq(12345, host.port(), "host candidate port");
        assertEq(DirectCandidate.CandidateType.IPV4_STUN, host.type(), "host candidate type");
        assertTrue(((Long) getPrivateField(result, "punchAtMs")).longValue() > 0L, "punchAtMs parsed");
        assertTrue(((Long) getPrivateField(result, "serverNowMs")).longValue() > 0L, "serverNowMs parsed");
        assertNoServerError(server);

        MockServer oldWorker = new MockServer(conn -> {
            WsFrame frame = conn.read();
            if (frame != null) {
                conn.sendText("{\"type\":\"error\",\"error\":\"unsupported_message_type\"}");
            }
        });
        try {
            LegacySignalingClient oldSignaling = new LegacySignalingClient(
                    "http://127.0.0.1:" + oldWorker.port(), 2_000, false);
            try {
                method.invoke(null, oldSignaling, "sess123", "peer-1", guestCandidates);
                throw new AssertionError("Expected old worker guest_init error");
            } catch (InvocationTargetException ite) {
                assertTrue(ite.getCause() instanceof IOException,
                        "guest_init error should fall back to HTTP: " + ite.getCause());
                assertTrue(String.valueOf(ite.getCause().getMessage()).contains("unsupported_message_type"),
                        "guest_init error code preserved: " + ite.getCause().getMessage());
            }
        } finally {
            oldWorker.close();
        }
        assertNoServerError(oldWorker);
        passed++;
    }

    private static void testHostInviteFramesOverWebSocket() throws Exception {
        final AtomicReference<JsonObject> createRequest = new AtomicReference<JsonObject>();
        final AtomicReference<JsonObject> heartbeatRequest = new AtomicReference<JsonObject>();
        final AtomicReference<JsonObject> endRequest = new AtomicReference<JsonObject>();
        final CountDownLatch wsDone = new CountDownLatch(1);
        MockServer server = new MockServer(conn -> {
            try {
                conn.sendText("{\"type\":\"welcome\",\"sessionId\":\"sess123\","
                        + "\"capabilities\":[\"invite_lifecycle\",\"protocol_ping\"]}");
                while (true) {
                    WsFrame frame = conn.read();
                    if (frame == null || frame.opcode == 0x8) break;
                    if (frame.opcode != 0x1) continue;
                    JsonObject msg = GSON.fromJson(new String(frame.payload, StandardCharsets.UTF_8), JsonObject.class);
                    String type = msg.get("type").getAsString();
                    String requestId = msg.has("requestId") ? msg.get("requestId").getAsString() : "";
                    long now = System.currentTimeMillis();
                    JsonObject response = new JsonObject();
                    if ("invite_create".equals(type)) {
                        createRequest.set(msg);
                        response.addProperty("type", "invite_created");
                        response.addProperty("requestId", requestId);
                        response.addProperty("code", msg.get("code").getAsString());
                        if (msg.has("sessionId")) {
                            response.addProperty("sessionId", msg.get("sessionId").getAsString());
                        }
                        response.addProperty("createdAt", now);
                        response.addProperty("expiresAt", now + 86_400_000L);
                        response.addProperty("ttlSeconds", 86_400);
                        response.addProperty("mode", "session");
                        response.addProperty("leaseExpiresAt", now + 180_000L);
                        conn.sendJson(response);
                    } else if ("invite_heartbeat".equals(type)) {
                        heartbeatRequest.set(msg);
                        response.addProperty("type", "invite_heartbeat_ack");
                        response.addProperty("requestId", requestId);
                        response.addProperty("code", msg.get("code").getAsString());
                        response.addProperty("active", true);
                        response.addProperty("leaseExpiresAt", now + 60_000L);
                        conn.sendJson(response);
                    } else if ("session_end".equals(type)) {
                        endRequest.set(msg);
                        response.addProperty("type", "session_ended");
                        response.addProperty("requestId", requestId);
                        response.addProperty("ok", true);
                        response.addProperty("code", msg.has("code") ? msg.get("code").getAsString() : "");
                        response.addProperty("action", msg.has("action") ? msg.get("action").getAsString() : "");
                        conn.sendJson(response);
                    }
                }
            } finally {
                wsDone.countDown();
            }
        });
        LegacySignalingClient signaling = new LegacySignalingClient(
                "http://127.0.0.1:" + server.port(), 2_000, false);
        LegacyHolePunchCoordinator.HostHandle handle = LegacyHolePunchCoordinator.startHost(
                signaling, "sess123", null, Collections.<DirectCandidate>emptyList(), null);
        try {
            assertTrue(handle.awaitInviteReady(3_000L), "host WS advertises invite lifecycle");
            String code = "AB12-CD34";
            String token = LegacyInviteTokens.generateDeleteToken();
            String requestId = LegacyInviteTokens.generateRequestId();
            LegacySignalingClient.CreatedInvite created = handle.createInvite(
                    "v1_longcode123", "sess123", 3600, 120, code, token, requestId);
            assertEq(code, created.code, "WS invite code");
            assertEq("sess123", created.sessionId, "WS invite session");
            assertEq(token, created.deleteToken, "WS invite token fallback");
            JsonObject create = createRequest.get();
            assertEq(code, create.get("code").getAsString(), "create wire code");
            assertEq(token, create.get("deleteToken").getAsString(), "create wire token");
            assertEq(requestId, create.get("requestId").getAsString(), "create wire requestId");
            assertEq("v1_longcode123", create.get("invite").getAsString(), "create wire invite");
            assertEq("session", create.get("mode").getAsString(), "create wire mode");
            assertEq(3600, create.get("ttlSeconds").getAsInt(), "create wire ttl");
            assertEq(120, create.get("leaseSeconds").getAsInt(), "create wire lease");
            assertEq("sess123", create.get("sessionId").getAsString(), "create wire sessionId");

            long lease = handle.heartbeatInvite(code, token, "sess123", 90);
            assertTrue(lease > System.currentTimeMillis() + 30_000L, "heartbeat lease extends");
            JsonObject heartbeat = heartbeatRequest.get();
            assertEq(code, heartbeat.get("code").getAsString(), "heartbeat wire code");
            assertEq(token, heartbeat.get("deleteToken").getAsString(), "heartbeat wire token");
            assertEq(90, heartbeat.get("leaseSeconds").getAsInt(), "heartbeat wire lease");
            assertEq("sess123", heartbeat.get("sessionId").getAsString(), "heartbeat wire session");

            JsonObject ended = handle.endSession(code, token, "delete", "sess123", "session");
            assertTrue(ended.get("ok").getAsBoolean(), "session_end ack");
            JsonObject end = endRequest.get();
            assertEq(code, end.get("code").getAsString(), "session_end wire code");
            assertEq(token, end.get("deleteToken").getAsString(), "session_end wire token");
            assertEq("delete", end.get("action").getAsString(), "session_end wire action");
            assertEq("sess123", end.get("expectedSessionId").getAsString(), "session_end wire expectedSessionId");
            assertEq("session", end.get("mode").getAsString(), "session_end wire mode");
        } finally {
            handle.close();
            assertTrue(wsDone.await(3, TimeUnit.SECONDS), "host mock WS handler finished");
            server.close();
        }
        assertNoServerError(server);
        passed++;
    }

    private static void testHostInviteOldWorkerUnsupportedFallback() throws Exception {
        final AtomicInteger createFrames = new AtomicInteger();
        final CountDownLatch wsDone = new CountDownLatch(1);
        MockServer server = new MockServer(conn -> {
            try {
                conn.sendText("{\"type\":\"welcome\",\"sessionId\":\"sess123\"}");
                while (true) {
                    WsFrame frame = conn.read();
                    if (frame == null || frame.opcode == 0x8) break;
                    if (frame.opcode != 0x1) continue;
                    JsonObject msg = GSON.fromJson(new String(frame.payload, StandardCharsets.UTF_8), JsonObject.class);
                    if ("invite_create".equals(msg.get("type").getAsString())) {
                        createFrames.incrementAndGet();
                        conn.sendText("{\"type\":\"error\",\"error\":\"unsupported_message_type\"}");
                    }
                }
            } finally {
                wsDone.countDown();
            }
        });
        LegacySignalingClient signaling = new LegacySignalingClient(
                "http://127.0.0.1:" + server.port(), 2_000, false);
        LegacyHolePunchCoordinator.HostHandle handle = LegacyHolePunchCoordinator.startHost(
                signaling, "sess123", null, Collections.<DirectCandidate>emptyList(), null);
        try {
            assertTrue(handle.awaitInviteReady(3_000L), "old worker welcome still permits initial invite attempt");
            try {
                handle.createInvite("v1_longcode123", "sess123", 3600, 120,
                        "AB12-CD34", LegacyInviteTokens.generateDeleteToken(), LegacyInviteTokens.generateRequestId());
                throw new AssertionError("Expected unsupported invite frame error");
            } catch (LegacyHolePunchCoordinator.InviteFramesUnsupportedException e) {
                assertTrue(e.permanentlyUnsupported(), "unsupported_message_type is permanent");
            }
            long startNanos = System.nanoTime();
            try {
                handle.createInvite("v1_longcode123", "sess123", 3600, 120,
                        "CD34-EF56", LegacyInviteTokens.generateDeleteToken(), LegacyInviteTokens.generateRequestId());
                throw new AssertionError("Expected remembered unsupported invite frames");
            } catch (LegacyHolePunchCoordinator.InviteFramesUnsupportedException e) {
                assertTrue(e.permanentlyUnsupported(), "unsupported state remembered");
                long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNanos);
                assertTrue(elapsedMs < 500L, "unsupported frames fail fast, took " + elapsedMs + "ms");
            }
            assertEq(1, createFrames.get(), "only first invite frame was sent");
        } finally {
            handle.close();
            assertTrue(wsDone.await(3, TimeUnit.SECONDS), "old-worker mock WS handler finished");
            server.close();
        }
        assertNoServerError(server);
        passed++;
    }

    private static void testHostInviteFrameErrorCodeCollision() throws Exception {
        final AtomicInteger createFrames = new AtomicInteger();
        final CountDownLatch wsDone = new CountDownLatch(1);
        MockServer server = new MockServer(conn -> {
            try {
                conn.sendText("{\"type\":\"welcome\",\"sessionId\":\"sess123\","
                        + "\"capabilities\":[\"invite_lifecycle\"]}");
                while (true) {
                    WsFrame frame = conn.read();
                    if (frame == null || frame.opcode == 0x8) break;
                    if (frame.opcode != 0x1) continue;
                    JsonObject msg = GSON.fromJson(new String(frame.payload, StandardCharsets.UTF_8), JsonObject.class);
                    String type = msg.get("type").getAsString();
                    String requestId = msg.has("requestId") ? msg.get("requestId").getAsString() : "";
                    if ("invite_create".equals(type)) {
                        int attempt = createFrames.incrementAndGet();
                        JsonObject response = new JsonObject();
                        response.addProperty("requestId", requestId);
                        if (attempt == 1) {
                            response.addProperty("type", "invite_error");
                            response.addProperty("operation", "invite_create");
                            response.addProperty("status", 409);
                            response.addProperty("error", "code_collision");
                            response.addProperty("message", "code already in use");
                        } else {
                            response.addProperty("type", "invite_created");
                            response.addProperty("code", msg.get("code").getAsString());
                            response.addProperty("sessionId", msg.get("sessionId").getAsString());
                            response.addProperty("createdAt", System.currentTimeMillis());
                            response.addProperty("expiresAt", System.currentTimeMillis() + 86_400_000L);
                            response.addProperty("mode", "session");
                        }
                        conn.sendJson(response);
                    }
                }
            } finally {
                wsDone.countDown();
            }
        });
        LegacySignalingClient signaling = new LegacySignalingClient(
                "http://127.0.0.1:" + server.port(), 2_000, false);
        LegacyHolePunchCoordinator.HostHandle handle = LegacyHolePunchCoordinator.startHost(
                signaling, "sess123", null, Collections.<DirectCandidate>emptyList(), null);
        try {
            assertTrue(handle.awaitInviteReady(3_000L), "host WS ready");
            try {
                handle.createInvite("v1_longcode123", "sess123", 3600, 120,
                        "AB12-CD34", LegacyInviteTokens.generateDeleteToken(), LegacyInviteTokens.generateRequestId());
                throw new AssertionError("Expected protocol invite_error");
            } catch (LegacyHolePunchCoordinator.InviteFrameException e) {
                assertEq(409, e.status(), "invite_error status");
                assertEq("code_collision", e.errorCode(), "invite_error code");
            }
            LegacySignalingClient.CreatedInvite created = handle.createInvite(
                    "v1_longcode123", "sess123", 3600, 120,
                    "CD34-EF56", LegacyInviteTokens.generateDeleteToken(), LegacyInviteTokens.generateRequestId());
            assertEq("CD34-EF56", created.code, "retry after invite_error uses WS");
            assertEq(2, createFrames.get(), "two invite_create frames sent");
        } finally {
            handle.close();
            assertTrue(wsDone.await(3, TimeUnit.SECONDS), "collision mock WS handler finished");
            server.close();
        }
        assertNoServerError(server);
        passed++;
    }

    private static void testLegacyHostSessionCoordinatorOverWebSocket() throws Exception {
        final AtomicReference<JsonObject> createRequest = new AtomicReference<JsonObject>();
        final AtomicReference<JsonObject> endRequest = new AtomicReference<JsonObject>();
        final CountDownLatch sessionEndSeen = new CountDownLatch(1);
        final CountDownLatch wsDone = new CountDownLatch(1);
        MockServer server = new MockServer(conn -> {
            try {
                conn.sendText("{\"type\":\"welcome\",\"sessionId\":\"sess123\","
                        + "\"capabilities\":[\"invite_lifecycle\",\"guest_init\",\"protocol_ping\"]}");
                while (true) {
                    WsFrame frame = conn.read();
                    if (frame == null || frame.opcode == 0x8) break;
                    if (frame.opcode != 0x1) continue;
                    JsonObject msg = GSON.fromJson(new String(frame.payload, StandardCharsets.UTF_8), JsonObject.class);
                    String type = msg.get("type").getAsString();
                    String requestId = msg.has("requestId") ? msg.get("requestId").getAsString() : "";
                    long now = System.currentTimeMillis();
                    if ("invite_create".equals(type)) {
                        createRequest.set(msg);
                        JsonObject response = new JsonObject();
                        response.addProperty("type", "invite_created");
                        response.addProperty("requestId", requestId);
                        response.addProperty("code", msg.get("code").getAsString());
                        response.addProperty("sessionId", msg.get("sessionId").getAsString());
                        response.addProperty("createdAt", now);
                        response.addProperty("expiresAt", now + 86_400_000L);
                        response.addProperty("ttlSeconds", 86_400);
                        response.addProperty("mode", "session");
                        response.addProperty("leaseExpiresAt", now + 180_000L);
                        conn.sendJson(response);
                    } else if ("session_end".equals(type)) {
                        endRequest.set(msg);
                        JsonObject response = new JsonObject();
                        response.addProperty("type", "session_ended");
                        response.addProperty("requestId", requestId);
                        response.addProperty("ok", true);
                        response.addProperty("code", msg.has("code") ? msg.get("code").getAsString() : "");
                        response.addProperty("action", msg.has("action") ? msg.get("action").getAsString() : "");
                        conn.sendJson(response);
                        sessionEndSeen.countDown();
                    }
                }
            } finally {
                wsDone.countDown();
            }
        });
        LegacyP2PConfig config = new LegacyP2PConfig(
                "http://127.0.0.1:" + server.port(),
                "http://127.0.0.1:" + server.port(),
                15_000, 2_000, "", false);
        LegacyHostSessionCoordinator coordinator = new LegacyHostSessionCoordinator(config);
        LegacyHostSessionCoordinator.RegistrationResult result =
                coordinator.startOrUpdate("v1_legacyShareCode", null);
        assertTrue(result.shortCode != null
                        && result.shortCode.matches("[0-9A-HJKMNP-TV-Z]{4}-[0-9A-HJKMNP-TV-Z]{4}"),
                "coordinator short code: " + result.shortCode);
        assertTrue(result.sessionId != null && result.sessionId.length() >= 6, "coordinator sessionId");
        assertTrue(result.deleteToken != null && result.deleteToken.length() >= 16, "coordinator deleteToken");
        assertTrue(result.signalingActive, "coordinator signaling active");
        JsonObject create = createRequest.get();
        assertEq("v1_legacyShareCode", create.get("invite").getAsString(), "coordinator create invite");
        assertEq("session", create.get("mode").getAsString(), "coordinator create mode");
        assertEq(86_400, create.get("ttlSeconds").getAsInt(), "coordinator create ttl");
        assertEq(180, create.get("leaseSeconds").getAsInt(), "coordinator create lease");
        assertEq(result.shortCode, create.get("code").getAsString(), "coordinator requested code");
        assertEq(result.deleteToken, create.get("deleteToken").getAsString(), "coordinator requested token");
        assertEq(result.sessionId, create.get("sessionId").getAsString(), "coordinator sessionId on wire");
        assertTrue(!create.get("requestId").getAsString().isEmpty(), "coordinator requestId on wire");
        assertEq(1, server.connections.get(), "coordinator uses one WS connection");
        assertEq(0, server.httpRequests.get(), "coordinator WS create uses no HTTP");

        coordinator.close();
        assertTrue(sessionEndSeen.await(3, TimeUnit.SECONDS), "coordinator sends session_end over WS");
        JsonObject end = endRequest.get();
        assertEq(result.shortCode, end.get("code").getAsString(), "coordinator session_end code");
        assertEq(result.deleteToken, end.get("deleteToken").getAsString(), "coordinator session_end token");
        assertEq("delete", end.get("action").getAsString(), "coordinator session_end action");
        assertEq(result.sessionId, end.get("expectedSessionId").getAsString(), "coordinator session_end session");
        assertEq("session", end.get("mode").getAsString(), "coordinator session_end mode");
        Thread.sleep(150L);
        assertEq(0, server.httpRequests.get(), "coordinator WS cleanup uses no HTTP");
        assertTrue(wsDone.await(3, TimeUnit.SECONDS), "coordinator mock WS handler finished");
        server.close();
        assertNoServerError(server);
        passed++;
    }

    private static void testLegacyHostSessionCoordinatorOldWorkerHttpFallback() throws Exception {
        final AtomicInteger wsCreateAttempts = new AtomicInteger();
        final AtomicReference<JsonObject> httpCreateBody = new AtomicReference<JsonObject>();
        final AtomicReference<String> httpCreateAuth = new AtomicReference<String>();
        final CountDownLatch wsDone = new CountDownLatch(1);
        final CountDownLatch fallbackCleanupSeen = new CountDownLatch(2);
        final AtomicReference<String> deleteInvitePath = new AtomicReference<String>();
        final AtomicReference<String> deleteInviteAuth = new AtomicReference<String>();
        final AtomicReference<String> clearSessionPath = new AtomicReference<String>();
        MockServer server = null;
        server = new MockServer(
                conn -> {
                    try {
                        conn.sendText("{\"type\":\"welcome\",\"sessionId\":\"old-worker\"}");
                        while (true) {
                            WsFrame frame = conn.read();
                            if (frame == null || frame.opcode == 0x8) break;
                            if (frame.opcode != 0x1) continue;
                            JsonObject msg = GSON.fromJson(
                                    new String(frame.payload, StandardCharsets.UTF_8), JsonObject.class);
                            if ("invite_create".equals(msg.get("type").getAsString())) {
                                wsCreateAttempts.incrementAndGet();
                                conn.sendText("{\"type\":\"error\",\"error\":\"unsupported_message_type\"}");
                            }
                        }
                    } finally {
                        wsDone.countDown();
                    }
                },
                new MockHttpHandler() {
                    @Override
                    public MockHttpResponse handle(MockHttpRequest request) {
                        if ("POST".equals(request.method) && "/api/v1/codes".equals(request.path)) {
                            httpCreateAuth.set(request.headers);
                            httpCreateBody.set(GSON.fromJson(request.body, JsonObject.class));
                            long now = System.currentTimeMillis();
                            JsonObject response = new JsonObject();
                            response.addProperty("code", "AB12-CD34");
                            response.addProperty("sessionId", httpCreateBody.get().get("sessionId").getAsString());
                            response.addProperty("createdAt", now);
                            response.addProperty("expiresAt", now + 86_400_000L);
                            response.addProperty("ttlSeconds", 86_400);
                            response.addProperty("mode", "session");
                            response.addProperty("leaseExpiresAt", now + 180_000L);
                            response.addProperty("deleteToken", "server-generated-token-123");
                            return new MockHttpResponse(201, response.toString());
                        }
                        if ("DELETE".equals(request.method) && request.path.startsWith("/api/v1/codes/")) {
                            deleteInvitePath.set(request.path);
                            deleteInviteAuth.set(request.headers);
                            fallbackCleanupSeen.countDown();
                            return new MockHttpResponse(200, "{\"deleted\":true}");
                        }
                        if ("DELETE".equals(request.method)
                                && request.path.startsWith("/api/v1/sessions/")) {
                            clearSessionPath.set(request.path);
                            fallbackCleanupSeen.countDown();
                            return new MockHttpResponse(200, "{\"deleted\":true}");
                        }
                        return new MockHttpResponse(404, "{\"error\":\"not_found\"}");
                    }
                });
        LegacyP2PConfig config = new LegacyP2PConfig(
                "http://127.0.0.1:" + server.port(),
                "http://127.0.0.1:" + server.port(),
                15_000, 2_000, "", false);
        LegacyHostSessionCoordinator coordinator = new LegacyHostSessionCoordinator(config);
        try {
            LegacyHostSessionCoordinator.RegistrationResult result =
                    coordinator.startOrUpdate("v1_oldWorkerShare", null);
            assertEq("AB12-CD34", result.shortCode, "coordinator uses HTTP fallback code");
            assertEq("server-generated-token-123", result.deleteToken, "coordinator uses HTTP fallback token");
            assertEq(1, wsCreateAttempts.get(), "coordinator attempted invite_create over WS once");
            JsonObject createBody = httpCreateBody.get();
            assertTrue(createBody != null, "coordinator fell back to HTTP invite create");
            assertEq("v1_oldWorkerShare", createBody.get("invite").getAsString(), "HTTP create invite");
            assertEq("session", createBody.get("mode").getAsString(), "HTTP create mode");
            assertEq(86_400, createBody.get("ttlSeconds").getAsInt(), "HTTP create ttl");
            assertEq(180, createBody.get("leaseSeconds").getAsInt(), "HTTP create lease");
            String requestedCode = createBody.get("code").getAsString();
            assertTrue(requestedCode.matches("[0-9A-HJKMNP-TV-Z]{4}-[0-9A-HJKMNP-TV-Z]{4}"),
                    "HTTP create requested code: " + requestedCode);
            assertTrue(createBody.get("deleteToken").getAsString().length() >= 16, "HTTP create requested token");
            assertTrue(!createBody.get("requestId").getAsString().isEmpty(), "HTTP create requestId");
            assertEq(result.sessionId, createBody.get("sessionId").getAsString(), "HTTP create sessionId");
            assertEq(1, server.httpRequests.get(), "only invite create used HTTP so far");

            coordinator.close();
            assertTrue(fallbackCleanupSeen.await(3, TimeUnit.SECONDS),
                    "fallback HTTP signaling clear and invite delete both ran");
            assertTrue(deleteInvitePath.get() != null && deleteInvitePath.get().contains("AB12-CD34"),
                    "fallback invite delete path: " + deleteInvitePath.get());
            String deleteAuth = deleteInviteAuth.get();
            assertTrue(deleteAuth != null
                            && deleteAuth.toLowerCase().contains("authorization: bearer server-generated-token-123"),
                    "fallback invite delete uses server-provided token");
            assertTrue(clearSessionPath.get() != null
                            && clearSessionPath.get().startsWith("/api/v1/sessions/")
                            && clearSessionPath.get().endsWith("/candidates"),
                    "fallback signaling clearSession path: " + clearSessionPath.get());
            assertEq(3, server.httpRequests.get(), "HTTP fallback does create + two cleanup calls");
            assertTrue(wsDone.await(3, TimeUnit.SECONDS), "old-worker coordinator mock WS handler finished");
        } finally {
            server.close();
        }
        assertNoServerError(server);
        passed++;
    }

    private static Object getPrivateField(Object target, String fieldName) throws Exception {
        Field field = target.getClass().getDeclaredField(fieldName);
        field.setAccessible(true);
        return field.get(target);
    }

    private static void assertNoServerError(MockServer server) {
        Throwable error = server.error.get();
        if (error != null) {
            throw new AssertionError("Mock server error: " + error, error);
        }
    }

    private static final class WsFrame {
        final int opcode;
        final byte[] payload;

        WsFrame(int opcode, byte[] payload) {
            this.opcode = opcode;
            this.payload = payload;
        }
    }

    private static byte[] readFully(InputStream in, int length) throws IOException {
        byte[] data = new byte[length];
        int offset = 0;
        while (offset < length) {
            int read = in.read(data, offset, length - offset);
            if (read < 0) throw new IOException("Unexpected EOF");
            offset += read;
        }
        return data;
    }

    private static WsFrame readClientFrame(InputStream in) throws IOException {
        int b0 = in.read();
        if (b0 < 0) return null;
        int b1 = in.read();
        if (b1 < 0) return null;
        int opcode = b0 & 0x0F;
        boolean masked = (b1 & 0x80) != 0;
        long len = b1 & 0x7F;
        if (len == 126L) {
            int hi = in.read();
            int lo = in.read();
            if ((hi | lo) < 0) throw new IOException("Unexpected EOF in frame length");
            len = ((long) hi << 8) | (long) lo;
        } else if (len == 127L) {
            len = 0L;
            for (int i = 0; i < 8; i++) {
                int b = in.read();
                if (b < 0) throw new IOException("Unexpected EOF in frame length");
                len = (len << 8) | (b & 0xFFL);
            }
        }
        if (len < 0L || len > 1024L * 1024L) {
            throw new IOException("Invalid WebSocket frame length: " + len);
        }
        byte[] mask = null;
        if (masked) {
            mask = readFully(in, 4);
        }
        byte[] payload = readFully(in, (int) len);
        if (mask != null) {
            for (int i = 0; i < payload.length; i++) {
                payload[i] = (byte) (payload[i] ^ mask[i & 3]);
            }
        }
        return new WsFrame(opcode, payload);
    }

    private static void writeServerFrame(OutputStream out, int opcode, byte[] payload) throws IOException {
        byte[] body = payload == null ? new byte[0] : payload;
        out.write(0x80 | (opcode & 0x0F));
        int len = body.length;
        if (len <= 125) {
            out.write(len);
        } else if (len <= 65_535) {
            out.write(126);
            out.write((len >> 8) & 0xFF);
            out.write(len & 0xFF);
        } else {
            out.write(127);
            long longLen = len;
            for (int i = 7; i >= 0; i--) {
                out.write((int) ((longLen >> (i * 8)) & 0xFF));
            }
        }
        out.write(body);
        out.flush();
    }

    private static String readHttpHeaders(InputStream in) throws IOException {
        ByteArrayOutputStream buf = new ByteArrayOutputStream();
        int state = 0;
        int b;
        while ((b = in.read()) != -1) {
            buf.write(b);
            if (state == 0 && b == '\r') {
                state = 1;
            } else if (state == 1 && b == '\n') {
                state = 2;
            } else if (state == 2 && b == '\r') {
                state = 3;
            } else if (state == 3 && b == '\n') {
                break;
            } else {
                state = (b == '\r') ? 1 : 0;
            }
            if (buf.size() > 32_768) {
                throw new IOException("HTTP headers too large");
            }
        }
        if (buf.size() == 0) return null;
        return new String(buf.toByteArray(), StandardCharsets.ISO_8859_1);
    }

    private static void writeHttpResponse(OutputStream out, int status, String body) throws IOException {
        byte[] bytes = (body == null ? "" : body).getBytes(StandardCharsets.UTF_8);
        String reason = status == 200 ? "OK" : status == 201 ? "Created" : status == 400 ? "Bad Request" : "Not Found";
        String headers = "HTTP/1.1 " + status + " " + reason + "\r\n"
                + "Content-Type: application/json\r\n"
                + "Content-Length: " + bytes.length + "\r\n"
                + "Connection: close\r\n\r\n";
        out.write(headers.getBytes(StandardCharsets.ISO_8859_1));
        out.write(bytes);
        out.flush();
    }

    private interface MockWsHandler {
        void handle(MockWsConnection connection) throws Exception;
    }

    private interface MockHttpHandler {
        MockHttpResponse handle(MockHttpRequest request) throws Exception;
    }

    private static final class MockHttpRequest {
        final String method;
        final String path;
        final String headers;
        final String body;

        MockHttpRequest(String method, String path, String headers, String body) {
            this.method = method;
            this.path = path;
            this.headers = headers;
            this.body = body;
        }
    }

    private static final class MockHttpResponse {
        final int status;
        final String body;

        MockHttpResponse(int status, String body) {
            this.status = status;
            this.body = body;
        }
    }

    private static final class MockWsConnection {
        final InputStream in;
        final OutputStream out;

        MockWsConnection(InputStream in, OutputStream out) {
            this.in = in;
            this.out = out;
        }

        WsFrame read() throws IOException {
            return readClientFrame(in);
        }

        void sendText(String text) throws IOException {
            writeServerFrame(out, 0x1, text.getBytes(StandardCharsets.UTF_8));
        }

        void sendJson(JsonObject obj) throws IOException {
            sendText(obj.toString());
        }

        void sendFrame(int opcode, byte[] payload) throws IOException {
            writeServerFrame(out, opcode, payload);
        }
    }

    private static final class MockServer implements AutoCloseable {
        private final ServerSocket server;
        private final Thread thread;
        private final MockWsHandler wsHandler;
        private final MockHttpHandler httpHandler;
        final AtomicInteger connections = new AtomicInteger();
        final AtomicInteger httpRequests = new AtomicInteger();
        final AtomicReference<Throwable> error = new AtomicReference<Throwable>();

        MockServer(MockWsHandler wsHandler) throws IOException {
            this(wsHandler, null);
        }

        MockServer(MockWsHandler wsHandler, MockHttpHandler httpHandler) throws IOException {
            this.wsHandler = wsHandler;
            this.httpHandler = httpHandler;
            this.server = new ServerSocket(0);
            this.thread = new Thread(this::run, "legacy-mock-server");
            this.thread.setDaemon(true);
            this.thread.start();
        }

        int port() {
            return server.getLocalPort();
        }

        private void run() {
            while (!server.isClosed()) {
                Socket socket;
                try {
                    socket = server.accept();
                } catch (IOException e) {
                    if (!server.isClosed()) {
                        error.compareAndSet(null, e);
                    }
                    return;
                }
                connections.incrementAndGet();
                final Socket accepted = socket;
                Thread connectionThread = new Thread(
                        () -> handleConnection(accepted), "legacy-mock-connection");
                connectionThread.setDaemon(true);
                connectionThread.start();
            }
        }

        private void handleConnection(Socket socket) {
            try {
                InputStream in = socket.getInputStream();
                OutputStream out = socket.getOutputStream();
                String rawHeaders = readHttpHeaders(in);
                if (rawHeaders == null || rawHeaders.isEmpty()) {
                    return;
                }
                String lower = rawHeaders.toLowerCase();
                if (lower.contains("upgrade: websocket")) {
                    String wsKey = null;
                    String[] headerLines = rawHeaders.split("\r\n");
                    for (String line : headerLines) {
                        int colon = line.indexOf(':');
                        if (colon > 0 && line.substring(0, colon).trim().equalsIgnoreCase("sec-websocket-key")) {
                            wsKey = line.substring(colon + 1).trim();
                        }
                    }
                    if (wsKey == null) {
                        writeHttpResponse(out, 400, "{\"error\":\"missing_key\"}");
                        return;
                    }
                    MessageDigest sha1 = MessageDigest.getInstance("SHA-1");
                    String accept = Base64.getEncoder().encodeToString(
                            sha1.digest((wsKey + WS_GUID).getBytes(StandardCharsets.ISO_8859_1)));
                    String response = "HTTP/1.1 101 Switching Protocols\r\n"
                            + "Upgrade: websocket\r\n"
                            + "Connection: Upgrade\r\n"
                            + "Sec-WebSocket-Accept: " + accept + "\r\n\r\n";
                    out.write(response.getBytes(StandardCharsets.ISO_8859_1));
                    out.flush();
                    wsHandler.handle(new MockWsConnection(in, out));
                    return;
                }

                httpRequests.incrementAndGet();
                String[] lines = rawHeaders.split("\r\n");
                String[] requestLine = lines[0].split(" ");
                String method = requestLine.length > 0 ? requestLine[0] : "GET";
                String path = requestLine.length > 1 ? requestLine[1] : "/";
                int contentLength = 0;
                for (String line : lines) {
                    int colon = line.indexOf(':');
                    if (colon > 0 && line.substring(0, colon).trim().equalsIgnoreCase("content-length")) {
                        try {
                            contentLength = Integer.parseInt(line.substring(colon + 1).trim());
                        } catch (NumberFormatException ignored) {
                        }
                    }
                }
                byte[] bodyBytes = contentLength > 0 ? readFully(in, contentLength) : new byte[0];
                MockHttpRequest request = new MockHttpRequest(
                        method, path, rawHeaders, new String(bodyBytes, StandardCharsets.UTF_8));
                MockHttpResponse response = httpHandler != null
                        ? httpHandler.handle(request)
                        : new MockHttpResponse(200, "{}");
                writeHttpResponse(out, response.status, response.body);
            } catch (Throwable t) {
                String msg = t.getMessage();
                boolean expectedClose = t instanceof IOException
                        && (msg == null || msg.contains("Socket closed") || msg.contains("Connection reset")
                        || msg.contains("Broken pipe"));
                if (!expectedClose) {
                    error.compareAndSet(null, t);
                }
            } finally {
                try {
                    socket.close();
                } catch (Throwable ignored) {
                }
            }
        }

        @Override
        public void close() {
            try {
                server.close();
            } catch (Throwable ignored) {
            }
        }
    }

    private static void testLongCodeSessionIdRoundTrip() {
        LegacyP2PConfig cfg = new LegacyP2PConfig("https://inv.example", "https://sig.example",
                15_000, 2_000, "stun:stun.l.google.com:19302", false);
        LegacyHostSessionCoordinator coordinator = new LegacyHostSessionCoordinator(cfg);
        String embedded = coordinator.embedSessionId("v1_legacyTicket123");
        assertTrue(embedded.startsWith("v1_legacyTicket123#"), "sessionId metadata appended");

        link.e4all.dialtone.DialtoneTicketResolver.PendingTarget target =
                link.e4all.dialtone.DialtoneTicketResolver.resolve(embedded, 25565, true, null);
        assertTrue(target != null, "resolver returned target");
        assertEq("legacyTicket123", target.ticket, "ticket extracted");
        assertEq(coordinator.ensureSessionId(), target.sessionId, "sessionId round-tripped");

        String badMeta = Base64.getUrlEncoder().withoutPadding()
                .encodeToString("t=1;s=bad;p=1".getBytes(StandardCharsets.UTF_8));
        link.e4all.dialtone.DialtoneTicketResolver.PendingTarget badTarget =
                link.e4all.dialtone.DialtoneTicketResolver.resolve("v1_legacyTicketBad#" + badMeta, 25565, true, null);
        assertTrue(badTarget != null, "bad meta still returns ticket");
        assertEq("legacyTicketBad", badTarget.ticket, "bad meta ticket intact");
        assertEq(null, badTarget.sessionId, "invalid sessionId rejected");
        passed++;
    }

    private static void assertTrue(boolean cond, String msg) {
        if (!cond) throw new AssertionError("Assertion failed: " + msg);
    }

    private static void assertEq(Object expected, Object actual, String msg) {
        if (expected == null ? actual != null : !expected.equals(actual)) {
            throw new AssertionError(msg + " - expected: " + expected + ", actual: " + actual);
        }
    }
}
