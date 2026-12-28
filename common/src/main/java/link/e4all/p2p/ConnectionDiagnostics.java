package link.e4all.p2p;

import java.nio.channels.ClosedChannelException;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

public final class ConnectionDiagnostics {
    private static final long CONTEXT_TTL_MS = 120_000L;
    private static final Map<String, PeerDiagnosticContext> PENDING_BY_TICKET = new ConcurrentHashMap<>();

    private ConnectionDiagnostics() {}

    public enum Reason {
        STALE_CODE,
        NO_ADDRESS,
        IPV6_IPV4_MISMATCH,
        CGNAT_BOTH,
        CGNAT_HOST,
        CGNAT_GUEST,
        SYMMETRIC_NAT,
        SWAP_HOST_RECOMMENDED,
        NO_PUBLIC_ADDRESS,
        CONNECTION_REFUSED,
        FIREWALL_BLOCKED,
        NETWORK_UNREACHABLE,
        CLOSED_EARLY,
        TIMEOUT,
        UNKNOWN_DIRECT_FAILURE
    }

    public record Diagnosis(Reason reason, String message, boolean suggestSwapHost) {}

    public record PeerDiagnosticContext(
            List<DirectCandidate> hostCandidates,
            boolean guestSymmetricNat,
            long createdAtMs
    ) {
        public PeerDiagnosticContext {
            hostCandidates = hostCandidates == null ? List.of() : List.copyOf(hostCandidates);
        }

        public boolean isExpired(long nowMs) {
            return createdAtMs > 0L && (nowMs - createdAtMs) > CONTEXT_TTL_MS;
        }
    }

    public static void recordHostCandidates(String ticket, List<DirectCandidate> hostCandidates) {
        if (ticket == null || ticket.isBlank() || hostCandidates == null || hostCandidates.isEmpty()) {
            return;
        }
        String key = normalizeTicketKey(ticket);
        PeerDiagnosticContext existing = PENDING_BY_TICKET.get(key);
        long now = System.currentTimeMillis();
        if (existing != null && !existing.isExpired(now)) {
            java.util.LinkedHashSet<DirectCandidate> merged = new java.util.LinkedHashSet<>(existing.hostCandidates());
            merged.addAll(hostCandidates);
            PENDING_BY_TICKET.put(key, new PeerDiagnosticContext(List.copyOf(merged), existing.guestSymmetricNat(), now));
        } else {
            PENDING_BY_TICKET.put(key, new PeerDiagnosticContext(hostCandidates, false, now));
        }
        pruneExpired(now);
    }

    public static void recordGuestSymmetricNat(String ticket, boolean symmetric) {
        if (!symmetric || ticket == null || ticket.isBlank()) {
            return;
        }
        String key = normalizeTicketKey(ticket);
        long now = System.currentTimeMillis();
        PeerDiagnosticContext existing = PENDING_BY_TICKET.get(key);
        List<DirectCandidate> candidates = (existing != null && !existing.isExpired(now))
                ? existing.hostCandidates()
                : List.of();
        PENDING_BY_TICKET.put(key, new PeerDiagnosticContext(candidates, true, now));
        pruneExpired(now);
    }

    public static PeerDiagnosticContext getContext(String ticket) {
        if (ticket == null || ticket.isBlank()) {
            return null;
        }
        PeerDiagnosticContext ctx = PENDING_BY_TICKET.get(normalizeTicketKey(ticket));
        if (ctx == null || ctx.isExpired(System.currentTimeMillis())) {
            return null;
        }
        return ctx;
    }

    public static void clearContext(String ticket) {
        if (ticket == null || ticket.isBlank()) {
            return;
        }
        PENDING_BY_TICKET.remove(normalizeTicketKey(ticket));
    }

    public static Diagnosis diagnoseForTicket(String ticket, Throwable cause, boolean timedOut) {
        PeerDiagnosticContext ctx = getContext(ticket);
        List<DirectCandidate> hostCandidates = ctx != null ? ctx.hostCandidates() : List.of();
        boolean guestSymmetric = ctx != null && ctx.guestSymmetricNat();
        DirectAddressDiscovery.Report guestReport = safeDiscoverLocal();
        return diagnose(guestReport, hostCandidates, guestSymmetric, cause, timedOut, List.of());
    }

    public static Diagnosis diagnoseForCandidates(
            List<DirectCandidate> hostCandidates,
            boolean timedOut,
            List<String> attemptErrors
    ) {
        DirectAddressDiscovery.Report guestReport = safeDiscoverLocal();
        return diagnose(guestReport, hostCandidates, false, null, timedOut, attemptErrors);
    }

