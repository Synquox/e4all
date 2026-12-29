package link.e4all.dialtone;

import com.google.gson.Gson;
import com.google.gson.JsonObject;
import org.tinylog.Logger;
import org.tinylog.TaggedLogger;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;

public final class DialtoneTicketResolver {
    private static final TaggedLogger LOGGER = Logger.tag("e4all_legacy");
    private static final Gson GSON = new Gson();

    private static final ThreadLocal<PendingTarget> PENDING_TARGET = new ThreadLocal<PendingTarget>();

    public static final class PendingTarget {
        public final String ticket;
        public final String sessionId;
        public final boolean hasRelayFallback = false;
        public final String rawHost;
        public final int port;

        public PendingTarget(String ticket, boolean ignoredRelayFlag, String rawHost, int port) {
            this(ticket, null, ignoredRelayFlag, rawHost, port);
        }

        public PendingTarget(String ticket, String sessionId, boolean ignoredRelayFlag, String rawHost, int port) {
            this.ticket = ticket;
            this.sessionId = (sessionId == null || sessionId.trim().isEmpty()) ? null : sessionId.trim();
            this.rawHost = rawHost;
            this.port = port;
        }
    }

    private DialtoneTicketResolver() {
    }

    public static void setPendingTarget(PendingTarget target) {
        if (target == null) {
            PENDING_TARGET.remove();
        } else {
            PENDING_TARGET.set(target);
        }
    }

    public static PendingTarget getPendingTarget() {
        return PENDING_TARGET.get();
    }

    public static PendingTarget consumePendingTarget() {
        PendingTarget target = PENDING_TARGET.get();
        PENDING_TARGET.remove();
        return target;
    }

    public static void clearPendingTarget() {
        PENDING_TARGET.remove();
    }

    public static boolean isDirectTicketOrShortCode(String host) {
        if (host == null) {
            return false;
        }
        String trimmed = host.trim();
        return trimmed.startsWith("v1_") || normalizeShortCode(trimmed) != null;
    }

    public static PendingTarget resolve(String rawHost, int port, boolean dialtoneEnabled, String inviteCodeServiceUrl) {
        if (!dialtoneEnabled || rawHost == null) {
            return null;
        }
        String cleanHost = rawHost.trim();
        if (cleanHost.endsWith(".e4all")) {
            cleanHost = cleanHost.substring(0, cleanHost.length() - 6);
        }
        if (cleanHost.startsWith("v1_")) {
            String body = cleanHost.substring(3);
            String ticket = body;
            String sessionId = null;
            int hashIdx = body.indexOf('#');
            if (hashIdx >= 0) {
                ticket = body.substring(0, hashIdx);
                sessionId = extractSessionId(body.substring(hashIdx + 1));
            }
            if (ticket.isEmpty()) {
                return null;
            }
            return new PendingTarget(ticket, sessionId, false, cleanHost, port);
        }
        String normalizedCode = normalizeShortCode(cleanHost);
        if (normalizedCode != null) {
            DialtoneTicketCache.Lookup cached = DialtoneTicketCache.fresh(normalizedCode);
            if (cached != null) {
                return cached.hasTicket() ? new PendingTarget(cached.ticket, cached.sessionId, false, cleanHost, port) : null;
            }
            if (inviteCodeServiceUrl != null && !inviteCodeServiceUrl.trim().isEmpty()) {
                try {
                    String base = inviteCodeServiceUrl.trim().replaceAll("/+$", "");
                    URL resolveUrl = new URL(base + "/api/v1/codes/" + normalizedCode);
                    HttpResult response = httpGet(resolveUrl);
                    if (response.status == 200) {
                        JsonObject json = GSON.fromJson(response.body, JsonObject.class);
                        if (json != null && json.has("invite")) {
                            String ticket = json.get("invite").getAsString();
                            if (ticket != null) {
                                if (ticket.startsWith("v1_")) {
                                    ticket = ticket.substring(3);
                                }
                                String embeddedSessionId = null;
                                int hashIdx = ticket.indexOf('#');
                                if (hashIdx >= 0) {
                                    embeddedSessionId = extractSessionId(ticket.substring(hashIdx + 1));
                                    ticket = ticket.substring(0, hashIdx);
                                }
                                if (!ticket.isEmpty()) {
                                    String sessionId = json.has("sessionId") && !json.get("sessionId").isJsonNull()
                                            ? json.get("sessionId").getAsString()
                                            : null;
                                    if (sessionId == null || sessionId.trim().isEmpty()) {
                                        sessionId = embeddedSessionId;
                                    }
                                    DialtoneTicketCache.putTicket(normalizedCode, ticket, sessionId);
                                    return new PendingTarget(ticket, sessionId, false, cleanHost, port);
                                }
                            }
                        }
                    } else if (response.status == 404) {
                        DialtoneTicketCache.putNoTicket(normalizedCode);
                        LOGGER.debug("e4all: short code '{}' not found or expired", normalizedCode);
                    } else {
                        LOGGER.warn("e4all: Failed to resolve short code '{}': HTTP {}", normalizedCode, response.status);
                    }
                } catch (Throwable t) {
                    LOGGER.warn("e4all: Failed to resolve short code '{}'", normalizedCode, t);
                }
            } else {
                LOGGER.debug("e4all: Invite-Code server not configured for short code '{}' (use a Long Connection Code v1_...)", normalizedCode);
            }
            return null;
        }
        return null;
    }

