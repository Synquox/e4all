package link.e4all.p2p;

public final class JoinStateMachine {
    public enum Action {
        NONE,
        START_SIGNALING,
        START_ADDITIONAL_RUN,
        CANCEL_TRANSPORT
    }

    public enum FailureKind {
        RETRYABLE,
        TIMEOUT,
        AUTH_PASSWORD,
        INVALID_CODE,
        REFUSED,
        INCOMPATIBLE,
        CANCELLED,
        START_FAILURE;

        public boolean automaticFallbackEligible() {
            return this == RETRYABLE || this == TIMEOUT;
        }

        public boolean isTerminalCancellation() {
            return this == CANCELLED;
        }
    }

    public record Step(
            Action action,
            JoinState state,
            boolean terminal,
            boolean success,
            boolean usedSignaling,
            long fallbackDelayMs,
            FailureKind failure
    ) {}

    private final long thresholdNanos;
    private final long budgetNanos;
    private final boolean signalingAvailable;

    private JoinState state = JoinState.RESOLVING;
    private boolean terminal;
    private boolean success;
    private boolean usedSignaling;
    private FailureKind failure;

    private long startNanos = -1L;
    private long budgetDeadlineNanos = -1L;
    private long signalingStartedNanos = -1L;
    private long fallbackDelayMs = -1L;

    private boolean directDone;
    private boolean signalingStarted;
    private boolean signalingDone;
    private boolean signalingOk;
    private boolean signalingIncompatible;
    private boolean additionalRunUsed;
    private int activeRun; // 1 = original direct attempt, 2 = automatic additional attempt

    public JoinStateMachine(long thresholdMs, long budgetMs, boolean signalingAvailable) {
        this.thresholdNanos = Math.max(0L, thresholdMs) * 1_000_000L;
        this.budgetNanos = Math.max(1L, budgetMs) * 1_000_000L;
        this.signalingAvailable = signalingAvailable;
    }

    public synchronized Step failBeforeDirect(FailureKind kind, long nowNanos) {
        if (terminal) {
            return step(Action.NONE);
        }
        failure = kind == null ? FailureKind.INVALID_CODE : kind;
        activeRun = 0;
        finishFailure();
        return step(Action.NONE);
    }

    public synchronized Step beginDirect(long nowNanos) {
        if (terminal || state != JoinState.RESOLVING) {
            return step(Action.NONE);
        }
        state = JoinState.DIRECT_CONNECTING;
        startNanos = nowNanos;
        budgetDeadlineNanos = nowNanos + budgetNanos;
        activeRun = 1;
        return step(Action.NONE);
    }

    public synchronized Step thresholdElapsed(long nowNanos) {
        if (terminal || state != JoinState.DIRECT_CONNECTING || directDone || signalingStarted) {
            return step(Action.NONE);
        }
        if (!signalingAvailable || nowNanos >= budgetDeadlineNanos) {
            return step(Action.NONE);
        }
        signalingStarted = true;
        signalingStartedNanos = nowNanos;
        fallbackDelayMs = startNanos >= 0L ? nanosToMs(nowNanos - startNanos) : 0L;
        state = JoinState.SIGNALING_PREPARING;
        return step(Action.START_SIGNALING);
    }

    public synchronized Step runSucceeded(int run, long nowNanos) {
        if (terminal || run != activeRun) {
            return step(Action.NONE);
        }
        terminal = true;
        success = true;
        usedSignaling = run == 2;
        activeRun = 0;
        state = JoinState.CONNECTED;
        return step(Action.NONE);
    }