    public static Diagnosis diagnose(
            DirectAddressDiscovery.Report guestReport,
            List<DirectCandidate> hostCandidates,
            boolean guestSymmetricNat,
            Throwable cause,
            boolean timedOut,
            List<String> attemptErrors
    ) {
        String errorText = buildErrorText(cause, attemptErrors);

        if (containsAny(errorText, "stale", "expired")) {
            return new Diagnosis(
                    Reason.STALE_CODE,
                    tr("text.e4all_minecraft.direct.diag.staleCode",
                            "This invite code is too old or expired. Try joining again first. If it still fails, ask the host to send a new code."),
                    false);
        }
        if (containsAny(errorText, "couldn't find an address", "no direct candidates")) {
            return new Diagnosis(
                    Reason.NO_ADDRESS,
                    tr("text.e4all_minecraft.direct.diag.noAddress",
                            "Couldn't find the host's address. Try joining again first. If it still fails, ask the host to send a new invite code."),
                    false);
        }

        boolean guestKnown = guestReport != null;
        boolean guestHasGlobalIpv6 = guestKnown && guestReport.hasGlobalIpv6();
        boolean guestHasPublicIpv4 = guestKnown && guestReport.hasPublicIpv4();
        boolean guestHasLanIpv4 = guestKnown && guestReport.hasLanIpv4();
        boolean guestRawCgnat = guestKnown && guestReport.likelyCgnat();
        boolean guestRoutable = guestHasGlobalIpv6 || guestHasPublicIpv4;
        // ignore 100.64.x.x if we already have real public v4 or global v6 (tailscale/vpn)
        boolean guestLikelyCgnat = guestRawCgnat && !guestRoutable;
        boolean guestIpv6Only = guestHasGlobalIpv6 && !guestHasPublicIpv4 && !guestHasLanIpv4 && !guestLikelyCgnat;

        boolean hostHasGlobalIpv6 = false;
        boolean hostHasPublicOrMappedIpv4 = false;
        boolean hostHasStunIpv4 = false;
        boolean hostHasLanIpv4 = false;
        boolean hostRawCgnat = false;
        int hostIpCount = 0;

        if (hostCandidates != null) {
            for (DirectCandidate c : hostCandidates) {
                if (c == null || c.isTicket()) {
                    continue;
                }
                hostIpCount++;
                if (c.isIpv6()) {
                    if (c.type() == DirectCandidate.CandidateType.IPV6_GLOBAL) {
                        hostHasGlobalIpv6 = true;
                    }
                } else if (c.isIpv4()) {
                    boolean isCgnat = isCgnatLiteral(c.host());
                    if (isCgnat) {
                        hostRawCgnat = true;
                    }
                    switch (c.type()) {
                        case IPV4_PUBLIC, IPV4_PCP, IPV4_NAT_PMP, IPV4_UPNP -> {
                            if (!isCgnat) {
                                hostHasPublicOrMappedIpv4 = true;
                            }
                        }
                        // A STUN mapping in the CGNAT range is still behind a shared address and
                        // must not make the host look publicly reachable.
                        case IPV4_STUN -> hostHasStunIpv4 = !isCgnat;
                        case LAN -> hostHasLanIpv4 = true;
                        default -> {}
                    }
                }
            }
        }
        boolean hasHostIpCandidates = hostIpCount > 0;
        boolean hostHasInternetIpv4 = hostHasPublicOrMappedIpv4 || hostHasStunIpv4;
        // A public STUN reflexive address can be reachable through hole punching even when
        // the host has no public interface address. Treat it as a possible direct route.
        boolean hostRoutable = hostHasGlobalIpv6 || hostHasPublicOrMappedIpv4 || hostHasStunIpv4;
        boolean hostLikelyCgnat = hostRawCgnat && !hostRoutable;
        boolean hostIpv6Only = hostHasGlobalIpv6 && !hostHasInternetIpv4;
        boolean hostIpv4Only = !hostHasGlobalIpv6 && hostHasInternetIpv4;

        if (hasHostIpCandidates && guestKnown) {
            if (hostIpv6Only && !guestHasGlobalIpv6) {
                String msg = guestHasPublicIpv4
                        ? tr("text.e4all_minecraft.direct.diag.ipv6HostSwap",
                                "Your internet and the host's internet aren't compatible (the host only has a public IPv6 address, and you only have IPv4).\nTry joining again first. If it still fails, try hosting the world yourself and having your friend join you instead.")
                        : tr("text.e4all_minecraft.direct.diag.ipv6Host",
                                "Your internet and the host's internet aren't compatible (the host only has a public IPv6 address, and you only have IPv4).\nTry joining again first. If it still fails, try switching to another Wi-Fi/network, turning off any VPN, or having your friend host on a different network.");
                return new Diagnosis(Reason.IPV6_IPV4_MISMATCH, msg, true);
            }
            if (hostIpv4Only && guestIpv6Only) {
                return new Diagnosis(
                        Reason.IPV6_IPV4_MISMATCH,
                        tr("text.e4all_minecraft.direct.diag.ipv6Guest",
                                "Your internet and the host's internet aren't compatible (you are on IPv6 only, and the host only has IPv4).\nTry joining again first. If it still fails, try hosting the world yourself and having your friend join you, or switch to a different Wi-Fi/network."),
                        true);
            }
        }
        if (containsAny(errorText, "address family not supported", "eafnosupport", "protocol not supported")) {
            return new Diagnosis(
                    Reason.IPV6_IPV4_MISMATCH,
                    tr("text.e4all_minecraft.direct.diag.familyMismatch",
                            "Your internet and the host's internet aren't compatible (IPv4 vs IPv6).\nTry joining again first. If it still fails, try having the other person host, or switch to a different Wi-Fi/network."),
                    true);
        }

        if (hostLikelyCgnat && guestLikelyCgnat) {
            return new Diagnosis(
                    Reason.CGNAT_BOTH,
                    tr("text.e4all_minecraft.direct.diag.cgnatBoth",
                            "Both you and the host share a restricted internet address (CGNAT), so your devices can't connect directly.\nTry joining again first. If it still fails, try switching off mobile data/hotspot or trying a different Wi-Fi/network."),
                    false);
        }
        if (hostLikelyCgnat) {
            String msg = guestRoutable
                    ? tr("text.e4all_minecraft.direct.diag.cgnatHostSwap",
                            "The host's internet blocks incoming connections (shared internet address / CGNAT).\nTry joining again first. If it still fails, try hosting the world yourself and having your friend join you.")
                    : tr("text.e4all_minecraft.direct.diag.cgnatHost",
                            "The host's internet blocks incoming connections (shared internet address / CGNAT).\nTry joining again first. If it still fails, try having a friend on a home Wi-Fi network host, or ask the host to switch off mobile data/hotspot.");
            return new Diagnosis(Reason.CGNAT_HOST, msg, true);
        }
        if (guestLikelyCgnat && (timedOut || !hasHostIpCandidates || !hostRoutable || containsAny(errorText, "timed out", "timeout", "unreachable"))) {
            String msg = hostRoutable
                    ? tr("text.e4all_minecraft.direct.diag.cgnatGuest",
                            "Your internet uses a shared address (CGNAT) that can block direct connections.\nTry joining again first. If it still fails, switch off mobile data/hotspot, turn off any VPN, or try a different Wi-Fi/network.")
                    : tr("text.e4all_minecraft.direct.diag.cgnatGuestSwap",
                            "Your internet uses a shared address (CGNAT) that can block direct connections.\nTry joining again first. If it still fails, try switching off mobile data/hotspot, turning off any VPN, or having a friend on home Wi-Fi host.");
            return new Diagnosis(Reason.CGNAT_GUEST, msg, false);
        }

        if (guestSymmetricNat) {
            String msg = hostRoutable
                    ? tr("text.e4all_minecraft.direct.diag.symmetricNat",
                            "Your router is blocking the direct connection (strict NAT).\nTry joining again first. If it still fails, try turning off any VPN or switching to another Wi-Fi/network.")
                    : tr("text.e4all_minecraft.direct.diag.symmetricNatSwap",
                            "Your router is blocking the direct connection (strict NAT).\nTry joining again first. If it still fails, try having the other person host, turning off any VPN, or switching to another Wi-Fi/network.");
            return new Diagnosis(Reason.SYMMETRIC_NAT, msg, !hostRoutable);
        }

        if (hasHostIpCandidates && guestKnown && !hostRoutable && guestRoutable) {
            return new Diagnosis(
                    Reason.SWAP_HOST_RECOMMENDED,
                    tr("text.e4all_minecraft.direct.diag.swapHost",
                            "The host's network blocks incoming connections, while yours is open to them.\nTry joining again first. If it still fails, try hosting the world yourself and having the host join you instead."),
                    true);
        }

        // only blame NO_PUBLIC_ADDRESS when host only has LAN addresses
        if (hasHostIpCandidates && guestKnown && !hostRoutable && !hostHasStunIpv4 && !guestRoutable && hostHasLanIpv4) {
            return new Diagnosis(
                    Reason.NO_PUBLIC_ADDRESS,
                    tr("text.e4all_minecraft.direct.diag.noPublicAddress",
                            "Both your network and the host's network are blocking direct connections.\nTry joining again first. If it still fails, try switching off mobile data/hotspot, turning off any VPN, or having someone on another Wi-Fi network host."),
                    false);
        }

        if (containsAny(errorText, "connection refused", "econnrefused")) {
            return new Diagnosis(
                    Reason.CONNECTION_REFUSED,
                    tr("text.e4all_minecraft.direct.diag.refused",
                            "The host didn't accept the connection. Try joining again first. If it still fails, make sure their world is still open to LAN and ask for a new invite code."),
                    false);
        }
        if (containsAny(errorText, "permission denied", "eacces", "firewall")) {
            return new Diagnosis(
                    Reason.FIREWALL_BLOCKED,
                            tr("text.e4all_minecraft.direct.diag.firewall",
                                    "A firewall or antivirus app is blocking the connection. Try joining again first. If it still fails, allow Minecraft/Java through your firewall or turn off any VPN."),
                    false);
        }
        if (containsAny(errorText, "network is unreachable", "host is unreachable", "no route to host", "enetunreach", "ehostunreach")) {
            return new Diagnosis(
                    Reason.NETWORK_UNREACHABLE,
                    tr("text.e4all_minecraft.direct.diag.unreachable",
                            "Couldn't find a path to the host's network. Try joining again first. If it still fails, check your internet, turn off any VPN, or try having the other person host."),
                    true);
        }
        if (cause instanceof ClosedChannelException || containsAny(errorText, "closed before joining", "channel closed")) {
            return new Diagnosis(
                    Reason.CLOSED_EARLY,
                    tr("text.e4all_minecraft.direct.diag.closedEarly",
                            "The connection closed before you could join. Try joining again first. If it still fails, ask the host for a new invite code, or try having the other person host."),
                    true);
        }

        if (timedOut || containsAny(errorText, "timed out", "timeout")) {
            return new Diagnosis(
                    Reason.TIMEOUT,
                    tr("text.e4all_minecraft.direct.diag.timeout",
                            "The host didn't respond in time.\nTry joining again first. If it still fails, make sure their world is still open, turn off any VPN, or try having the other person host."),
                    true);
        }
        return new Diagnosis(
                Reason.UNKNOWN_DIRECT_FAILURE,
                tr("text.e4all_minecraft.direct.diag.unknown",
                        "Couldn't connect directly. Try joining again first. If it still fails, make sure the host's world is still open, turn off any VPN, or try having the other person host."),
                true);
    }