    private static String extractSessionId(String metaPart) {
        if (metaPart == null || metaPart.trim().isEmpty()) {
            return null;
        }
        try {
            byte[] decodedBytes = java.util.Base64.getUrlDecoder().decode(metaPart.trim());
            String decoded = new String(decodedBytes, StandardCharsets.UTF_8);
            String[] parts = decoded.split(";");
            for (int i = 0; i < parts.length; i++) {
                String part = parts[i];
                if (part.startsWith("s=")) {
                    return sanitizeSessionId(part.substring(2));
                }
            }
        } catch (Throwable ignored) {
        }
        return null;
    }

    private static String sanitizeSessionId(String raw) {
        if (raw == null) {
            return null;
        }
        String trimmed = raw.trim();
        if (trimmed.isEmpty() || trimmed.length() > 128) {
            return null;
        }
        for (int i = 0; i < trimmed.length(); i++) {
            char c = trimmed.charAt(i);
            boolean ok = (c >= 'a' && c <= 'z')
                    || (c >= 'A' && c <= 'Z')
                    || (c >= '0' && c <= '9')
                    || c == '_' || c == '-';
            if (!ok) {
                return null;
            }
        }
        return trimmed;
    }

    public static String normalizeShortCode(String host) {
        if (host == null || host.indexOf('.') >= 0 || host.indexOf(':') >= 0) {
            return null;
        }
        String trimmed = host.trim();
        boolean hasSeparator = trimmed.indexOf('-') >= 0 || trimmed.indexOf(' ') >= 0;
        String s = trimmed.replace("-", "").replace(" ", "");
        if (s.length() != 8) {
            return null;
        }
        boolean hasDigit = false;
        StringBuilder sb = new StringBuilder(9);
        for (int i = 0; i < 8; i++) {
            if (i == 4) {
                sb.append('-');
            }
            char c = Character.toUpperCase(s.charAt(i));
            if (c == 'O') {
                c = '0';
            } else if (c == 'I' || c == 'L') {
                c = '1';
            }
            if (c >= '0' && c <= '9') {
                hasDigit = true;
                sb.append(c);
            } else if (c >= 'A' && c <= 'Z' && c != 'U') {
                sb.append(c);
            } else {
                return null;
            }
        }
        if (!hasSeparator && !hasDigit) {
            return null;
        }
        return sb.toString();
    }

    private static final class HttpResult {
        final int status;
        final String body;

        HttpResult(int status, String body) {
            this.status = status;
            this.body = body;
        }
    }

    private static HttpResult httpGet(URL url) throws Exception {
        HttpURLConnection conn = (HttpURLConnection) url.openConnection();
        conn.setConnectTimeout(5000);
        conn.setReadTimeout(5000);
        conn.setRequestMethod("GET");
        conn.setRequestProperty("Accept", "application/json");
        try {
            int status = conn.getResponseCode();
            StringBuilder sb = new StringBuilder();
            if (status >= 200 && status < 300) {
                try (BufferedReader reader = new BufferedReader(
                        new InputStreamReader(conn.getInputStream(), StandardCharsets.UTF_8))) {
                    String line;
                    while ((line = reader.readLine()) != null) {
                        sb.append(line);
                    }
                }
            }
            return new HttpResult(status, sb.toString());
        } finally {
            conn.disconnect();
        }
    }
}
