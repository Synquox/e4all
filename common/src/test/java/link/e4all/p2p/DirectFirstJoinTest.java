package link.e4all.p2p;

import link.e4all.auth.PendingPasswordAuth;
import org.junit.jupiter.api.Test;

import java.net.URI;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Random;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

class DirectFirstJoinTest {

    @Test
    void stateMachineDirectSuccessBeforeThresholdNeverStartsSignaling() {
        JoinStateMachine sm = new JoinStateMachine(2_000L, 30_000L, true);
        long t0 = 1_000_000_000L;

        JoinStateMachine.Step start = sm.beginDirect(t0);
        assertEquals(JoinState.DIRECT_CONNECTING, start.state());
        assertEquals(JoinStateMachine.Action.NONE, start.action());

        JoinStateMachine.Step ok = sm.runSucceeded(1, t0 + 400_000_000L);
        assertTrue(ok.terminal());
        assertTrue(ok.success());
        assertFalse(ok.usedSignaling());
        assertEquals(JoinState.CONNECTED, ok.state());
        assertFalse(sm.signalingStarted());
    }

    @Test
    void stateMachineSlowDirectSuccessAfterThresholdKeepsDirectRunning() {
        JoinStateMachine sm = new JoinStateMachine(2_000L, 30_000L, true);
        long t0 = 1_000_000_000L;
        sm.beginDirect(t0);

        JoinStateMachine.Step thr = sm.thresholdElapsed(t0 + 2_000_000_000L);
        assertEquals(JoinStateMachine.Action.START_SIGNALING, thr.action());
        assertEquals(JoinState.SIGNALING_PREPARING, thr.state());
        assertFalse(thr.terminal());
        assertEquals(2_000L, thr.fallbackDelayMs());

        // Signaling finishes while direct is still running -> do NOT cancel direct or start run 2.
        JoinStateMachine.Step sigDone = sm.signalingCompleted(true, false, t0 + 2_500_000_000L);
        assertEquals(JoinStateMachine.Action.NONE, sigDone.action());
        assertEquals(JoinState.DIRECT_CONNECTING, sigDone.state());
        assertFalse(sigDone.terminal());

        // Original direct succeeds -> single CONNECTED outcome, usedSignaling == false.
        JoinStateMachine.Step ok = sm.runSucceeded(1, t0 + 3_200_000_000L);
        assertTrue(ok.terminal());
        assertTrue(ok.success());
        assertFalse(ok.usedSignaling());
        assertEquals(JoinState.CONNECTED, ok.state());

        // Late events after terminal are ignored.
        JoinStateMachine.Step lateFail = sm.runFailed(1, JoinStateMachine.FailureKind.RETRYABLE, t0 + 5_000_000_000L);
        assertEquals(JoinStateMachine.Action.NONE, lateFail.action());
        assertEquals(JoinState.CONNECTED, lateFail.state());
    }

    @Test
    void stateMachineRetryableFailureTriggersSignalingAndAtMostOneAdditionalRun() {
        JoinStateMachine sm = new JoinStateMachine(2_000L, 30_000L, true);
        long t0 = 1_000_000_000L;
        sm.beginDirect(t0);

        JoinStateMachine.Step fail1 = sm.runFailed(1, JoinStateMachine.FailureKind.RETRYABLE, t0 + 300_000_000L);
        assertFalse(fail1.terminal());
        assertEquals(JoinStateMachine.Action.START_SIGNALING, fail1.action());
        assertEquals(JoinState.SIGNALING_PREPARING, fail1.state());

        JoinStateMachine.Step sigOk = sm.signalingCompleted(true, false, t0 + 800_000_000L);
        assertFalse(sigOk.terminal());
        assertEquals(JoinStateMachine.Action.START_ADDITIONAL_RUN, sigOk.action());
        assertEquals(JoinState.CONNECTING, sigOk.state());

        // Duplicate signaling completion is ignored.
        JoinStateMachine.Step dupSig = sm.signalingCompleted(true, false, t0 + 900_000_000L);
        assertEquals(JoinStateMachine.Action.NONE, dupSig.action());

        // If run 2 also fails, no run 3 is ever started.
        JoinStateMachine.Step fail2 = sm.runFailed(2, JoinStateMachine.FailureKind.TIMEOUT, t0 + 5_000_000_000L);
        assertTrue(fail2.terminal());
        assertFalse(fail2.success());
        assertEquals(JoinState.FAILED, fail2.state());
        assertEquals(JoinStateMachine.FailureKind.TIMEOUT, fail2.failure());
    }

