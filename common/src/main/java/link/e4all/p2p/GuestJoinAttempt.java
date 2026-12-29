package link.e4all.p2p;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.BooleanSupplier;

public final class GuestJoinAttempt {
    private static final ScheduledExecutorService SCHEDULER =
            Executors.newSingleThreadScheduledExecutor(r -> {
                Thread t = new Thread(r, "e4all-join-orchestrator");
                t.setDaemon(true);
                return t;
            });

    private static final AtomicLong NEXT_CONTEXT_ID = new AtomicLong(1000L);
    private static final Map<Long, ActiveTransport> ACTIVE_TRANSPORTS = new ConcurrentHashMap<>();
    private static final Map<Long, Runnable> TRANSPORT_CANCELERS = new ConcurrentHashMap<>();
    private static final Map<Long, GuestJoinAttempt> IN_PLACE_ATTEMPTS = new ConcurrentHashMap<>();
    private static final Map<String, Long> ACTIVE_CONTEXT_BY_TICKET = new ConcurrentHashMap<>();

    public interface InPlaceTransport {
        void retry(long newContextId);

        void fail(boolean cancelled);
    }

    public interface RunLauncher {
        void launch(long contextId, int runIndex, GuestJoinAttempt attempt);
    }

    public interface SignalingStarter {
        void start(GuestJoinAttempt attempt, SignalingCallback callback, BooleanSupplier stillNeeded);
    }

    public interface SignalingCallback {
        void complete(boolean ok, boolean incompatible);
    }

    public interface Listener {
        void onStateChanged(JoinState state);

        void onTerminal(JoinOutcome outcome);
    }

    public record JoinOutcome(
            boolean success,
            JoinState state,
            JoinStateMachine.FailureKind failure,
            long totalMs,
            boolean usedSignaling,
            boolean fallbackStarted,
            boolean signalingIncompatible
    ) {
        public boolean timedOut() {
            return failure == JoinStateMachine.FailureKind.TIMEOUT;
        }
    }

    private record ActiveTransport(long contextId, GuestJoinAttempt attempt, int runIndex) {}

    private static final class Plan {
        final List<JoinState> states = new ArrayList<>(3);
        JoinOutcome terminal;
        boolean startSignaling;
        boolean startAdditional;
        long additionalContextId;
        InPlaceTransport inPlaceRetry;
        InPlaceTransport inPlaceFail;
        boolean inPlaceFailCancelled;
        boolean launchInitial;
        long initialContextId;
        int initialRunIndex;
        long cancelTransportContextId;
        long fallbackDelayMs;
    }

    private final Object lock = new Object();
    private final JoinStateMachine machine;
    private final Listener listener;
    private final RunLauncher launcher;
    private final SignalingStarter signalingStarter;
    private final long createdAtNanos = System.nanoTime();
    private final boolean signalingAvailable;

    private ScheduledFuture<?> thresholdTask;
    private ScheduledFuture<?> budgetTask;
    private long currentContextId;
    private long inPlaceContextId;
    private InPlaceTransport activeInPlaceTransport;
    private long signalingStartedNanos = -1L;
    private boolean terminalNotified;
    private boolean outcomeRecorded;
    private boolean metricsStarted;
    private JoinState lastDispatchedState = JoinState.RESOLVING;

    public GuestJoinAttempt(
            long thresholdMs,
            long budgetMs,
            boolean signalingAvailable,
            RunLauncher launcher,
            SignalingStarter signalingStarter,
            Listener listener
    ) {
        this.machine = new JoinStateMachine(thresholdMs, budgetMs, signalingAvailable);
        this.signalingAvailable = signalingAvailable;
        this.launcher = launcher;
        this.signalingStarter = signalingStarter;
        this.listener = listener;
    }

    public JoinState state() {
        return machine.state();
    }

    public boolean isTerminal() {
        return machine.isTerminal();
    }

    public boolean isSuccessful() {
        return machine.isSuccessful();
    }

