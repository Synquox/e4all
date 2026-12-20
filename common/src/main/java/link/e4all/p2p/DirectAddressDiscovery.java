package link.e4all.p2p;

import java.net.Inet4Address;
import java.net.Inet6Address;
import java.net.InetAddress;
import java.net.NetworkInterface;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Enumeration;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

public final class DirectAddressDiscovery {
    private DirectAddressDiscovery() {}

    public record Report(
            List<DirectCandidate> candidates,
            boolean hasGlobalIpv6,
            boolean hasPublicIpv4,
            boolean hasLanIpv4,
            boolean likelyCgnat
    ) {
        public List<DirectCandidate> globalIpv6Candidates() {
            return candidates.stream()
                    .filter(c -> c.type() == DirectCandidate.CandidateType.IPV6_GLOBAL)
                    .toList();
        }

        public List<DirectCandidate> internetDirectCandidates() {
            return candidates.stream()
                    .filter(c -> c.type() != DirectCandidate.CandidateType.LAN)
                    .toList();
        }

        public String summary() {
            return String.format("globalIpv6=%s, publicIpv4=%s, lanIpv4=%s, likelyCgnat=%s, total=%d",
                    hasGlobalIpv6, hasPublicIpv4, hasLanIpv4, likelyCgnat, candidates.size());
        }
    }

    public static Report discover(int port) {
        int effectivePort = port > 0 && port <= 65535 ? port : 25565;
        Set<DirectCandidate> unique = new LinkedHashSet<>();
        boolean hasGlobalIpv6 = false;
        boolean hasPublicIpv4 = false;
        boolean hasLanIpv4 = false;
        boolean likelyCgnat = false;

        try {
            Enumeration<NetworkInterface> ifaces = NetworkInterface.getNetworkInterfaces();
            while (ifaces != null && ifaces.hasMoreElements()) {
                NetworkInterface iface = ifaces.nextElement();
                try {
                    if (!iface.isUp() || iface.isLoopback() || iface.isVirtual()) {
                        continue;
                    }
                } catch (Throwable ignored) {
                    continue;
                }
                String ifName = iface.getName();
                Enumeration<InetAddress> addrs = iface.getInetAddresses();
                while (addrs != null && addrs.hasMoreElements()) {
                    InetAddress addr = addrs.nextElement();
                    if (addr.isLoopbackAddress() || addr.isLinkLocalAddress() || addr.isMulticastAddress() || addr.isAnyLocalAddress()) {
                        continue;
                    }
                    if (addr instanceof Inet6Address v6) {
                        if (DirectCandidate.isGlobalIpv6(v6)) {
                            hasGlobalIpv6 = true;
                            unique.add(DirectCandidate.address(
                                    DirectCandidate.CandidateType.IPV6_GLOBAL, v6, effectivePort, ifName));
                        } else if (DirectCandidate.isUniqueLocalIpv6(v6)) {
                            unique.add(DirectCandidate.address(
                                    DirectCandidate.CandidateType.LAN, v6, effectivePort, ifName));
                        }
                    } else if (addr instanceof Inet4Address v4) {
                        if (DirectCandidate.isCgnatIpv4(v4.getAddress())) {
                            likelyCgnat = true;
                        } else if (DirectCandidate.isPublicIpv4(v4)) {
                            hasPublicIpv4 = true;
                            unique.add(DirectCandidate.address(
                                    DirectCandidate.CandidateType.IPV4_PUBLIC, v4, effectivePort, ifName));
                        } else if (v4.isSiteLocalAddress()) {
                            hasLanIpv4 = true;
                            unique.add(DirectCandidate.address(
                                    DirectCandidate.CandidateType.LAN, v4, effectivePort, ifName));
                        }
                    }
                }
            }
        } catch (Throwable ignored) {
        }

        List<DirectCandidate> sorted = new ArrayList<>(unique);
        Collections.sort(sorted);
        return new Report(Collections.unmodifiableList(sorted), hasGlobalIpv6, hasPublicIpv4, hasLanIpv4, likelyCgnat);
    }

    public static boolean containsGlobalIpv6(List<DirectCandidate> candidates) {
        if (candidates == null) return false;
        for (DirectCandidate c : candidates) {
            if (c.type() == DirectCandidate.CandidateType.IPV6_GLOBAL) {
                return true;
            }
        }
        return false;
    }
}
