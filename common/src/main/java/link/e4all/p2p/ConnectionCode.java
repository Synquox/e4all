package link.e4all.p2p;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Collections;
import java.util.List;
import java.util.Locale;

public final class ConnectionCode {
    public static final String PREFIX_V1 = "v1_";
    public static final long DEFAULT_MAX_AGE_MS = 6L * 60L * 60L * 1000L; // 6h
    private static final String SHORT_CODE_ALPHABET = "0123456789ABCDEFGHJKMNPQRSTVWXYZ";
    private static final java.security.SecureRandom SHORT_CODE_RNG = new java.security.SecureRandom();

    private ConnectionCode() {}

    public static String generateShortCode() {
        byte[] bytes = new byte[8];
        SHORT_CODE_RNG.nextBytes(bytes);
        StringBuilder sb = new StringBuilder(9);
        for (int i = 0; i < bytes.length; i++) {
            if (i == 4) sb.append('-');
            sb.append(SHORT_CODE_ALPHABET.charAt(bytes[i] & 31));
        }
        return sb.toString();
    }

    public static String generateDeleteToken() {
        byte[] bytes = new byte[24];
        SHORT_CODE_RNG.nextBytes(bytes);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
    }

    public static String generateRequestId() {
        byte[] bytes = new byte[16];
        SHORT_CODE_RNG.nextBytes(bytes);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
    }

    public enum Kind {
        LONG_DIRECT,
        SHORT_INVITE,
        INVALID
    }

    public record Parsed(
            Kind kind,
            String rawInput,
            String irohTicket,
            String shortCode,
            List<DirectCandidate> candidates,
            long createdAtMs,
            String errorMessage,
            boolean passwordRequired,
            String sessionId
    ) {
        public Parsed(
                Kind kind,
                String rawInput,
                String irohTicket,
                String shortCode,
                List<DirectCandidate> candidates,
                long createdAtMs,
                String errorMessage
        ) {
            this(kind, rawInput, irohTicket, shortCode, candidates, createdAtMs, errorMessage, false, null);
        }

        public Parsed(
                Kind kind,
                String rawInput,
                String irohTicket,
                String shortCode,
                List<DirectCandidate> candidates,
                long createdAtMs,
                String errorMessage,
                boolean passwordRequired
        ) {
            this(kind, rawInput, irohTicket, shortCode, candidates, createdAtMs, errorMessage, passwordRequired, null);
        }

        public boolean isValid() {
            return kind != Kind.INVALID && errorMessage == null;
        }

        public boolean isStale(long nowMs, long maxAgeMs) {
            return createdAtMs > 0 && maxAgeMs > 0 && (nowMs - createdAtMs) > maxAgeMs;
        }

        public boolean hasDirectIpCandidates() {
            for (DirectCandidate c : candidates) {
                if (!c.isTicket()) return true;
            }
            return false;
        }

        public boolean hasGlobalIpv6() {
            return DirectAddressDiscovery.containsGlobalIpv6(candidates);
        }
    }

    public static String encodeLongCode(String rawIrohTicket, List<DirectCandidate> directCandidates, long createdAtMs) {
        return encodeLongCode(rawIrohTicket, directCandidates, createdAtMs, false);
    }

    public static String encodeLongCode(
            String rawIrohTicket,
            List<DirectCandidate> directCandidates,
            long createdAtMs,
            boolean passwordRequired
    ) {
        return encodeLongCode(rawIrohTicket, directCandidates, createdAtMs, passwordRequired, null);
    }