    public boolean isSignalingAvailable() {
        return signalingAvailable;
    }

    public void failResolution(JoinStateMachine.FailureKind kind) {
        Plan plan = new Plan();
        synchronized (lock) {
            if (machine.isTerminal()) {
                return;
            }
            long now = System.nanoTime();
            JoinStateMachine.Step step = machine.failBeforeDirect(kind, now);
            applyStepLocked(step, now, plan);
        }
        executePlan(plan, null);
    }

    public void startDirect() {
        Plan plan = new Plan();
        synchronized (lock) {
            if (machine.isTerminal() || machine.state() != JoinState.RESOLVING) {
                return;
            }
            long now = System.nanoTime();
            JoinStateMachine.Step step = machine.beginDirect(now);
            if (step.state() != JoinState.DIRECT_CONNECTING) {
                return;
            }
            if (metricsStarted) {
                return;
            }
            metricsStarted = true;
            currentContextId = NEXT_CONTEXT_ID.incrementAndGet();
            ACTIVE_TRANSPORTS.put(currentContextId, new ActiveTransport(currentContextId, this, 1));
            JoinMetrics.INSTANCE.attemptStarted();
            scheduleTimersLocked();
            plan.states.add(JoinState.DIRECT_CONNECTING);
            lastDispatchedState = JoinState.DIRECT_CONNECTING;
            // Launch the original direct attempt immediately.
            launchRunLocked(currentContextId, 1, plan);
        }
        executePlan(plan, null);
    }

    public static void bindTicket(String ticket, long contextId) {
        String key = normalizeTicket(ticket);
        if (key == null || contextId <= 0L) {
            return;
        }
        ACTIVE_CONTEXT_BY_TICKET.put(key, contextId);
    }

    public static void unbindTicket(String ticket, long contextId) {
        String key = normalizeTicket(ticket);
        if (key == null || contextId <= 0L) {
            return;
        }
        ACTIVE_CONTEXT_BY_TICKET.remove(key, contextId);
    }

    public static long contextForTicket(String ticket) {
        String key = normalizeTicket(ticket);
        if (key == null) {
            return 0L;
        }
        Long contextId = ACTIVE_CONTEXT_BY_TICKET.get(key);
        return contextId == null ? 0L : contextId;
    }

    private static String normalizeTicket(String ticket) {
        if (ticket == null) {
            return null;
        }
        String trimmed = ticket.trim();
        return trimmed.isEmpty() ? null : trimmed;
    }

    public static void transportSucceeded(long contextId) {
        TRANSPORT_CANCELERS.remove(contextId);
        ActiveTransport active = ACTIVE_TRANSPORTS.remove(contextId);
        if (active == null) {
            return;
        }
        active.attempt().handleTransportResult(contextId, active.runIndex(), true, null);
    }

    public static void transportFailed(long contextId, JoinStateMachine.FailureKind kind) {
        TRANSPORT_CANCELERS.remove(contextId);
        ActiveTransport active = ACTIVE_TRANSPORTS.remove(contextId);
        if (active == null) {
            return;
        }
        active.attempt().handleTransportResult(contextId, active.runIndex(), false, kind);
    }

    public static void transportLaunchFailed(long contextId, JoinStateMachine.FailureKind kind) {
        transportFailed(contextId, kind);
    }

    public static void cancelContext(long contextId) {
        if (contextId <= 0L) {
            return;
        }
        ActiveTransport active = ACTIVE_TRANSPORTS.get(contextId);
        if (active != null) {
            active.attempt().cancel();
            return;
        }
        GuestJoinAttempt inPlace = IN_PLACE_ATTEMPTS.get(contextId);
        if (inPlace != null) {
            inPlace.cancel();
        }
    }

    public static void registerInPlaceTransport(long contextId, InPlaceTransport transport) {
        if (contextId <= 0L || transport == null) {
            return;
        }
        ActiveTransport active = ACTIVE_TRANSPORTS.get(contextId);
        if (active == null) {
            transport.fail(false);
            return;
        }
        active.attempt().attachInPlaceTransport(contextId, transport);
    }

