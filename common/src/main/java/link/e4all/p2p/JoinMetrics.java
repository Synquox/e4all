package link.e4all.p2p;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.LongAdder;

public final class JoinMetrics {
    public static final JoinMetrics INSTANCE = new JoinMetrics();

    private static final int MAX_SAMPLES = 4096;

    private final LongAdder attempts = new LongAdder();
    private final LongAdder connected = new LongAdder();
    private final LongAdder directSuccess = new LongAdder();
    private final LongAdder signalingAssistedSuccess = new LongAdder();
    private final LongAdder fallbackStarted = new LongAdder();
    private final LongAdder automaticAdditionalRuns = new LongAdder();
    private final LongAdder cancellations = new LongAdder();
    private final LongAdder failures = new LongAdder();
    private final LongAdder signalingFailures = new LongAdder();
    private final LongAdder signalingIncompatible = new LongAdder();
    private final LongAdder wsConnectAttempts = new LongAdder();
    private final LongAdder wsReconnects = new LongAdder();
    private final LongAdder wsIncompatible = new LongAdder();
    private final LongAdder workerRequests = new LongAdder();
    private final LongAdder hostWorkerRequests = new LongAdder();
    private final LongAdder hostSessions = new LongAdder();
    private final LongAdder hostedMs = new LongAdder();

    private final ConcurrentLinkedQueue<Long> joinTotalMs = new ConcurrentLinkedQueue<>();
    private final ConcurrentLinkedQueue<Long> directSuccessMs = new ConcurrentLinkedQueue<>();
    private final ConcurrentLinkedQueue<Long> fallbackDelayMs = new ConcurrentLinkedQueue<>();
    private final ConcurrentLinkedQueue<Long> signalingMs = new ConcurrentLinkedQueue<>();
    private final ConcurrentLinkedQueue<Long> wsReconnectDelayMs = new ConcurrentLinkedQueue<>();
    private final AtomicInteger joinTotalCount = new AtomicInteger();
    private final AtomicInteger directSuccessCount = new AtomicInteger();
    private final AtomicInteger fallbackDelayCount = new AtomicInteger();
    private final AtomicInteger signalingCount = new AtomicInteger();
    private final AtomicInteger wsReconnectDelayCount = new AtomicInteger();

    private JoinMetrics() {}

    public void attemptStarted() {
        attempts.increment();
    }

    public void attemptConnected(boolean usedSignaling) {
        connected.increment();
        if (usedSignaling) {
            signalingAssistedSuccess.increment();
        } else {
            directSuccess.increment();
        }
    }

    public void fallbackStarted(long delayMs) {
        fallbackStarted.increment();
        addSample(fallbackDelayMs, fallbackDelayCount, Math.max(0L, delayMs));
    }

    public void automaticAdditionalRunStarted() {
        automaticAdditionalRuns.increment();
    }

    public void attemptCancelled(long totalMs) {
        cancellations.increment();
        addSample(joinTotalMs, joinTotalCount, Math.max(0L, totalMs));
    }

    public void attemptFailed(long totalMs) {
        failures.increment();
        addSample(joinTotalMs, joinTotalCount, Math.max(0L, totalMs));
    }

    public void attemptSucceeded(long totalMs, boolean usedSignaling) {
        attemptConnected(usedSignaling);
        addSample(joinTotalMs, joinTotalCount, Math.max(0L, totalMs));
        if (!usedSignaling) {
            addSample(directSuccessMs, directSuccessCount, Math.max(0L, totalMs));
        }
    }

    public void signalingFinished(long durationMs, boolean ok, boolean incompatible) {
        addSample(signalingMs, signalingCount, Math.max(0L, durationMs));
        if (!ok) {
            signalingFailures.increment();
            if (incompatible) {
                signalingIncompatible.increment();
            }
        }
    }

    public void workerRequest() {
        workerRequests.increment();
    }

    public void hostWorkerRequest() {
        workerRequests.increment();
        hostWorkerRequests.increment();
    }

    public void wsConnectAttempt() {
        wsConnectAttempts.increment();
    }

    public void wsReconnect(long delayMs) {
        wsReconnects.increment();
        addSample(wsReconnectDelayMs, wsReconnectDelayCount, Math.max(0L, delayMs));
    }

    public void wsIncompatible() {
        wsIncompatible.increment();
    }

    public void hostSessionStarted() {
        hostSessions.increment();
    }

    public void hostSessionEnded(long durationMs) {
        hostedMs.add(Math.max(0L, durationMs));
    }