    public static String encodeLongCode(
            String rawIrohTicket,
            List<DirectCandidate> directCandidates,
            long createdAtMs,
            boolean passwordRequired,
            String sessionId
    ) {
        if (rawIrohTicket == null || rawIrohTicket.isBlank()) {
            throw new IllegalArgumentException("iroh ticket must not be blank");
        }
        String ticket = rawIrohTicket.trim();
        if (ticket.startsWith(PREFIX_V1)) {
            ticket = ticket.substring(PREFIX_V1.length());
        }
        int hash = ticket.indexOf('#');
        if (hash >= 0) {
            ticket = ticket.substring(0, hash);
        }
        String cleanSessionId = sanitizeSessionId(sessionId);
        boolean hasCandidates = directCandidates != null && !directCandidates.isEmpty();
        if (!hasCandidates && !passwordRequired && cleanSessionId == null) {
            return PREFIX_V1 + ticket;
        }
        StringBuilder meta = new StringBuilder();
        meta.append("t=").append(createdAtMs > 0 ? createdAtMs : System.currentTimeMillis());
        if (passwordRequired) {
            meta.append(";p=1");
        }
        if (cleanSessionId != null) {
            meta.append(";s=").append(cleanSessionId);
        }
        if (hasCandidates) {
            for (DirectCandidate c : directCandidates) {
                if (c.isTicket()) continue;
                meta.append(";c=").append(c.type().name()).append('|').append(c.host()).append('|').append(c.port());
            }
        }
        String encoded = Base64.getUrlEncoder().withoutPadding()
                .encodeToString(meta.toString().getBytes(StandardCharsets.UTF_8));
        return PREFIX_V1 + ticket + "#" + encoded;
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

    public static Parsed parse(String input) {
        return parse(input, System.currentTimeMillis(), DEFAULT_MAX_AGE_MS);
    }

    public static Parsed parse(String input, long nowMs, long maxAgeMs) {
        if (input == null || input.isBlank()) {
            return new Parsed(Kind.INVALID, "", null, null, List.of(), 0L,
                    "Connection code is empty.");
        }
        String trimmed = input.trim();
        String lower = trimmed.toLowerCase(Locale.ROOT);
        if (lower.endsWith(".e4all")) {
            trimmed = trimmed.substring(0, trimmed.length() - 6);
        }

        if (trimmed.startsWith(PREFIX_V1)) {
            String body = trimmed.substring(PREFIX_V1.length()).trim();
            if (body.isEmpty()) {
                return new Parsed(Kind.INVALID, input, null, null, List.of(), 0L,
                        "That code looks incomplete.");
            }
            String ticket = body;
            String metaPart = null;
            int hashIdx = body.indexOf('#');
            if (hashIdx >= 0) {
                ticket = body.substring(0, hashIdx).trim();
                metaPart = body.substring(hashIdx + 1).trim();
            }
            if (ticket.isEmpty()) {
                return new Parsed(Kind.INVALID, input, null, null, List.of(), 0L,
                        "That code looks incomplete.");
            }
            List<DirectCandidate> candidates = new ArrayList<>();
            long createdAtMs = 0L;
            boolean passwordRequired = false;
            String sessionId = null;
            if (metaPart != null && !metaPart.isEmpty()) {
                try {
                    String decoded = new String(Base64.getUrlDecoder().decode(metaPart), StandardCharsets.UTF_8);
                    String[] parts = decoded.split(";");
                    for (String part : parts) {
                        if (part.startsWith("t=")) {
                            createdAtMs = Long.parseLong(part.substring(2));
                        } else if (part.equals("p=1")) {
                            passwordRequired = true;
                        } else if (part.startsWith("s=")) {
                            sessionId = sanitizeSessionId(part.substring(2));
                        } else if (part.startsWith("c=")) {
                            String[] fields = part.substring(2).split("\\|", 3);
                            if (fields.length == 3) {
                                DirectCandidate.CandidateType type = DirectCandidate.CandidateType.valueOf(fields[0]);
                                String host = fields[1];
                                int port = Integer.parseInt(fields[2]);
                                candidates.add(DirectCandidate.address(type, host, port, createdAtMs));
                            }
                        }
                    }
                } catch (Throwable ignored) {
                    return new Parsed(Kind.INVALID, input, ticket, null, List.of(), 0L,
                            "That code looks invalid.");
                }
            }
            candidates.add(DirectCandidate.irohTicket(ticket, createdAtMs > 0 ? createdAtMs : nowMs));
            Collections.sort(candidates);
            if (createdAtMs > 0 && maxAgeMs > 0 && (nowMs - createdAtMs) > maxAgeMs) {
                return new Parsed(Kind.LONG_DIRECT, input, ticket, null,
                        Collections.unmodifiableList(candidates), createdAtMs,
                        "Long connection code appears stale (older than " + (maxAgeMs / 60_000L)
                                + " minutes). Ask the host for a fresh share code.", passwordRequired, sessionId);
            }
            return new Parsed(Kind.LONG_DIRECT, input, ticket, null,
                    Collections.unmodifiableList(candidates), createdAtMs, null, passwordRequired, sessionId);
        }

        String shortCode = normalizeShortCode(trimmed);
        if (shortCode != null) {
            return new Parsed(Kind.SHORT_INVITE, input, null, shortCode, List.of(), 0L, null);
        }

        return new Parsed(Kind.INVALID, input, null, null, List.of(), 0L,
                "Invalid code. Check the code and try again.");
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
}