    private void attachInPlaceTransport(long contextId, InPlaceTransport transport) {
        boolean failNow = false;
        boolean failCancelled = false;
        synchronized (lock) {
            if (machine.isTerminal()) {
                failNow = true;
                failCancelled = machine.state() == JoinState.CANCELLED;
            } else if (contextId == currentContextId) {
                activeInPlaceTransport = transport;
                inPlaceContextId = contextId;
                IN_PLACE_ATTEMPTS.put(contextId, this);
            } else {
                failNow = true;
            }
        }
        if (failNow) {
            try {
                transport.fail(failCancelled);
            } catch (Throwable ignored) {
            }
        }
    }

    public static void registerTransportCanceler(long contextId, Runnable canceler) {
        if (contextId <= 0L || canceler == null) {
            return;
        }
        if (!ACTIVE_TRANSPORTS.containsKey(contextId)) {
            try {
                canceler.run();
            } catch (Throwable ignored) {
            }
            return;
        }
        TRANSPORT_CANCELERS.put(contextId, canceler);
    }

    public static long transportTimeoutMs(long contextId, long configuredTimeoutMs) {
        ActiveTransport active = ACTIVE_TRANSPORTS.get(contextId);
        long configured = Math.max(1L, configuredTimeoutMs);
        if (active == null) {
            return configured;
        }
        long remaining = active.attempt().machine.remainingBudgetMs(System.nanoTime());
        if (remaining <= 0L) {
            return 1L;
        }
        return Math.max(1L, Math.min(configured, remaining));
    }

    public static JoinStateMachine.FailureKind classifyFailure(
            Throwable cause,
            boolean timedOut,
            ConnectionDiagnostics.Diagnosis diagnosis
    ) {
        String text = errorText(cause);
        // Never auto-fallback on authentication/password failures or deliberate refusals,
        // even if address diagnostics would otherwise look retryable.
        if (text.contains("password") || text.contains("too many password attempts")
                || text.contains("authentication") || text.contains("auth failed")
                || text.contains("incorrect password") || text.contains("auth protocol")
                || matchesTranslatedAuthFailure(text)) {
            return JoinStateMachine.FailureKind.AUTH_PASSWORD;
        }
        if (text.contains("incompatib") || text.contains("unsupported protocol")
                || text.contains("protocol version") || text.contains("outdated")
                || text.contains("protocol mismatch")
                || text.contains("address family not supported") || text.contains("eafnosupport")
                || text.contains("protocol not supported")) {
            return JoinStateMachine.FailureKind.INCOMPATIBLE;
        }
        if (text.contains("connection refused") || text.contains("econnrefused")
                || text.contains("rejected") || text.contains("banned") || text.contains("whitelist")
                || text.contains("not whitelisted") || text.contains("server is full")
                || text.contains("kicked") || text.contains("deliberate")
                || text.contains("server closed")) {
            return JoinStateMachine.FailureKind.REFUSED;
        }
        if (text.contains("expired") || text.contains("stale") || text.contains("not found")
                || text.contains("invalid invite") || text.contains("no direct candidates")
                || text.contains("couldn't find an address")) {
            return JoinStateMachine.FailureKind.INVALID_CODE;
        }
        if (diagnosis != null) {
            switch (diagnosis.reason()) {
                case STALE_CODE, NO_ADDRESS -> {
                    return JoinStateMachine.FailureKind.INVALID_CODE;
                }
                case IPV6_IPV4_MISMATCH -> {
                    return JoinStateMachine.FailureKind.INCOMPATIBLE;
                }
                case CONNECTION_REFUSED, CLOSED_EARLY -> {
                    return JoinStateMachine.FailureKind.REFUSED;
                }
                case TIMEOUT -> {
                    return JoinStateMachine.FailureKind.TIMEOUT;
                }
                default -> {
                }
            }
        }
        if (timedOut || text.contains("timed out") || text.contains("timeout")) {
            return JoinStateMachine.FailureKind.TIMEOUT;
        }
        return JoinStateMachine.FailureKind.RETRYABLE;
    }

