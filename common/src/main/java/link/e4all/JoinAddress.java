package link.e4all;

/** Parsed relay address; the port may be absent. */
public record JoinAddress(String host, int port) {
    public static final int DEFAULT_PORT = 25565;
    public static final int NO_PORT = -1;

    public JoinAddress {
        host = host == null ? "" : host.trim();
        if (host.isEmpty()) {
            throw new IllegalArgumentException("host must not be empty");
        }
        if (port < NO_PORT || port > 65535) {
            throw new IllegalArgumentException("port out of range: " + port);
        }
    }

    public static JoinAddress parse(String raw) {
        if (raw == null) {
            throw new IllegalArgumentException("address must not be null");
        }
        String value = raw.trim();
        if (value.isEmpty()) {
            throw new IllegalArgumentException("address must not be empty");
        }

        if (value.charAt(0) == '[') {
            int close = value.indexOf(']');
            if (close < 0) {
                throw new IllegalArgumentException("unclosed IPv6 literal: " + raw);
            }
            String host = value.substring(1, close);
            String rest = value.substring(close + 1);
            if (rest.isEmpty()) {
                return new JoinAddress(host, NO_PORT);
            }
            if (rest.charAt(0) != ':') {
                throw new IllegalArgumentException("unexpected address suffix: " + raw);
            }
            return new JoinAddress(host, parsePort(rest.substring(1), raw));
        }

        int firstColon = value.indexOf(':');
        int lastColon = value.lastIndexOf(':');
        if (firstColon < 0) {
            return new JoinAddress(value, NO_PORT);
        }
        // A bare IPv6 literal has more than one colon and no port separator.
        if (firstColon != lastColon) {
            return new JoinAddress(value, NO_PORT);
        }
        String host = value.substring(0, lastColon);
        if (host.isEmpty()) {
            throw new IllegalArgumentException("missing host: " + raw);
        }
        return new JoinAddress(host, parsePort(value.substring(lastColon + 1), raw));
    }

    public boolean hasPort() {
        return port != NO_PORT;
    }

    public int portOr(int fallback) {
        return hasPort() ? port : fallback;
    }

    private static int parsePort(String rawPort, String original) {
        String value = rawPort.trim();
        if (value.isEmpty()) {
            throw new IllegalArgumentException("missing port: " + original);
        }
        for (int i = 0; i < value.length(); i++) {
            if (!Character.isDigit(value.charAt(i))) {
                throw new IllegalArgumentException("invalid port in address: " + original);
            }
        }
        int parsed;
        try {
            parsed = Integer.parseInt(value);
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException("invalid port in address: " + original, e);
        }
        if (parsed < 1 || parsed > 65535) {
            throw new IllegalArgumentException("port out of range in address: " + original);
        }
        return parsed;
    }

    @Override
    public String toString() {
        String display = host.indexOf(':') >= 0 ? "[" + host + "]" : host;
        return hasPort() ? display + ":" + port : display;
    }
}