    @Test
    void stateMachineNonRetryableFailuresNeverTriggerSignaling() {
        JoinStateMachine.FailureKind[] forbidden = {
                JoinStateMachine.FailureKind.AUTH_PASSWORD,
                JoinStateMachine.FailureKind.INVALID_CODE,
                JoinStateMachine.FailureKind.REFUSED,
                JoinStateMachine.FailureKind.INCOMPATIBLE,
                JoinStateMachine.FailureKind.CANCELLED,
                JoinStateMachine.FailureKind.START_FAILURE
        };
        for (JoinStateMachine.FailureKind kind : forbidden) {
            assertFalse(kind.automaticFallbackEligible(), kind + " must not allow fallback");
            JoinStateMachine sm = new JoinStateMachine(2_000L, 30_000L, true);
            long t0 = 1_000_000_000L;
            sm.beginDirect(t0);
            JoinStateMachine.Step step = sm.runFailed(1, kind, t0 + 200_000_000L);
            assertTrue(step.terminal(), kind + " should be terminal");
            assertFalse(sm.signalingStarted(), kind + " must not start signaling");
            if (kind == JoinStateMachine.FailureKind.CANCELLED) {
                assertEquals(JoinState.CANCELLED, step.state());
                assertEquals(JoinStateMachine.Action.CANCEL_TRANSPORT, step.action());
            } else {
                assertEquals(JoinState.FAILED, step.state());
            }
        }
    }

    @Test
    void stateMachineSharedBudgetExpiryAndFreshManualRetryBudget() {
        JoinStateMachine sm = new JoinStateMachine(2_000L, 10_000L, true);
        long t0 = 1_000_000_000L;
        sm.beginDirect(t0);
        assertEquals(10_000L, sm.remainingBudgetMs(t0));
        assertEquals(4_000L, sm.remainingBudgetMs(t0 + 6_000_000_000L));

        JoinStateMachine.Step expired = sm.budgetExpired(t0 + 10_000_000_000L);
        assertTrue(expired.terminal());
        assertEquals(JoinState.FAILED, expired.state());
        assertEquals(JoinStateMachine.FailureKind.TIMEOUT, expired.failure());
        assertEquals(JoinStateMachine.Action.CANCEL_TRANSPORT, expired.action());

        // Manual retry uses a fresh state machine with a fresh budget.
        JoinStateMachine retry = new JoinStateMachine(2_000L, 10_000L, true);
        retry.beginDirect(t0 + 12_000_000_000L);
        assertEquals(10_000L, retry.remainingBudgetMs(t0 + 12_000_000_000L));
        assertFalse(retry.isTerminal());
    }

    @Test
    void stateMachineLongCodeWithoutWorkersWorksOffline() {
        JoinStateMachine sm = new JoinStateMachine(2_000L, 15_000L, false);
        long t0 = 1_000_000_000L;
        sm.beginDirect(t0);
        JoinStateMachine.Step thr = sm.thresholdElapsed(t0 + 2_500_000_000L);
        assertEquals(JoinStateMachine.Action.NONE, thr.action());
        assertFalse(sm.signalingStarted());
        JoinStateMachine.Step ok = sm.runSucceeded(1, t0 + 3_000_000_000L);
        assertTrue(ok.success());
        assertFalse(ok.usedSignaling());
    }