    public synchronized Step runFailed(int run, FailureKind kind, long nowNanos) {
        if (terminal || run != activeRun) {
            return step(Action.NONE);
        }
        FailureKind effective = kind == null ? FailureKind.START_FAILURE : kind;
        if (effective == FailureKind.CANCELLED) {
            return cancelLocked(nowNanos);
        }
        if (run == 2) {
            activeRun = 0;
            failure = effective;
            finishFailure();
            return step(Action.NONE);
        }

        // Original direct run failed. A pending/running direct attempt is over.
        directDone = true;
        activeRun = 0;
        failure = effective;
        if (!effective.automaticFallbackEligible() || !signalingAvailable || nowNanos >= budgetDeadlineNanos) {
            finishFailure();
            return step(Action.NONE);
        }
        if (signalingDone) {
            if (signalingOk && !additionalRunUsed && nowNanos < budgetDeadlineNanos) {
                return startAdditionalRunLocked();
            }
            finishFailure();
            return step(Action.NONE);
        }
        if (!signalingStarted) {
            signalingStarted = true;
            signalingStartedNanos = nowNanos;
            fallbackDelayMs = startNanos >= 0L ? nanosToMs(nowNanos - startNanos) : 0L;
            state = JoinState.SIGNALING_PREPARING;
            return step(Action.START_SIGNALING);
        }
        // Signaling preparation is already in flight; wait for its completion.
        state = JoinState.SIGNALING_PREPARING;
        return step(Action.NONE);
    }

    public synchronized Step signalingCompleted(boolean ok, boolean incompatible, long nowNanos) {
        if (terminal || !signalingStarted || signalingDone) {
            return step(Action.NONE);
        }
        signalingDone = true;
        signalingOk = ok;
        signalingIncompatible = incompatible;
        if (!ok) {
            if (directDone) {
                finishFailure();
                return step(Action.NONE);
            }
            // Keep waiting for the already running direct attempt; no fallback is possible now.
            state = JoinState.DIRECT_CONNECTING;
            return step(Action.NONE);
        }
        if (directDone) {
            if (!signalingIncompatible && !additionalRunUsed && nowNanos < budgetDeadlineNanos) {
                return startAdditionalRunLocked();
            }
            finishFailure();
        } else {
            // Signaling preparation finished while the original direct attempt keeps running.
            // Do not cancel or replace it; reflect that we are back to waiting on direct.
            state = JoinState.DIRECT_CONNECTING;
        }
        return step(Action.NONE);
    }

    public synchronized Step budgetExpired(long nowNanos) {
        if (terminal) {
            return step(Action.NONE);
        }
        failure = FailureKind.TIMEOUT;
        activeRun = 0;
        finishFailure();
        return step(Action.CANCEL_TRANSPORT);
    }

    public synchronized Step cancel(long nowNanos) {
        if (terminal) {
            return step(Action.NONE);
        }
        return cancelLocked(nowNanos);
    }

    private Step cancelLocked(long nowNanos) {
        failure = FailureKind.CANCELLED;
        activeRun = 0;
        terminal = true;
        success = false;
        usedSignaling = false;
        state = JoinState.CANCELLED;
        return step(Action.CANCEL_TRANSPORT);
    }

    private Step startAdditionalRunLocked() {
        additionalRunUsed = true;
        activeRun = 2;
        state = JoinState.CONNECTING;
        return step(Action.START_ADDITIONAL_RUN);
    }

    private void finishFailure() {
        terminal = true;
        success = false;
        usedSignaling = false;
        state = JoinState.FAILED;
    }

    private Step step(Action action) {
        return new Step(action, state, terminal, success, usedSignaling, fallbackDelayMs, failure);
    }

    public synchronized JoinState state() {
        return state;
    }

    public synchronized boolean isTerminal() {
        return terminal;
    }

    public synchronized boolean isSuccessful() {
        return terminal && success;
    }

    public synchronized boolean usedSignaling() {
        return terminal && success && usedSignaling;
    }

    public synchronized FailureKind failure() {
        return failure;
    }

    public synchronized boolean signalingIncompatible() {
        return signalingIncompatible;
    }

    public synchronized boolean signalingStarted() {
        return signalingStarted;
    }

    public synchronized long fallbackDelayMs() {
        return fallbackDelayMs;
    }

    public synchronized long thresholdDelayMs() {
        return nanosToMs(thresholdNanos);
    }

    public synchronized long budgetDelayMs() {
        return nanosToMs(budgetNanos);
    }

    public synchronized long remainingBudgetMs(long nowNanos) {
        if (budgetDeadlineNanos < 0L) {
            return nanosToMs(budgetNanos);
        }
        return Math.max(0L, nanosToMs(budgetDeadlineNanos - nowNanos));
    }

    public synchronized long budgetDeadlineNanos() {
        return budgetDeadlineNanos;
    }

    private static long nanosToMs(long nanos) {
        return Math.max(0L, nanos / 1_000_000L);
    }
}