    private static boolean matchesTranslatedAuthFailure(String lowerText) {
        String[] keys = {
                "text.e4all_minecraft.auth.incorrectPassword",
                "text.e4all_minecraft.auth.rateLimited",
                "text.e4all_minecraft.auth.protocolMismatch",
                "text.e4all_minecraft.auth.passwordRequired"
        };
        for (String key : keys) {
            try {
                String localized = link.e4all.Mirror.translatedString(key);
                if (localized != null && !localized.isBlank() && !localized.equals(key)) {
                    String needle = localized.toLowerCase(Locale.ROOT);
                    if (!needle.isBlank() && lowerText.contains(needle)) {
                        return true;
                    }
                }
            } catch (Throwable ignored) {
            }
        }
        return false;
    }

    private static String errorText(Throwable cause) {
        if (cause == null) {
            return "";
        }
        StringBuilder sb = new StringBuilder();
        Throwable curr = cause;
        int depth = 0;
        while (curr != null && depth < 10) {
            if (curr.getMessage() != null && !curr.getMessage().isBlank()) {
                sb.append(curr.getMessage()).append(' ');
            }
            curr = curr.getCause();
            depth++;
        }
        return sb.toString().toLowerCase(Locale.ROOT);
    }

    private void scheduleTimersLocked() {
        cancelTasksLocked();
        long thresholdMs = machine.thresholdDelayMs();
        long budgetMs = machine.budgetDelayMs();
        if (signalingAvailable) {
            thresholdTask = SCHEDULER.schedule(this::onThresholdTimer, Math.max(0L, thresholdMs), TimeUnit.MILLISECONDS);
        }
        budgetTask = SCHEDULER.schedule(this::onBudgetTimer, Math.max(1L, budgetMs), TimeUnit.MILLISECONDS);
    }

    private void cancelTasksLocked() {
        if (thresholdTask != null) {
            thresholdTask.cancel(false);
            thresholdTask = null;
        }
        if (budgetTask != null) {
            budgetTask.cancel(false);
            budgetTask = null;
        }
    }

    private void onThresholdTimer() {
        Plan plan = new Plan();
        synchronized (lock) {
            if (machine.isTerminal()) {
                return;
            }
            long now = System.nanoTime();
            JoinStateMachine.Step step = machine.thresholdElapsed(now);
            applyStepLocked(step, now, plan);
        }
        executePlan(plan, null);
    }

    private void onBudgetTimer() {
        Plan plan = new Plan();
        synchronized (lock) {
            if (machine.isTerminal()) {
                return;
            }
            long now = System.nanoTime();
            JoinStateMachine.Step step = machine.budgetExpired(now);
            applyStepLocked(step, now, plan);
        }
        executePlan(plan, null);
    }

    private void handleTransportResult(
            long contextId,
            int runIndex,
            boolean success,
            JoinStateMachine.FailureKind failure
    ) {
        Plan plan = new Plan();
        synchronized (lock) {
            if (machine.isTerminal() || contextId != currentContextId) {
                return;
            }
            long now = System.nanoTime();
            JoinStateMachine.Step step = success
                    ? machine.runSucceeded(runIndex, now)
                    : machine.runFailed(runIndex, failure, now);
            if (!success) {
                currentContextId = 0L;
            }
            applyStepLocked(step, now, plan);
        }
        executePlan(plan, null);
    }