    @Test
    void guestJoinAttemptCancelContextProducesSingleCancelledOutcomeWithoutSignaling() throws Exception {
        AtomicInteger terminalCount = new AtomicInteger();
        AtomicBoolean signalingCalled = new AtomicBoolean(false);
        AtomicBoolean cancelerRan = new AtomicBoolean(false);
        AtomicLong capturedCtx = new AtomicLong();
        AtomicReference<GuestJoinAttempt.JoinOutcome> outcomeRef = new AtomicReference<>();
        CountDownLatch launched = new CountDownLatch(1);
        CountDownLatch done = new CountDownLatch(1);

        GuestJoinAttempt attempt = new GuestJoinAttempt(
                2_000L,
                10_000L,
                true,
                (ctx, runIndex, ignored) -> {
                    capturedCtx.set(ctx);
                    GuestJoinAttempt.bindTicket("ticket-cancel-test", ctx);
                    GuestJoinAttempt.registerTransportCanceler(ctx, () -> cancelerRan.set(true));
                    launched.countDown();
                },
                (a, cb, stillNeeded) -> {
                    signalingCalled.set(true);
                    cb.complete(true, false);
                },
                new GuestJoinAttempt.Listener() {
                    @Override
                    public void onStateChanged(JoinState state) {}

                    @Override
                    public void onTerminal(GuestJoinAttempt.JoinOutcome outcome) {
                        terminalCount.incrementAndGet();
                        outcomeRef.set(outcome);
                        done.countDown();
                    }
                }
        );
        attempt.startDirect();
        assertTrue(launched.await(2, TimeUnit.SECONDS));
        assertEquals(capturedCtx.get(), GuestJoinAttempt.contextForTicket("ticket-cancel-test"));

        // External cancellation (e.g. ConnectScreen Cancel button)
        GuestJoinAttempt.cancelContext(capturedCtx.get());
        assertTrue(done.await(2, TimeUnit.SECONDS));

        // Duplicate/late events must be ignored.
        GuestJoinAttempt.cancelContext(capturedCtx.get());
        GuestJoinAttempt.transportFailed(capturedCtx.get(), JoinStateMachine.FailureKind.RETRYABLE);
        GuestJoinAttempt.transportSucceeded(capturedCtx.get());

        assertEquals(1, terminalCount.get());
        assertEquals(JoinState.CANCELLED, outcomeRef.get().state());
        assertTrue(cancelerRan.get());
        assertFalse(signalingCalled.get());

        GuestJoinAttempt.unbindTicket("ticket-cancel-test", capturedCtx.get());
        assertEquals(0L, GuestJoinAttempt.contextForTicket("ticket-cancel-test"));
    }

    @Test
    void guestJoinAttemptConcurrentIndependentAttemptsSucceedCleanly() throws Exception {
        int count = 4;
        CountDownLatch allLaunched = new CountDownLatch(count);
        CountDownLatch allDone = new CountDownLatch(count);
        AtomicInteger successes = new AtomicInteger();
        long[] contexts = new long[count];
        String[] tickets = new String[count];

        for (int i = 0; i < count; i++) {
            final int idx = i;
            tickets[idx] = "ticket-concurrent-" + idx;
            GuestJoinAttempt attempt = new GuestJoinAttempt(
                    2_000L,
                    10_000L,
                    true,
                    (ctx, runIndex, ignored) -> {
                        contexts[idx] = ctx;
                        GuestJoinAttempt.bindTicket(tickets[idx], ctx);
                        allLaunched.countDown();
                    },
                    (a, cb, stillNeeded) -> cb.complete(false, false),
                    new GuestJoinAttempt.Listener() {
                        @Override
                        public void onStateChanged(JoinState state) {}

                        @Override
                        public void onTerminal(GuestJoinAttempt.JoinOutcome outcome) {
                            if (outcome.success()) {
                                successes.incrementAndGet();
                            }
                            GuestJoinAttempt.unbindTicket(tickets[idx], contexts[idx]);
                            allDone.countDown();
                        }
                    }
            );
            attempt.startDirect();
        }
        assertTrue(allLaunched.await(2, TimeUnit.SECONDS));
        for (int i = 0; i < count; i++) {
            assertEquals(contexts[i], GuestJoinAttempt.contextForTicket(tickets[i]));
            GuestJoinAttempt.transportSucceeded(contexts[i]);
        }
        assertTrue(allDone.await(2, TimeUnit.SECONDS));
        assertEquals(count, successes.get());
        for (String ticket : tickets) {
            assertEquals(0L, GuestJoinAttempt.contextForTicket(ticket));
        }
    }

    @Test
    void classifyFailureBlocksFallbackForAuthRefusedInvalidAndIncompatible() {
        assertEquals(JoinStateMachine.FailureKind.AUTH_PASSWORD,
                GuestJoinAttempt.classifyFailure(new RuntimeException("Incorrect server password."), false, null));
        assertEquals(JoinStateMachine.FailureKind.AUTH_PASSWORD,
                GuestJoinAttempt.classifyFailure(new RuntimeException("Too many password attempts."), false, null));
        assertEquals(JoinStateMachine.FailureKind.REFUSED,
                GuestJoinAttempt.classifyFailure(new RuntimeException("Connection refused"), false, null));
        assertEquals(JoinStateMachine.FailureKind.INVALID_CODE,
                GuestJoinAttempt.classifyFailure(new RuntimeException("Invite code expired"), false, null));
        assertEquals(JoinStateMachine.FailureKind.INCOMPATIBLE,
                GuestJoinAttempt.classifyFailure(new RuntimeException("Unsupported protocol version"), false, null));
        assertEquals(JoinStateMachine.FailureKind.TIMEOUT,
                GuestJoinAttempt.classifyFailure(null, true, null));
        assertEquals(JoinStateMachine.FailureKind.RETRYABLE,
                GuestJoinAttempt.classifyFailure(new RuntimeException("temporary network error"), false, null));
    }