    public Snapshot snapshot() {
        List<Long> total = sortedCopy(joinTotalMs);
        List<Long> direct = sortedCopy(directSuccessMs);
        List<Long> fallback = sortedCopy(fallbackDelayMs);
        List<Long> signaling = sortedCopy(signalingMs);
        List<Long> reconnect = sortedCopy(wsReconnectDelayMs);
        long attemptCount = attempts.sum();
        long connectedCount = connected.sum();
        return new Snapshot(
                attemptCount,
                connectedCount,
                directSuccess.sum(),
                signalingAssistedSuccess.sum(),
                fallbackStarted.sum(),
                automaticAdditionalRuns.sum(),
                cancellations.sum(),
                failures.sum(),
                signalingFailures.sum(),
                signalingIncompatible.sum(),
                wsConnectAttempts.sum(),
                wsReconnects.sum(),
                wsIncompatible.sum(),
                workerRequests.sum(),
                hostWorkerRequests.sum(),
                hostSessions.sum(),
                hostedMs.sum(),
                percentile(total, 0.50),
                percentile(total, 0.95),
                percentile(direct, 0.50),
                percentile(direct, 0.95),
                percentile(fallback, 0.50),
                percentile(fallback, 0.95),
                percentile(signaling, 0.50),
                percentile(signaling, 0.95),
                percentile(reconnect, 0.50),
                percentile(reconnect, 0.95)
        );
    }

    public synchronized void reset() {
        attempts.reset();
        connected.reset();
        directSuccess.reset();
        signalingAssistedSuccess.reset();
        fallbackStarted.reset();
        automaticAdditionalRuns.reset();
        cancellations.reset();
        failures.reset();
        signalingFailures.reset();
        signalingIncompatible.reset();
        wsConnectAttempts.reset();
        wsReconnects.reset();
        wsIncompatible.reset();
        workerRequests.reset();
        hostWorkerRequests.reset();
        hostSessions.reset();
        hostedMs.reset();
        clearSamples(joinTotalMs, joinTotalCount);
        clearSamples(directSuccessMs, directSuccessCount);
        clearSamples(fallbackDelayMs, fallbackDelayCount);
        clearSamples(signalingMs, signalingCount);
        clearSamples(wsReconnectDelayMs, wsReconnectDelayCount);
    }

    private static void clearSamples(ConcurrentLinkedQueue<Long> queue, AtomicInteger count) {
        queue.clear();
        count.set(0);
    }

    private static void addSample(ConcurrentLinkedQueue<Long> queue, AtomicInteger count, long value) {
        queue.add(value);
        int n = count.incrementAndGet();
        while (n > MAX_SAMPLES) {
            if (queue.poll() != null) {
                int updated = count.decrementAndGet();
                if (updated <= MAX_SAMPLES) {
                    break;
                }
            } else {
                break;
            }
        }
    }

    private static List<Long> sortedCopy(ConcurrentLinkedQueue<Long> queue) {
        List<Long> list = new ArrayList<>(queue);
        list.sort(Long::compareTo);
        return list;
    }

    public static long percentile(List<Long> sortedAscending, double percentile) {
        if (sortedAscending == null || sortedAscending.isEmpty()) {
            return -1L;
        }
        int index = (int) Math.ceil(percentile * sortedAscending.size()) - 1;
        index = Math.max(0, Math.min(index, sortedAscending.size() - 1));
        return sortedAscending.get(index);
    }

    public record Snapshot(
            long attempts,
            long connected,
            long directSuccess,
            long signalingAssistedSuccess,
            long fallbackStarted,
            long automaticAdditionalRuns,
            long cancellations,
            long failures,
            long signalingFailures,
            long signalingIncompatible,
            long wsConnectAttempts,
            long wsReconnects,
            long wsIncompatible,
            long workerRequests,
            long hostWorkerRequests,
            long hostSessions,
            long hostedMs,
            long joinTotalMedianMs,
            long joinTotalP95Ms,
            long directSuccessMedianMs,
            long directSuccessP95Ms,
            long fallbackDelayMedianMs,
            long fallbackDelayP95Ms,
            long signalingMedianMs,
            long signalingP95Ms,
            long wsReconnectDelayMedianMs,
            long wsReconnectDelayP95Ms
    ) {
        public double directSuccessShare() {
            return attempts <= 0 ? 0.0 : (double) directSuccess / attempts;
        }

        public double fallbackRate() {
            return attempts <= 0 ? 0.0 : (double) fallbackStarted / attempts;
        }

        public double cancellationRate() {
            return attempts <= 0 ? 0.0 : (double) cancellations / attempts;
        }

        public double workerRequestsPerHostingHour(double hostedSeconds) {
            if (hostedSeconds <= 0.0 || hostSessions <= 0L) {
                return 0.0;
            }
            double perSession = (double) hostWorkerRequests / (double) hostSessions;
            return perSession * (3600.0 / hostedSeconds);
        }

        public double workerRequestsPerHostingHour() {
            if (hostedMs <= 0L) {
                return 0.0;
            }
            return (double) hostWorkerRequests * 3_600_000.0 / (double) hostedMs;
        }
    }
}
