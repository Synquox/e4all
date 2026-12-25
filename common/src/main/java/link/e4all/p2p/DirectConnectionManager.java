package link.e4all.p2p;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

public final class DirectConnectionManager {
    private static final ScheduledExecutorService TIMEOUT_SCHEDULER =
            Executors.newSingleThreadScheduledExecutor(r -> {
                Thread t = new Thread(r, "e4all-direct-conn-timeout");
                t.setDaemon(true);
                return t;
            });

    @FunctionalInterface
    public interface Dialer<T> {
        CompletableFuture<T> dial(DirectCandidate candidate);
    }

    public static final class DirectConnectionException extends RuntimeException {
        private final List<String> attemptErrors;

        public DirectConnectionException(String message, List<String> attemptErrors) {
            super(message);
            this.attemptErrors = attemptErrors == null ? List.of() : Collections.unmodifiableList(attemptErrors);
        }

        public List<String> attemptErrors() {
            return attemptErrors;
        }
    }

    public record ConnectResult<T>(DirectCandidate winner, T connection, int attemptsStarted) {}

    private final long maxCandidateAgeMs;
    private final Set<String> activeKeys = ConcurrentHashMap.newKeySet();

    public DirectConnectionManager() {
        this(ConnectionCode.DEFAULT_MAX_AGE_MS);
    }

    public DirectConnectionManager(long maxCandidateAgeMs) {
        this.maxCandidateAgeMs = maxCandidateAgeMs;
    }

    public List<DirectCandidate> filterAndSort(List<DirectCandidate> input, long nowMs) {
        if (input == null || input.isEmpty()) {
            return List.of();
        }
        Set<DirectCandidate> unique = new LinkedHashSet<>();
        for (DirectCandidate c : input) {
            if (c == null) continue;
            if (c.isStale(nowMs, maxCandidateAgeMs)) {
                continue;
            }
            unique.add(c);
        }
        List<DirectCandidate> sorted = new ArrayList<>(unique);
        Collections.sort(sorted);
        return sorted;
    }

    public <T> CompletableFuture<ConnectResult<T>> connectParallel(
            List<DirectCandidate> rawCandidates,
            Dialer<T> dialer,
            long timeoutMs,
            Runnable closeOnLose) {
        return connectParallel(rawCandidates, dialer, timeoutMs, System.currentTimeMillis(), closeOnLose);
    }

    public <T> CompletableFuture<ConnectResult<T>> connectParallel(
            List<DirectCandidate> rawCandidates,
            Dialer<T> dialer,
            long timeoutMs,
            long nowMs,
            Runnable closeOnLose) {
        CompletableFuture<ConnectResult<T>> overall = new CompletableFuture<>();
        List<DirectCandidate> candidates = filterAndSort(rawCandidates, nowMs);
        if (candidates.isEmpty()) {
            String msg = (rawCandidates == null || rawCandidates.isEmpty())
                    ? "Couldn't find an address for the host (relays are disabled). Ask the host for a new invite code."
                    : "This invite code is stale or expired (relays are disabled). Ask the host for a fresh code.";
            overall.completeExceptionally(new DirectConnectionException(msg, List.of()));
            return overall;
        }

        List<DirectCandidate> toDial = new ArrayList<>();
        for (DirectCandidate c : candidates) {
            String key = candidateKey(c);
            if (activeKeys.add(key)) {
                toDial.add(c);
            }
        }
        if (toDial.isEmpty()) {
            overall.completeExceptionally(new DirectConnectionException(
                    "Connection attempt already in progress for all provided direct candidates.", List.of()));
            return overall;
        }

        final AtomicBoolean won = new AtomicBoolean(false);
        final AtomicInteger remaining = new AtomicInteger(toDial.size());
        final List<String> errors = Collections.synchronizedList(new ArrayList<>());
        final List<CompletableFuture<T>> inflight = Collections.synchronizedList(new ArrayList<>());

        long effectiveTimeout = Math.max(200L, timeoutMs);
        ScheduledFuture<?> timeoutTask = TIMEOUT_SCHEDULER.schedule(() -> {
            if (won.compareAndSet(false, true)) {
                for (CompletableFuture<T> f : inflight) {
                    f.cancel(false);
                }
                for (DirectCandidate c : toDial) {
                    activeKeys.remove(candidateKey(c));
                }
                List<String> errorSnapshot = new ArrayList<>(errors);
                ConnectionDiagnostics.Diagnosis diagnosis =
                        ConnectionDiagnostics.diagnoseForCandidates(toDial, true, errorSnapshot);
                overall.completeExceptionally(new DirectConnectionException(
                        "Timed out after " + effectiveTimeout + " ms (relays are disabled). " + diagnosis.message(),
                        errorSnapshot));
            }
        }, effectiveTimeout, TimeUnit.MILLISECONDS);

        for (DirectCandidate candidate : toDial) {
            CompletableFuture<T> attempt;
            try {
                attempt = dialer.dial(candidate);
                if (attempt == null) {
                    attempt = CompletableFuture.failedFuture(new IllegalStateException("Dialer returned null"));
                }
            } catch (Throwable t) {
                attempt = CompletableFuture.failedFuture(t);
            }
            inflight.add(attempt);
            final CompletableFuture<T> finalAttempt = attempt;
            finalAttempt.whenComplete((conn, err) -> {
                activeKeys.remove(candidateKey(candidate));
                if (err == null && conn != null) {
                    if (won.compareAndSet(false, true)) {
                        timeoutTask.cancel(false);
                        for (CompletableFuture<T> other : inflight) {
                            if (other != finalAttempt) {
                                other.cancel(false);
                            }
                        }
                        overall.complete(new ConnectResult<>(candidate, conn, toDial.size()));
                    } else if (closeOnLose != null) {
                        try {
                            closeOnLose.run();
                        } catch (Throwable ignored) {}
                    }
                    return;
                }
                String detail = err == null ? "null connection" : (err.getMessage() != null ? err.getMessage() : err.getClass().getSimpleName());
                errors.add(candidate.formatCompact() + ": " + detail);
                if (remaining.decrementAndGet() == 0 && won.compareAndSet(false, true)) {
                    timeoutTask.cancel(false);
                    List<String> errorSnapshot = new ArrayList<>(errors);
                    ConnectionDiagnostics.Diagnosis diagnosis =
                            ConnectionDiagnostics.diagnoseForCandidates(toDial, false, errorSnapshot);
                    overall.completeExceptionally(new DirectConnectionException(
                            "Tried " + toDial.size() + " address(es) (relays are disabled). " + diagnosis.message(),
                            errorSnapshot));
                }
            });
        }

        return overall;
    }

    public int activeDialCount() {
        return activeKeys.size();
    }

    private static String candidateKey(DirectCandidate c) {
        if (c.isTicket()) {
            return "ticket:" + c.ticket();
        }
        return c.type().name() + ":" + c.host() + ":" + c.port();
    }
}