    @Test
    void pendingPasswordAuthIsolatesConcurrentTicketsAndWipesReplacedSecrets() {
        PendingPasswordAuth.clear();
        char[] pwA1 = "alpha-one".toCharArray();
        char[] pwB = "beta-secret".toCharArray();
        char[] pwA2 = "alpha-two".toCharArray();

        PendingPasswordAuth.put("ticket-A", pwA1);
        PendingPasswordAuth.put("ticket-B", pwB);
        // Replacing ticket-A must not wipe ticket-B.
        PendingPasswordAuth.put("ticket-A", pwA2);

        char[] gotB = PendingPasswordAuth.consume("ticket-B");
        assertNotNull(gotB);
        assertEquals("beta-secret", new String(gotB));
        Arrays.fill(gotB, '\0');

        char[] gotA = PendingPasswordAuth.consume("ticket-A");
        assertNotNull(gotA);
        assertEquals("alpha-two", new String(gotA));
        Arrays.fill(gotA, '\0');

        // remove(ticket) removes only that ticket.
        PendingPasswordAuth.put("ticket-C", "gamma".toCharArray());
        PendingPasswordAuth.put("ticket-D", "delta".toCharArray());
        PendingPasswordAuth.remove("ticket-C");
        assertNull(PendingPasswordAuth.consume("ticket-C"));
        char[] gotD = PendingPasswordAuth.consume("ticket-D");
        assertNotNull(gotD);
        assertEquals("delta", new String(gotD));
        Arrays.fill(gotD, '\0');
    }

    @Test
    void joinMetricsAggregatesPercentilesAndHostRequestsPerHour() {
        JoinMetrics metrics = JoinMetrics.INSTANCE;
        metrics.reset();

        metrics.attemptStarted();
        metrics.attemptSucceeded(200L, false);
        metrics.attemptStarted();
        metrics.fallbackStarted(2_000L);
        metrics.signalingFinished(450L, true, false);
        metrics.attemptSucceeded(2_800L, true);
        metrics.attemptStarted();
        metrics.attemptCancelled(500L);
        metrics.attemptStarted();
        metrics.attemptFailed(15_000L);

        metrics.hostSessionStarted();
        metrics.wsConnectAttempt();
        metrics.hostWorkerRequest();
        metrics.wsReconnect(500L);
        metrics.hostWorkerRequest();
        metrics.hostSessionEnded(1_800_000L); // 30 minutes

        JoinMetrics.Snapshot snap = metrics.snapshot();
        assertEquals(4L, snap.attempts());
        assertEquals(2L, snap.connected());
        assertEquals(1L, snap.directSuccess());
        assertEquals(1L, snap.signalingAssistedSuccess());
        assertEquals(1L, snap.fallbackStarted());
        assertEquals(1L, snap.cancellations());
        assertEquals(1L, snap.failures());
        assertEquals(0.25, snap.directSuccessShare(), 0.0001);
        assertEquals(0.25, snap.fallbackRate(), 0.0001);
        assertEquals(0.25, snap.cancellationRate(), 0.0001);
        assertEquals(4.0, snap.workerRequestsPerHostingHour(), 0.0001);
        assertEquals(200L, snap.directSuccessMedianMs());
        assertEquals(2_000L, snap.fallbackDelayMedianMs());
        assertEquals(450L, snap.signalingMedianMs());
        assertEquals(500L, snap.wsReconnectDelayMedianMs());
        assertTrue(snap.joinTotalP95Ms() >= snap.joinTotalMedianMs());
        metrics.reset();
    }

    @Test
    void webSocketUriConversionAndLegacySignalingClientCompatibility() {
        BackendClients.SignalingClient https = new BackendClients.SignalingClient("https://signal.example.com/", 2_000, 0);
        URI uri = https.webSocketUri("sess_1234", "host", "p_abc");
        assertNotNull(uri);
        assertEquals("wss://signal.example.com/api/v1/sessions/sess_1234/ws?role=host&peerId=p_abc", uri.toString());

        BackendClients.SignalingClient http = new BackendClients.SignalingClient("http://127.0.0.1:8787", 2_000, 0);
        assertEquals("ws://127.0.0.1:8787/api/v1/sessions/sess_1234/ws?role=host",
                http.webSocketUri("sess_1234", "host", null).toString());

        BackendClients.SignalingClient off = new BackendClients.SignalingClient("");
        assertNull(off.webSocketUri("sess_1234", "host", "p_abc"));
    }

