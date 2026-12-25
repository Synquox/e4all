package link.e4all.p2p;

import java.net.Inet4Address;
import java.net.Inet6Address;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.util.Objects;

public final class DirectCandidate implements Comparable<DirectCandidate> {
    public enum CandidateType {
        LAN(100),
        IPV6_GLOBAL(90),
        IPV4_PUBLIC(80),
        IPV4_PCP(75),
        IPV4_NAT_PMP(72),
        IPV4_UPNP(70),
        IPV4_STUN(65),
        IROH_TICKET(50);

        public final int priority;

        CandidateType(int priority) {
            this.priority = priority;
        }
    }

    private final CandidateType type;
    private final String host;
    private final int port;
    private final String ticket;
    private final String interfaceName;
    private final long createdAtMs;

    private DirectCandidate(CandidateType type, String host, int port, String ticket, String interfaceName, long createdAtMs) {
        this.type = Objects.requireNonNull(type, "type");
        this.host = host;
        this.port = port;
        this.ticket = ticket;
        this.interfaceName = interfaceName;
        this.createdAtMs = createdAtMs;
    }

    public static DirectCandidate address(CandidateType type, InetAddress addr, int port, String interfaceName) {
        if (addr == null || port <= 0 || port > 65535) {
            throw new IllegalArgumentException("Invalid direct candidate address/port: " + addr + ":" + port);
        }
        String host = normalizeHostAddress(addr);
        return new DirectCandidate(type, host, port, null, interfaceName, System.currentTimeMillis());
    }

    public static DirectCandidate address(CandidateType type, String host, int port, long createdAtMs) {
        if (host == null || host.trim().isEmpty() || port <= 0 || port > 65535) {
            throw new IllegalArgumentException("Invalid direct candidate host/port: " + host + ":" + port);
        }
        String cleanHost = stripZoneId(stripBrackets(host.trim()));
        return new DirectCandidate(type, cleanHost, port, null, null, createdAtMs);
    }

    public static DirectCandidate irohTicket(String rawTicket, long createdAtMs) {
        if (rawTicket == null || rawTicket.trim().isEmpty()) {
            throw new IllegalArgumentException("Ticket must not be blank");
        }
        String clean = rawTicket.trim();
        if (clean.startsWith("v1_")) {
            clean = clean.substring(3);
        }
        return new DirectCandidate(CandidateType.IROH_TICKET, null, 0, clean, null, createdAtMs);
    }

    public CandidateType type() {
        return type;
    }

    public String host() {
        return host;
    }

    public int port() {
        return port;
    }

    public String ticket() {
        return ticket;
    }

    public String interfaceName() {
        return interfaceName;
    }

    public long createdAtMs() {
        return createdAtMs;
    }

    public boolean isTicket() {
        return type == CandidateType.IROH_TICKET;
    }

    public boolean isIpv6() {
        return host != null && host.indexOf(':') >= 0;
    }

    public boolean isIpv4() {
        return host != null && host.indexOf(':') < 0;
    }

    public boolean isStale(long nowMs, long maxAgeMs) {
        return maxAgeMs > 0 && createdAtMs > 0 && (nowMs - createdAtMs) > maxAgeMs;
    }

    public InetSocketAddress toSocketAddress() {
        if (host == null || port <= 0) {
            return null;
        }
        return new InetSocketAddress(host, port);
    }

    public String formatCompact() {
        if (isTicket()) {
            return "ticket:" + ticket.substring(0, Math.min(12, ticket.length())) + "...";
        }
        String addr = isIpv6() ? "[" + host + "]:" + port : host + ":" + port;
        return type.name() + "@" + addr;
    }

    @Override
    public int compareTo(DirectCandidate other) {
        int byPriority = Integer.compare(other.type.priority, this.type.priority);
        if (byPriority != 0) {
            return byPriority;
        }
        return Long.compare(other.createdAtMs, this.createdAtMs);
    }

    @Override
    public boolean equals(Object o) {
        if (this == o) return true;
        if (!(o instanceof DirectCandidate)) return false;
        DirectCandidate that = (DirectCandidate) o;
        return port == that.port
                && type == that.type
                && Objects.equals(host, that.host)
                && Objects.equals(ticket, that.ticket);
    }

    @Override
    public int hashCode() {
        return Objects.hash(type, host, port, ticket);
    }

    @Override
    public String toString() {
        return formatCompact();
    }

    public static String normalizeHostAddress(InetAddress addr) {
        return stripZoneId(addr.getHostAddress());
    }

    public static String stripZoneId(String host) {
        if (host == null) return "";
        int pct = host.indexOf('%');
        return pct >= 0 ? host.substring(0, pct) : host;
    }

    public static String stripBrackets(String host) {
        if (host == null) return "";
        if (host.startsWith("[") && host.endsWith("]") && host.length() > 2) {
            return host.substring(1, host.length() - 1);
        }
        return host;
    }

    public static boolean isGlobalIpv6(InetAddress addr) {
        if (!(addr instanceof Inet6Address)) {
            return false;
        }
        Inet6Address v6 = (Inet6Address) addr;
        return !v6.isLoopbackAddress()
                && !v6.isLinkLocalAddress()
                && !v6.isMulticastAddress()
                && !v6.isSiteLocalAddress()
                && !v6.isAnyLocalAddress()
                && !isUniqueLocalIpv6(v6)
                && !isIpv4CompatibleOrMapped(v6);
    }

    public static boolean isUniqueLocalIpv6(Inet6Address addr) {
        byte[] b = addr.getAddress();
        return b.length == 16 && (b[0] & 0xfe) == 0xfc;
    }

    private static boolean isIpv4CompatibleOrMapped(Inet6Address addr) {
        byte[] b = addr.getAddress();
        if (b.length != 16) return false;
        for (int i = 0; i < 10; i++) {
            if (b[i] != 0) return false;
        }
        return (b[10] == 0 && b[11] == 0) || ((b[10] & 0xff) == 0xff && (b[11] & 0xff) == 0xff);
    }

    public static boolean isPublicIpv4(InetAddress addr) {
        if (!(addr instanceof Inet4Address)) {
            return false;
        }
        Inet4Address v4 = (Inet4Address) addr;
        return !v4.isLoopbackAddress()
                && !v4.isLinkLocalAddress()
                && !v4.isMulticastAddress()
                && !v4.isSiteLocalAddress()
                && !v4.isAnyLocalAddress()
                && !isCgnatIpv4(v4.getAddress())
                && !isBenchmarkOrReservedIpv4(v4.getAddress());
    }

    public static boolean isCgnatIpv4(byte[] b) {
        if (b == null || b.length != 4) return false;
        int first = b[0] & 0xff;
        int second = b[1] & 0xff;
        return first == 100 && second >= 64 && second <= 127;
    }

    private static boolean isBenchmarkOrReservedIpv4(byte[] b) {
        if (b == null || b.length != 4) return false;
        int first = b[0] & 0xff;
        int second = b[1] & 0xff;
        return first == 0 || (first == 198 && (second == 18 || second == 19)) || first >= 240;
    }
}