    private SignalingCallback signalingCallback(long startedNanos) {
        AtomicBoolean completed = new AtomicBoolean(false);
        return (ok, incompatible) -> {
            if (!completed.compareAndSet(false, true)) {
                return;
            }
            long durationMs = Math.max(0L, (System.nanoTime() - startedNanos) / 1_000_000L);
            Plan plan = new Plan();
            boolean apply = false;
            synchronized (lock) {
                if (machine.isTerminal()) {
                    return;
                }
                long now = System.nanoTime();
                JoinStateMachine.Step step = machine.signalingCompleted(ok, incompatible, now);
                JoinMetrics.INSTANCE.signalingFinished(durationMs, ok, incompatible);
                applyStepLocked(step, now, plan);
                apply = true;
            }
            if (apply) {
                executePlan(plan, null);
            }
        };
    }

    public void cancel() {
        Plan plan = new Plan();
        synchronized (lock) {
            if (machine.isTerminal()) {
                return;
            }
            long now = System.nanoTime();
            JoinStateMachine.Step step = machine.cancel(now);
            applyStepLocked(step, now, plan);
        }
        executePlan(plan, null);
    }

    private void applyStepLocked(JoinStateMachine.Step step, long now, Plan plan) {
        JoinState state = step.state();
        if (state != lastDispatchedState) {
            lastDispatchedState = state;
            plan.states.add(state);
        }
        if (step.terminal()) {
            cancelTasksLocked();
            if (currentContextId > 0L) {
                if (step.action() == JoinStateMachine.Action.CANCEL_TRANSPORT) {
                    plan.cancelTransportContextId = currentContextId;
                    ACTIVE_TRANSPORTS.remove(currentContextId);
                } else {
                    TRANSPORT_CANCELERS.remove(currentContextId);
                }
                currentContextId = 0L;
            }
            if (inPlaceContextId > 0L) {
                IN_PLACE_ATTEMPTS.remove(inPlaceContextId, this);
                inPlaceContextId = 0L;
            }
            InPlaceTransport pendingFail = activeInPlaceTransport;
            activeInPlaceTransport = null;
            if (pendingFail != null && step.state() != JoinState.CONNECTED) {
                plan.inPlaceFail = pendingFail;
                plan.inPlaceFailCancelled = step.state() == JoinState.CANCELLED;
                plan.cancelTransportContextId = 0L;
            }
            if (!terminalNotified) {
                terminalNotified = true;
                JoinOutcome outcome = buildOutcomeLocked(step);
                if (!plan.states.contains(state)) {
                    plan.states.add(state);
                    lastDispatchedState = state;
                }
                if (!outcomeRecorded && metricsStarted) {
                    outcomeRecorded = true;
                    recordOutcomeLocked(outcome);
                }
                plan.terminal = outcome;
            }
            return;
        }
        if (step.action() == JoinStateMachine.Action.START_SIGNALING) {
            signalingStartedNanos = now;
            if (thresholdTask != null) {
                thresholdTask.cancel(false);
                thresholdTask = null;
            }
            JoinMetrics.INSTANCE.fallbackStarted(Math.max(0L, step.fallbackDelayMs()));
            plan.startSignaling = true;
            plan.fallbackDelayMs = Math.max(0L, step.fallbackDelayMs());
        } else if (step.action() == JoinStateMachine.Action.START_ADDITIONAL_RUN) {
            if (machine.state() != JoinState.CONNECTING) {
                return;
            }
            currentContextId = NEXT_CONTEXT_ID.incrementAndGet();
            ACTIVE_TRANSPORTS.put(currentContextId, new ActiveTransport(currentContextId, this, 2));
            JoinMetrics.INSTANCE.automaticAdditionalRunStarted();
            plan.additionalContextId = currentContextId;
            if (activeInPlaceTransport != null) {
                if (inPlaceContextId > 0L) {
                    IN_PLACE_ATTEMPTS.remove(inPlaceContextId, this);
                }
                inPlaceContextId = currentContextId;
                IN_PLACE_ATTEMPTS.put(currentContextId, this);
                plan.inPlaceRetry = activeInPlaceTransport;
            } else {
                plan.startAdditional = true;
            }
            lastDispatchedState = JoinState.CONNECTING;
            if (!plan.states.contains(JoinState.CONNECTING)) {
                plan.states.add(JoinState.CONNECTING);
            }
        }
    }

