package link.e4all;

import link.e4all.natives.BundledNatives;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.net.Inet4Address;
import java.net.Inet6Address;
import java.net.InetAddress;
import java.net.NetworkInterface;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Enumeration;
import java.util.HexFormat;
import java.util.List;

public class Doctor {
    private static String formatException(Throwable t) {
        var baos = new ByteArrayOutputStream();
        t.printStackTrace(new PrintStream(baos, true, StandardCharsets.UTF_8));
        return baos.toString(StandardCharsets.UTF_8);
    }

    private static String directNetworkSection() {
        var sb = new StringBuilder();
        sb.append("direct P2P network diagnostics:\n");
        List<String> globalIpv6 = new ArrayList<>();
        List<String> siteIpv4 = new ArrayList<>();
        List<String> cgnatIpv4 = new ArrayList<>();
        List<String> publicIpv4 = new ArrayList<>();
        try {
            Enumeration<NetworkInterface> ifaces = NetworkInterface.getNetworkInterfaces();
            while (ifaces != null && ifaces.hasMoreElements()) {
                NetworkInterface iface = ifaces.nextElement();
                if (!iface.isUp() || iface.isLoopback() || iface.isVirtual()) {
                    continue;
                }
                Enumeration<InetAddress> addrs = iface.getInetAddresses();
                while (addrs.hasMoreElements()) {
                    InetAddress addr = addrs.nextElement();
                    if (addr.isLoopbackAddress() || addr.isLinkLocalAddress() || addr.isMulticastAddress()) {
                        continue;
                    }
                    String entry = iface.getName() + ": " + addr.getHostAddress();
                    if (addr instanceof Inet6Address inet6) {
                        if (!inet6.isSiteLocalAddress() && !isUniqueLocalIpv6(inet6)) {
                            globalIpv6.add(entry);
                        }
                    } else if (addr instanceof Inet4Address) {
                        if (isCgnatIpv4(addr.getAddress())) {
                            cgnatIpv4.add(entry);
                        } else if (addr.isSiteLocalAddress()) {
                            siteIpv4.add(entry);
                        } else {
                            publicIpv4.add(entry);
                        }
                    }
                }
            }
        } catch (Throwable t) {
            sb.append("  failed to enumerate network interfaces:\n").append(formatException(t)).append("\n");
            return sb.toString();
        }
        sb.append("  global IPv6 addresses: ").append(globalIpv6.isEmpty() ? "(none detected)" : String.join(", ", globalIpv6)).append("\n");
        sb.append("  public IPv4 addresses: ").append(publicIpv4.isEmpty() ? "(none detected)" : String.join(", ", publicIpv4)).append("\n");
        sb.append("  CGNAT IPv4 addresses (100.64.0.0/10): ").append(cgnatIpv4.isEmpty() ? "(none detected)" : String.join(", ", cgnatIpv4)).append("\n");
        sb.append("  LAN IPv4 addresses: ").append(siteIpv4.isEmpty() ? "(none detected)" : String.join(", ", siteIpv4)).append("\n");
        sb.append("  relay mode: disabled (direct encrypted QUIC only)\n");
        if (!cgnatIpv4.isEmpty() && globalIpv6.isEmpty() && publicIpv4.isEmpty()) {
            sb.append("  reachability hint: CGNAT (100.64.x.x) detected with no global IPv6 or public IPv4 address. ");
            sb.append("Incoming direct joins will likely fail, have a player with IPv6 or a public IPv4 host, or switch off mobile data/hotspot.\n");
        } else if (globalIpv6.isEmpty() && publicIpv4.isEmpty()) {
            sb.append("  reachability hint: no global IPv6 or public IPv4 address detected on local interfaces. ");
            sb.append("Direct joins over the internet require IPv6, UPnP/NAT-PMP/PCP mapping, or manual UDP port forwarding. ");
            sb.append("If friends cannot join, try having a player with IPv6 or a public IPv4 host.\n");
        } else if (globalIpv6.isEmpty()) {
            sb.append("  reachability hint: public IPv4 detected, but no global IPv6 address. IPv6-only friends will not be able to join you directly.\n");
        } else if (publicIpv4.isEmpty()) {
            sb.append("  reachability hint: global IPv6 detected, but no public IPv4 address. IPv4-only friends may not be able to join you directly.\n");
        } else {
            sb.append("  reachability hint: direct IPv4 and IPv6 candidate(s) found; note that a local check cannot prove external firewall/NAT reachability.\n");
        }
        return sb.toString();
    }