    static boolean isCgnatLiteral(String host) {
        if (host == null || host.isBlank() || host.contains(":")) {
            return false;
        }
        String[] parts = host.trim().split("\\.");
        if (parts.length != 4) {
            return false;
        }
        byte[] bytes = new byte[4];
        try {
            for (int i = 0; i < 4; i++) {
                int v = Integer.parseInt(parts[i]);
                if (v < 0 || v > 255) return false;
                bytes[i] = (byte) v;
            }
            return DirectCandidate.isCgnatIpv4(bytes);
        } catch (NumberFormatException ignored) {
            return false;
        }
    }

    private static DirectAddressDiscovery.Report safeDiscoverLocal() {
        try {
            return DirectAddressDiscovery.discover(0);
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static String normalizeTicketKey(String ticket) {
        String s = ticket.trim();
        if (s.startsWith(ConnectionCode.PREFIX_V1)) {
            s = s.substring(ConnectionCode.PREFIX_V1.length());
        }
        int hash = s.indexOf('#');
        if (hash >= 0) {
            s = s.substring(0, hash);
        }
        return s;
    }

    private static void pruneExpired(long nowMs) {
        if (PENDING_BY_TICKET.size() <= 32) {
            return;
        }
        PENDING_BY_TICKET.entrySet().removeIf(e -> e.getValue().isExpired(nowMs));
    }

    private static String buildErrorText(Throwable cause, List<String> attemptErrors) {
        StringBuilder sb = new StringBuilder();
        Throwable curr = cause;
        int depth = 0;
        while (curr != null && depth < 8) {
            if (curr.getMessage() != null && !curr.getMessage().isBlank()) {
                sb.append(curr.getMessage()).append(' ');
            }
            curr = curr.getCause();
            depth++;
        }
        if (attemptErrors != null) {
            for (String err : attemptErrors) {
                if (err != null && !err.isBlank()) {
                    sb.append(err).append(' ');
                }
            }
        }
        return sb.toString().toLowerCase(Locale.ROOT);
    }

    private static String tr(String key, String fallback) {
        try {
            return link.e4all.Mirror.translatedStringOrDefault(key, fallback);
        } catch (Throwable ignored) {
            return fallback;
        }
    }

    private static boolean containsAny(String haystack, String... needles) {
        if (haystack == null || haystack.isEmpty()) {
            return false;
        }
        for (String n : needles) {
            if (haystack.contains(n)) {
                return true;
            }
        }
        return false;
    }
}