    @Test
    void simulatedThresholdSweepBenchmark() {
        // Deterministic simulation (NOT real network measurements).
        int[] thresholds = {0, 1_000, 2_000, 3_000, 5_000};
        int trials = 2_000;
        long sigPrepMs = 350L;
        long assistedConnectMs = 600L;

        System.out.println("=== SIMULATED Direct-First Threshold Sweep (deterministic model, n=" + trials + ") ===");
        System.out.println("threshold_ms | med_ms | p95_ms | direct_share | fallback_rate | avg_fb_delay_ms | cancel_rate");
        long prevMedian = Long.MAX_VALUE;
        for (int threshold : thresholds) {
            Random rng = new Random(42_000L);
            List<Long> totals = new ArrayList<>(trials);
            int directWins = 0;
            int fallbacks = 0;
            long fbDelaySum = 0L;
            int cancels = 0;

            for (int i = 0; i < trials; i++) {
                double roll = rng.nextDouble();
                long total;
                if (roll < 0.05) {
                    // User cancels early
                    cancels++;
                    total = 300L + rng.nextInt(1_500);
                } else if (roll < 0.65) {
                    // Fast direct success (100 - 1200 ms)
                    long d = 100L + rng.nextInt(1_100);
                    if (threshold <= d) {
                        fallbacks++;
                        fbDelaySum += threshold;
                    }
                    directWins++;
                    total = d;
                } else if (roll < 0.80) {
                    // Slow direct success (1500 - 4500 ms)
                    long d = 1_500L + rng.nextInt(3_000);
                    if (threshold <= d) {
                        fallbacks++;
                        fbDelaySum += threshold;
                    }
                    directWins++;
                    total = d;
                } else {
                    // Direct fails retryably at 800 - 3000 ms; signaling-assisted run succeeds
                    long failAt = 800L + rng.nextInt(2_200);
                    long fbAt = Math.min(failAt, threshold);
                    fallbacks++;
                    fbDelaySum += fbAt;
                    long sigDone = fbAt + sigPrepMs;
                    total = Math.max(failAt, sigDone) + assistedConnectMs;
                }
                totals.add(total);
            }
            totals.sort(Long::compareTo);
            long med = JoinMetrics.percentile(totals, 0.50);
            long p95 = JoinMetrics.percentile(totals, 0.95);
            double directShare = (double) directWins / trials;
            double fbRate = (double) fallbacks / trials;
            double avgFbDelay = fallbacks == 0 ? 0.0 : (double) fbDelaySum / fallbacks;
            double cancelRate = (double) cancels / trials;
            System.out.printf("%12d | %6d | %6d | %12.3f | %13.3f | %15.1f | %11.3f%n",
                    threshold, med, p95, directShare, fbRate, avgFbDelay, cancelRate);
            assertTrue(med > 0 && p95 >= med);
            prevMedian = Math.min(prevMedian, med);
        }
        assertTrue(prevMedian > 0);
    }

