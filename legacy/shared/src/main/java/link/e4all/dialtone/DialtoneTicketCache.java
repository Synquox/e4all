package link.e4all.dialtone;

import java.util.Iterator;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

public final class DialtoneTicketCache {
    private static final long TTL_MS = 60_000L;
    private static final int MAX_ENTRIES = 64;

    private static final Map<String, Entry> ENTRIES = new ConcurrentHashMap<String, Entry>();

    private DialtoneTicketCache() {
    }

    public static final class Lookup {
        public final String ticket;
        public final String sessionId;
        public final boolean noTicket;

        Lookup(String ticket, String sessionId) {
            this.ticket = ticket;
            this.sessionId = sessionId;
            this.noTicket = ticket == null;
        }

        public boolean hasTicket() {
            return ticket != null;
        }
    }

    public static Lookup fresh(String host) {
        if (host == null) {
            return null;
        }
        Entry entry = ENTRIES.get(host);
        if (entry == null) {
            return null;
        }
        if (System.currentTimeMillis() - entry.atMs > TTL_MS) {
            ENTRIES.remove(host, entry);
            return null;
        }
        return new Lookup(entry.ticket, entry.sessionId);
    }

    public static void putTicket(String host, String ticket) {
        put(host, ticket, null);
    }

    public static void putTicket(String host, String ticket, String sessionId) {
        put(host, ticket, sessionId);
    }

    public static void putNoTicket(String host) {
        put(host, null, null);
    }

    private static void put(String host, String ticket, String sessionId) {
        if (host == null) {
            return;
        }
        if (ENTRIES.size() >= MAX_ENTRIES) {
            long now = System.currentTimeMillis();
            Iterator<Map.Entry<String, Entry>> it = ENTRIES.entrySet().iterator();
            while (it.hasNext()) {
                if (now - it.next().getValue().atMs > TTL_MS) {
                    it.remove();
                }
            }
        }
        ENTRIES.put(host, new Entry(ticket, sessionId, System.currentTimeMillis()));
    }

    private static final class Entry {
        final String ticket;
        final String sessionId;
        final long atMs;

        Entry(String ticket, String sessionId, long atMs) {
            this.ticket = ticket;
            this.sessionId = sessionId;
            this.atMs = atMs;
        }
    }
}
