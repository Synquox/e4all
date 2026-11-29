package link.e4all.dialtone;

import com.google.gson.Gson;
import com.google.gson.JsonObject;
import org.tinylog.Logger;
import org.tinylog.TaggedLogger;

import javax.naming.NamingEnumeration;
import javax.naming.directory.Attribute;
import javax.naming.directory.Attributes;
import javax.naming.directory.DirContext;
import javax.naming.directory.InitialDirContext;
import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.net.HttpURLConnection;
import java.net.URI;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.Hashtable;

public final class DialtoneTicketResolver {
    private static final TaggedLogger LOGGER = Logger.tag("e4all_legacy");
    private static final Gson GSON = new Gson();
    private static volatile DirContext dnsContext;
    private static volatile boolean dnsInitAttempted;

    private static final ThreadLocal<PendingTarget> PENDING_TARGET = new ThreadLocal<PendingTarget>();

    public static final class PendingTarget {
        public final String ticket;
        public final boolean hasRelayFallback;
        public final String rawHost;
        public final int port;

        public PendingTarget(String ticket, boolean hasRelayFallback, String rawHost, int port) {
            this.ticket = ticket;
            this.hasRelayFallback = hasRelayFallback;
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
        if (cleanHost.startsWith("v1_")) {
            return new PendingTarget(cleanHost.substring(3), false, cleanHost, port);
        }
        String normalizedCode = normalizeShortCode(cleanHost);
        if (normalizedCode != null) {
            DialtoneTicketCache.Lookup cached = DialtoneTicketCache.fresh(normalizedCode);
            if (cached != null) {
                return cached.hasTicket() ? new PendingTarget(cached.ticket, false, cleanHost, port) : null;
            }
            if (inviteCodeServiceUrl != null && !inviteCodeServiceUrl.trim().isEmpty()) {
                try {
                    String base = inviteCodeServiceUrl.trim().replaceAll("/+$", "");
                    URL resolveUrl = new URL(base + "/api/v1/codes/" + normalizedCode);
                    HttpResult response = httpGet(resolveUrl, true);
                    if (response.status == 200) {
                        JsonObject json = GSON.fromJson(response.body, JsonObject.class);
                        if (json != null && json.has("invite")) {
                            String ticket = json.get("invite").getAsString();
                            if (ticket != null) {
                                if (ticket.startsWith("v1_")) {
                                    ticket = ticket.substring(3);
                                }
                                DialtoneTicketCache.putTicket(normalizedCode, ticket);
                                return new PendingTarget(ticket, false, cleanHost, port);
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
            }
            return null;
        }

        if (port == 25565) {
            if (cleanHost.matches("^\\d{1,3}(\\.\\d{1,3}){3}$") || cleanHost.startsWith("[") || cleanHost.contains(":")) {
                return null;
            }
            DirContext ctx = getDnsContext();
            if (ctx == null) {
                return null;
            }
            try {
                Attributes attributes = ctx.getAttributes(cleanHost, new String[]{"TXT"});
                Attribute attribute = attributes.get("TXT");
                if (attribute != null) {
                    NamingEnumeration<?> attrs = attribute.getAll();
                    while (attrs.hasMore()) {
                        Object attr = attrs.next();
                        if (attr instanceof String) {
                            String str = (String) attr;
                            if (str.startsWith("e4mc-dialtone-resolver=")) {
                                String resolverAddr = str.substring(23);
                                if (!cleanHost.endsWith(resolverAddr)) {
                                    LOGGER.warn("Ignoring resolver addr {} as it's not a suffix of the target address", resolverAddr);
                                    continue;
                                }
                                DialtoneTicketCache.Lookup cached = DialtoneTicketCache.fresh(cleanHost);
                                if (cached != null) {
                                    return cached.hasTicket() ? new PendingTarget(cached.ticket, true, cleanHost, port) : null;
                                }
                                URI ticketUri = new URI("https", resolverAddr, "/.well-known/dialtone_ticket/" + cleanHost, null);
                                HttpResult response = httpGet(ticketUri.toURL(), false);
                                if (response.status == 200 && response.body.startsWith("v1_")) {
                                    String ticket = response.body.substring(3);
                                    DialtoneTicketCache.putTicket(cleanHost, ticket);
                                    return new PendingTarget(ticket, true, cleanHost, port);
                                } else if (response.status == 404) {
                                    DialtoneTicketCache.putNoTicket(cleanHost);
                                    LOGGER.debug("e4all: no Dialtone ticket for '{}' (HTTP 404), using the relay", cleanHost);
                                } else {
                                    LOGGER.warn("e4all: Unexpected ticket response for '{}': HTTP {} (expected 200 or 404)", cleanHost, response.status);
                                }
                            }
                        }
                    }
                }
            } catch (Throwable e) {
                LOGGER.warn("Could not check '{}' for a direct connection ticket", cleanHost, e);
            }
        }
        return null;
    }

    private static DirContext getDnsContext() {
        if (!dnsInitAttempted) {
            synchronized (DialtoneTicketResolver.class) {
                if (!dnsInitAttempted) {
                    dnsInitAttempted = true;
                    try {
                        Class.forName("com.sun.jndi.dns.DnsContextFactory");
                        Hashtable<String, String> env = new Hashtable<String, String>();
                        env.put("java.naming.factory.initial", "com.sun.jndi.dns.DnsContextFactory");
                        env.put("java.naming.provider.url", "dns:");
                        env.put("com.sun.jndi.dns.timeout.retries", "1");
                        env.put("com.sun.jndi.dns.timeout.initial", "2000");
                        dnsContext = new InitialDirContext(env);
                    } catch (Throwable e) {
                        LOGGER.warn("Failed to create Dialtone DNS context", e);
                    }
                }
            }
        }
        return dnsContext;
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

    private static HttpResult httpGet(URL url, boolean jsonAccept) throws Exception {
        HttpURLConnection conn = (HttpURLConnection) url.openConnection();
        conn.setConnectTimeout(5000);
        conn.setReadTimeout(5000);
        conn.setRequestMethod("GET");
        if (jsonAccept) {
            conn.setRequestProperty("Accept", "application/json");
        }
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
