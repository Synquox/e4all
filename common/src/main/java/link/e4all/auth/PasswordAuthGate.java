package link.e4all.auth;

import java.util.Arrays;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;

public final class PasswordAuthGate {
    private static final long WINDOW_MS = 60_000L;
    private static final int MAX_FAILURES_PER_WINDOW = 5;
    private static final int MAX_CONCURRENT_HANDSHAKES = 16;

    private final char[] expectedPassword;
    private final long expiresAtMs;
    private final Map<String, Attempts> failures = new ConcurrentHashMap<>();
    private final AtomicInteger activeHandshakes = new AtomicInteger();
    private volatile boolean destroyed = false;

    private static final class Attempts {
        long windowStartMs;
        int count;
    }

    public PasswordAuthGate(char[] password) {
        this(password, 0L);
    }

    public PasswordAuthGate(char[] password, long expiresAtMs) {
        if (password == null || password.length == 0) {
            throw new IllegalArgumentException("password is empty");
        }
        this.expectedPassword = password.clone();
        this.expiresAtMs = expiresAtMs;
    }

    public boolean isExpired() {
        return expiresAtMs > 0 && System.currentTimeMillis() >= expiresAtMs;
    }

    public byte[] expectedResponse(byte[] nonce) {
        if (destroyed || isExpired()) {
            return new byte[PasswordHandshake.RESPONSE_LEN];
        }
        return PasswordHandshake.responseFor(expectedPassword, nonce);
    }

    public boolean tryEnterHandshake(String peerKey) {
        if (destroyed || isExpired()) return false;
        if (!allow(peerKey)) return false;
        int active = activeHandshakes.incrementAndGet();
        if (active > MAX_CONCURRENT_HANDSHAKES) {
            activeHandshakes.decrementAndGet();
            return false;
        }
        return true;
    }

    public void exitHandshake() {
        activeHandshakes.updateAndGet(v -> Math.max(0, v - 1));
    }

    private boolean allow(String peerKey) {
        String key = peerKey == null ? "unknown" : peerKey;
        long now = System.currentTimeMillis();
        Attempts a = failures.computeIfAbsent(key, k -> new Attempts());
        synchronized (a) {
            if (now - a.windowStartMs > WINDOW_MS) {
                a.windowStartMs = now;
                a.count = 0;
            }
            return a.count < MAX_FAILURES_PER_WINDOW;
        }
    }

    public void recordFailure(String peerKey) {
        String key = peerKey == null ? "unknown" : peerKey;
        long now = System.currentTimeMillis();
        Attempts a = failures.computeIfAbsent(key, k -> new Attempts());
        synchronized (a) {
            if (now - a.windowStartMs > WINDOW_MS) {
                a.windowStartMs = now;
                a.count = 0;
            }
            a.count++;
        }
        if (failures.size() > 256) {
            failures.entrySet().removeIf(e -> now - e.getValue().windowStartMs > WINDOW_MS * 5);
        }
    }

    public void recordSuccess(String peerKey) {
        // keep failures so a right guess can't reset the throttle
    }

    public void destroy() {
        destroyed = true;
        synchronized (expectedPassword) {
            Arrays.fill(expectedPassword, '\0');
        }
        failures.clear();
    }
}