    private static boolean isUniqueLocalIpv6(Inet6Address addr) {
        byte[] b = addr.getAddress();
        return b.length == 16 && (b[0] & 0xfe) == 0xfc;
    }

    private static boolean isCgnatIpv4(byte[] b) {
        if (b.length != 4) return false;
        int first = b[0] & 0xff;
        int second = b[1] & 0xff;
        return first == 100 && second >= 64 && second <= 127;
    }

    public static String doctor() {
        var androidResult = AndroidDetector.detect();

        var result = new StringBuilder();
        result.append("mod sha512sum: ");
        try {
            var bytes = Files.readAllBytes(Agnos.jarPath());
            var md = MessageDigest.getInstance("SHA-512");
            var digest = md.digest(bytes);
            result.append(HexFormat.of().formatHex(digest));
        } catch (Exception e) {
            result.append("exception during digest:\n");
            result.append(formatException(e));
        }
        result.append("\n");
        result.append("platform info:\n");
        result.append("  os.name: ").append(System.getProperty("os.name", "unknown")).append("\n");
        result.append("  os.arch: ").append(System.getProperty("os.arch", "unknown")).append("\n");
        result.append("  java.vm.name: ").append(System.getProperty("java.vm.name", "unknown")).append("\n");
        result.append("  java.runtime.name: ").append(System.getProperty("java.runtime.name", "unknown")).append("\n");
        result.append("  user.home: ").append(System.getProperty("user.home", "unknown")).append("\n");
        result.append("  android detected: ").append(androidResult.isAndroid()).append("\n");
        result.append("  android detection reason: ").append(androidResult.reason()).append("\n");

        result.append("bundled native diagnostics:\n");
        result.append("  detected platform: ").append(BundledNatives.platform()).append("\n");
        if (androidResult.isAndroid()) {
            result.append("  detected Android ABI: ").append(AndroidPlatform.abi()).append("\n");
        }
        result.append("  native source: ").append(BundledNatives.sourceDescription()).append("\n");
        result.append("  manifest version: ").append(BundledNatives.manifestVersion()).append("\n");
        result.append("  cache path: ").append(BundledNatives.cachePath()).append("\n");
        result.append("  loaded path: ").append(BundledNatives.loadedPath()).append("\n");
        result.append("  hash status: ").append(BundledNatives.hashStatus()).append("\n");
        result.append("  last error: ").append(BundledNatives.lastError()).append("\n");
        result.append("  iroh native loaded: ").append(BundledNatives.isLoaded()).append("\n");

        String nativePath = System.getProperty("link.e4all.native_path");
        if (nativePath != null) {
            result.append("  link.e4all.native_path: ").append(nativePath).append("\n");
        }
        String dialtoneNativePath = System.getProperty("link.e4mc.dialtone.native_path");
        if (dialtoneNativePath != null) {
            result.append("  link.e4mc.dialtone.native_path: ").append(dialtoneNativePath).append("\n");
        }

        result.append(directNetworkSection());

        result.append("session state: ");
        var session = SessionManager.current();
        if (session != null) {
            result.append(session.state).append("\n");
            result.append("share code / address: ");
            result.append(session.assignedDomain != null ? session.assignedDomain : "(none)").append("\n");
        } else {
            result.append("no session.\n");
        }
        result.append("session recorded exception:\n");
        if (session != null && session.failureCause != null) {
            result.append(formatException(session.failureCause)).append("\n");
        } else {
            result.append("none recorded.\n");
        }
        return result.toString();
    }
}