    private JoinOutcome buildOutcomeLocked(JoinStateMachine.Step step) {
        long totalMs = Math.max(0L, (System.nanoTime() - createdAtNanos) / 1_000_000L);
        boolean success = step.state() == JoinState.CONNECTED;
        return new JoinOutcome(
                success,
                step.state(),
                step.failure(),
                totalMs,
                success && step.usedSignaling(),
                machine.signalingStarted(),
                machine.signalingIncompatible()
        );
    }

    private void recordOutcomeLocked(JoinOutcome outcome) {
        switch (outcome.state()) {
            case CONNECTED -> JoinMetrics.INSTANCE.attemptSucceeded(outcome.totalMs(), outcome.usedSignaling());
            case CANCELLED -> JoinMetrics.INSTANCE.attemptCancelled(outcome.totalMs());
            case FAILED -> JoinMetrics.INSTANCE.attemptFailed(outcome.totalMs());
            default -> {
            }
        }
    }

    private void executePlan(Plan plan, Object ignored) {
        if (plan.inPlaceFail != null) {
            try {
                plan.inPlaceFail.fail(plan.inPlaceFailCancelled);
            } catch (Throwable ignored2) {
            }
        }
        if (plan.cancelTransportContextId > 0L) {
            long ctx = plan.cancelTransportContextId;
            Runnable canceler = TRANSPORT_CANCELERS.remove(ctx);
            if (canceler != null) {
                try {
                    canceler.run();
                } catch (Throwable ignored2) {
                }
            }
        }
        for (JoinState state : plan.states) {
            dispatchState(state);
        }
        if (plan.launchInitial) {
            launchRun(plan.initialContextId, plan.initialRunIndex);
        }
        if (plan.inPlaceRetry != null) {
            try {
                plan.inPlaceRetry.retry(plan.additionalContextId);
            } catch (Throwable t) {
                transportLaunchFailed(plan.additionalContextId, JoinStateMachine.FailureKind.START_FAILURE);
            }
        } else if (plan.startAdditional) {
            launchRun(plan.additionalContextId, 2);
        }
        if (plan.startSignaling) {
            startSignaling();
        }
        if (plan.terminal != null) {
            notifyTerminal(plan.terminal);
        }
    }

    private void startSignaling() {
        long started = signalingStartedNanos;
        if (started < 0L) {
            started = System.nanoTime();
        }
        SignalingCallback callback = signalingCallback(started);
        if (signalingStarter == null) {
            callback.complete(false, false);
            return;
        }
        try {
            signalingStarter.start(this, callback, () -> !isTerminal());
        } catch (Throwable t) {
            callback.complete(false, false);
        }
    }

    private void dispatchState(JoinState state) {
        if (listener == null) {
            return;
        }
        try {
            listener.onStateChanged(state);
        } catch (Throwable ignored) {
        }
    }

    private void notifyTerminal(JoinOutcome outcome) {
        if (listener == null) {
            return;
        }
        try {
            listener.onTerminal(outcome);
        } catch (Throwable ignored) {
        }
    }

    private void launchRunLocked(long contextId, int runIndex, Plan plan) {
        if (runIndex == 1) {
            plan.launchInitial = true;
            plan.initialContextId = contextId;
            plan.initialRunIndex = runIndex;
        } else {
            plan.startAdditional = true;
            plan.additionalContextId = contextId;
        }
    }

    private void launchRun(long contextId, int runIndex) {
        if (launcher == null) {
            transportLaunchFailed(contextId, JoinStateMachine.FailureKind.START_FAILURE);
            return;
        }
        try {
            launcher.launch(contextId, runIndex, this);
        } catch (Throwable t) {
            transportLaunchFailed(contextId, JoinStateMachine.FailureKind.START_FAILURE);
        }
    }
}
