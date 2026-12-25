package link.e4all.p2p;

import java.io.BufferedReader;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Base64;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

public final class LegacyDirectFirstSelfTest {
    private static final String WS_GUID = "258EAFA5-E914-47DA-95CA-C5AB0DC85B11";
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

    private static void assertTrue(boolean cond, String msg) {
        if (!cond) throw new AssertionError("Assertion failed: " + msg);
    }

    private static void assertEq(Object expected, Object actual, String msg) {
        if (expected == null ? actual != null : !expected.equals(actual)) {
            throw new AssertionError(msg + " - expected: " + expected + ", actual: " + actual);
        }
    }
}