    @Test
    void inPlaceRetryDoesNotRelaunchConnectScreen() throws Exception {
        AtomicInteger launchCount = new AtomicInteger();
        AtomicInteger retryCount = new AtomicInteger();
        AtomicInteger failCount = new AtomicInteger();
        AtomicLong run1Ctx = new AtomicLong();
        AtomicLong run2Ctx = new AtomicLong();
        CountDownLatch sigDone = new CountDownLatch(1);
        CountDownLatch retried = new CountDownLatch(1);
        CountDownLatch done = new CountDownLatch(1);
        AtomicReference<GuestJoinAttempt.JoinOutcome> outcomeRef = new AtomicReference<>();

        GuestJoinAttempt attempt = new GuestJoinAttempt(
                20L,
                2_000L,
                true,
                (ctxId, runIndex, ignored) -> {
                    launchCount.incrementAndGet();
                    run1Ctx.set(ctxId);
                    GuestJoinAttempt.registerInPlaceTransport(ctxId, new GuestJoinAttempt.InPlaceTransport() {
                        @Override
                        public void retry(long newContextId) {
                            retryCount.incrementAndGet();
                            run2Ctx.set(newContextId);
                            retried.countDown();
                        }

                        @Override
                        public void fail(boolean cancelled) {
                            failCount.incrementAndGet();
                        }
                    });
                },
                (ignored, callback, stillNeeded) -> {
                    callback.complete(true, false);
                    sigDone.countDown();
                },
                new GuestJoinAttempt.Listener() {
                    @Override
                    public void onStateChanged(JoinState state) {}

                    @Override
                    public void onTerminal(GuestJoinAttempt.JoinOutcome outcome) {
                        outcomeRef.set(outcome);
                        done.countDown();
                    }
                });

        attempt.startDirect();
        assertTrue(sigDone.await(2, TimeUnit.SECONDS));
        assertEquals(1, launchCount.get());

        GuestJoinAttempt.transportFailed(run1Ctx.get(), JoinStateMachine.FailureKind.TIMEOUT);
        assertTrue(retried.await(2, TimeUnit.SECONDS));
        assertEquals(1, launchCount.get(), "launcher must only be called once for Run 1");
        assertEquals(1, retryCount.get(), "Run 2 must use in-place retry");
        assertEquals(0, failCount.get());
        assertNotEquals(run1Ctx.get(), run2Ctx.get());

        GuestJoinAttempt.transportSucceeded(run2Ctx.get());
        assertTrue(done.await(2, TimeUnit.SECONDS));
        assertNotNull(outcomeRef.get());
        assertTrue(outcomeRef.get().success());
        assertTrue(outcomeRef.get().usedSignaling());
    }

    @Test
    void inPlaceCancelWhileWaitingForSignalingNotifiesFailureOnce() throws Exception {
        AtomicInteger failCount = new AtomicInteger();
        AtomicBoolean failCancelled = new AtomicBoolean(false);
        AtomicLong run1Ctx = new AtomicLong();
        CountDownLatch sigStarted = new CountDownLatch(1);
        CountDownLatch done = new CountDownLatch(1);
        AtomicReference<GuestJoinAttempt.SignalingCallback> sigCallback = new AtomicReference<>();
        AtomicReference<GuestJoinAttempt.JoinOutcome> outcomeRef = new AtomicReference<>();

        GuestJoinAttempt attempt = new GuestJoinAttempt(
                5_000L,
                5_000L,
                true,
                (ctxId, runIndex, ignored) -> {
                    run1Ctx.set(ctxId);
                    GuestJoinAttempt.registerInPlaceTransport(ctxId, new GuestJoinAttempt.InPlaceTransport() {
                        @Override
                        public void retry(long newContextId) {
                            org.junit.jupiter.api.Assertions.fail("must not retry after cancel");
                        }

                        @Override
                        public void fail(boolean cancelled) {
                            failCount.incrementAndGet();
                            failCancelled.set(cancelled);
                        }
                    });
                },
                (ignored, callback, stillNeeded) -> {
                    sigCallback.set(callback);
                    sigStarted.countDown();
                },
                new GuestJoinAttempt.Listener() {
                    @Override
                    public void onStateChanged(JoinState state) {}

                    @Override
                    public void onTerminal(GuestJoinAttempt.JoinOutcome outcome) {
                        outcomeRef.set(outcome);
                        done.countDown();
                    }
                });

        attempt.startDirect();
        GuestJoinAttempt.transportFailed(run1Ctx.get(), JoinStateMachine.FailureKind.RETRYABLE);
        assertTrue(sigStarted.await(2, TimeUnit.SECONDS));
        assertEquals(0, failCount.get());

        GuestJoinAttempt.cancelContext(run1Ctx.get());
        assertTrue(done.await(2, TimeUnit.SECONDS));
        assertEquals(1, failCount.get());
        assertTrue(failCancelled.get());
        assertEquals(JoinState.CANCELLED, outcomeRef.get().state());

        sigCallback.get().complete(true, false);
        assertEquals(1, failCount.get());
    }

    @Test
    void clearPendingGuestPunchOnlyClearsMatchingTicket() {
        long now = System.currentTimeMillis();
        HolePunchCoordinator.stashPendingGuestPunch("ticket-a", new String[]{"203.0.113.1:1234"}, now);
        HolePunchCoordinator.clearPendingGuestPunch("ticket-b");
        assertEquals(1, HolePunchCoordinator.consumePendingHostAddrs("ticket-a").length);

        HolePunchCoordinator.stashPendingGuestPunch("ticket-a", new String[]{"203.0.113.1:1234"}, now);
        HolePunchCoordinator.clearPendingGuestPunch("ticket-a");
        assertEquals(0, HolePunchCoordinator.consumePendingHostAddrs("ticket-a").length);
    }
}
