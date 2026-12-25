package link.e4all.auth;

import java.util.Arrays;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

public final class PendingPasswordAuth {
    private static final Map<String, char[]> PENDING = new ConcurrentHashMap<>();
    private static final long MAX_AGE_MS = 120_000L;
    private static final Map<String, Long> CREATED = new ConcurrentHashMap<>();

    private PendingPasswordAuth() {}

    public static void put(String ticket, char[] password) {
        if (ticket == null || ticket.isBlank() || password == null || password.length == 0) {
            return;
        }
        pruneExpired(System.currentTimeMillis());
        char[] previous = PENDING.put(ticket, password.clone());
        CREATED.put(ticket, System.currentTimeMillis());
        if (previous != null) {
            Arrays.fill(previous, '\0');
        }
    }

    public static void remove(String ticket) {
        if (ticket == null || ticket.isBlank()) {
            return;
        }
        CREATED.remove(ticket);
        char[] secret = PENDING.remove(ticket);
        if (secret != null) {
            Arrays.fill(secret, '\0');
        }
    }

    private static void pruneExpired(long nowMs) {
        for (Map.Entry<String, Long> entry : CREATED.entrySet()) {
            Long created = entry.getValue();
            if (created == null || nowMs - created > MAX_AGE_MS) {
                remove(entry.getKey());
            }
        }
    }

    public static char[] consume(String ticket) {
        if (ticket == null) return null;
        Long created = CREATED.remove(ticket);
        char[] secret = PENDING.remove(ticket);
        if (secret == null) return null;
        if (created == null || System.currentTimeMillis() - created > MAX_AGE_MS) {
            Arrays.fill(secret, '\0');
            return null;
        }
        return secret;
    }

    public static void clear() {
        for (char[] secret : PENDING.values()) {
            if (secret != null) Arrays.fill(secret, '\0');
        }
        PENDING.clear();
        CREATED.clear();
    }
}
