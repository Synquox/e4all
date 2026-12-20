package link.e4all.p2p;

import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.SocketTimeoutException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;

public final class PortMapper {
    private static final int NAT_PMP_PCP_PORT = 5351;
    private static final int SSDP_PORT = 1900;
    private static final String SSDP_MULTICAST = "239.255.255.250";
    private static final SecureRandom RANDOM = new SecureRandom();

    private PortMapper() {}

    public enum Protocol {
        PCP,
        NAT_PMP,
        UPNP_IGD
    }

    public enum Status {
        MAPPED,
        UNAVAILABLE,
        UNSUPPORTED,
        FAILED
    }

    public record MappingResult(Protocol protocol, Status status, DirectCandidate externalCandidate, String message) {
        public boolean isSuccess() {
            return status == Status.MAPPED && externalCandidate != null;
        }
    }

    public static MappingResult tryMapUdp(
            String gatewayIp,
            int internalPort,
            int lifetimeSeconds,
            boolean enablePcp,
            boolean enableNatPmp,
            boolean enableUpnp,
            int timeoutMs) {
        int timeout = Math.max(250, Math.min(timeoutMs, 3000));
        if (internalPort <= 0 || internalPort > 65535) {
            return new MappingResult(Protocol.PCP, Status.FAILED, null, "Invalid UDP port: " + internalPort);
        }

        if (enablePcp && gatewayIp != null && !gatewayIp.isBlank()) {
            MappingResult pcp = tryPcpMap(gatewayIp, internalPort, lifetimeSeconds, timeout);
            if (pcp.isSuccess()) return pcp;
        }
        if (enableNatPmp && gatewayIp != null && !gatewayIp.isBlank()) {
            MappingResult pmp = tryNatPmpMap(gatewayIp, internalPort, lifetimeSeconds, timeout);
            if (pmp.isSuccess()) return pmp;
        }
        if (enableUpnp) {
            MappingResult upnp = probeUpnpIgd(timeout);
            if (upnp.isSuccess()) return upnp;
        }
        return new MappingResult(Protocol.UPNP_IGD, Status.UNAVAILABLE, null,
                "No automatic UDP port mapping available (PCP/NAT-PMP/UPnP IGD did not respond)");
    }

    public static MappingResult tryNatPmpMap(String gatewayIp, int internalPort, int lifetimeSeconds, int timeoutMs) {
        try (DatagramSocket socket = new DatagramSocket()) {
            socket.setSoTimeout(timeoutMs);
            InetAddress gw = InetAddress.getByName(gatewayIp);

            byte[] addrReq = new byte[]{0, 0};
            socket.send(new DatagramPacket(addrReq, addrReq.length, new InetSocketAddress(gw, NAT_PMP_PCP_PORT)));
            byte[] addrBuf = new byte[16];
            DatagramPacket addrResp = new DatagramPacket(addrBuf, addrBuf.length);
            socket.receive(addrResp);
            if (addrResp.getLength() < 12 || (addrBuf[2] != 0 || addrBuf[3] != 0)) {
                return new MappingResult(Protocol.NAT_PMP, Status.UNSUPPORTED, null, "NAT-PMP rejected external address query");
            }
            byte[] extIp = new byte[]{addrBuf[8], addrBuf[9], addrBuf[10], addrBuf[11]};
            InetAddress externalAddr = Inet4Address.getByAddress(extIp);

            ByteBuffer req = ByteBuffer.allocate(12);
            req.put((byte) 0).put((byte) 1).putShort((short) 0);
            req.putShort((short) internalPort);
            req.putShort((short) internalPort);
            req.putInt(Math.max(60, lifetimeSeconds));
            socket.send(new DatagramPacket(req.array(), req.capacity(), new InetSocketAddress(gw, NAT_PMP_PCP_PORT)));

            byte[] mapBuf = new byte[16];
            DatagramPacket mapResp = new DatagramPacket(mapBuf, mapBuf.length);
            socket.receive(mapResp);
            if (mapResp.getLength() < 16) {
                return new MappingResult(Protocol.NAT_PMP, Status.FAILED, null, "Short NAT-PMP response");
            }
            ByteBuffer rb = ByteBuffer.wrap(mapBuf, 0, mapResp.getLength());
            rb.get();
            rb.get();
            int resultCode = rb.getShort() & 0xFFFF;
            if (resultCode != 0) {
                return new MappingResult(Protocol.NAT_PMP, Status.FAILED, null, "NAT-PMP error code " + resultCode);
            }
            rb.getInt();
            rb.getShort();
            int mappedExternalPort = rb.getShort() & 0xFFFF;
            DirectCandidate candidate = DirectCandidate.address(
                    DirectCandidate.CandidateType.IPV4_NAT_PMP, externalAddr, mappedExternalPort, null);
            return new MappingResult(Protocol.NAT_PMP, Status.MAPPED, candidate, "NAT-PMP UDP mapping active");
        } catch (SocketTimeoutException e) {
            return new MappingResult(Protocol.NAT_PMP, Status.UNAVAILABLE, null, "NAT-PMP timed out");
        } catch (Throwable t) {
            return new MappingResult(Protocol.NAT_PMP, Status.FAILED, null, "NAT-PMP failed: " + t.getMessage());
        }
    }

    public static MappingResult tryPcpMap(String gatewayIp, int internalPort, int lifetimeSeconds, int timeoutMs) {
        try (DatagramSocket socket = new DatagramSocket()) {
            socket.setSoTimeout(timeoutMs);
            InetAddress gw = InetAddress.getByName(gatewayIp);
            InetAddress local = socket.getLocalAddress();
            byte[] localIp16 = toIpv4MappedIpv6(local.getAddress());

            ByteBuffer req = ByteBuffer.allocate(60);
            req.put((byte) 2);
            req.put((byte) 1);
            req.putShort((short) 0);
            req.putInt(Math.max(60, lifetimeSeconds));
            req.put(localIp16);
            byte[] nonce = new byte[12];
            RANDOM.nextBytes(nonce);
            req.put(nonce);
            req.put((byte) 17);
            req.put(new byte[3]);
            req.putShort((short) internalPort);
            req.putShort((short) internalPort);
            req.put(new byte[16]);

            socket.send(new DatagramPacket(req.array(), req.capacity(), new InetSocketAddress(gw, NAT_PMP_PCP_PORT)));
            byte[] buf = new byte[64];
            DatagramPacket resp = new DatagramPacket(buf, buf.length);
            socket.receive(resp);
            if (resp.getLength() < 60) {
                return new MappingResult(Protocol.PCP, Status.FAILED, null, "Short PCP response");
            }
            int resultCode = buf[3] & 0xFF;
            if (resultCode != 0) {
                return new MappingResult(Protocol.PCP, Status.FAILED, null, "PCP error code " + resultCode);
            }
            ByteBuffer rb = ByteBuffer.wrap(buf, 40, 20);
            int extPort = rb.getShort() & 0xFFFF;
            byte[] extIp16 = new byte[16];
            rb.get(extIp16);
            InetAddress extAddr = fromIpv4MappedOrIpv6(extIp16);
            DirectCandidate candidate = DirectCandidate.address(
                    DirectCandidate.CandidateType.IPV4_PCP, extAddr, extPort, null);
            return new MappingResult(Protocol.PCP, Status.MAPPED, candidate, "PCP UDP mapping active");
        } catch (SocketTimeoutException e) {
            return new MappingResult(Protocol.PCP, Status.UNAVAILABLE, null, "PCP timed out");
        } catch (Throwable t) {
            return new MappingResult(Protocol.PCP, Status.FAILED, null, "PCP failed: " + t.getMessage());
        }
    }

    public static MappingResult probeUpnpIgd(int timeoutMs) {
        String search = "M-SEARCH * HTTP/1.1\r\n"
                + "HOST: " + SSDP_MULTICAST + ":" + SSDP_PORT + "\r\n"
                + "MAN: \"ssdp:discover\"\r\n"
                + "MX: 1\r\n"
                + "ST: urn:schemas-upnp-org:device:InternetGatewayDevice:1\r\n\r\n";
        try (DatagramSocket socket = new DatagramSocket()) {
            socket.setSoTimeout(timeoutMs);
            byte[] bytes = search.getBytes(StandardCharsets.UTF_8);
            socket.send(new DatagramPacket(bytes, bytes.length,
                    new InetSocketAddress(InetAddress.getByName(SSDP_MULTICAST), SSDP_PORT)));
            byte[] buf = new byte[2048];
            DatagramPacket resp = new DatagramPacket(buf, buf.length);
            socket.receive(resp);
            String body = new String(buf, 0, resp.getLength(), StandardCharsets.UTF_8);
            if (body.toUpperCase().contains("LOCATION:")) {
                // found gateway, still need to fetch control url for SOAP
                return new MappingResult(Protocol.UPNP_IGD, Status.UNSUPPORTED, null,
                        "UPnP IGD gateway discovered, use router UDP port forwarding or NAT-PMP/PCP if direct join fails");
            }
            return new MappingResult(Protocol.UPNP_IGD, Status.UNAVAILABLE, null, "No UPnP IGD response");
        } catch (SocketTimeoutException e) {
            return new MappingResult(Protocol.UPNP_IGD, Status.UNAVAILABLE, null, "UPnP IGD SSDP timed out");
        } catch (Throwable t) {
            return new MappingResult(Protocol.UPNP_IGD, Status.FAILED, null, "UPnP IGD failed: " + t.getMessage());
        }
    }

    private static byte[] toIpv4MappedIpv6(byte[] addr) {
        if (addr != null && addr.length == 16) return addr;
        byte[] out = new byte[16];
        out[10] = (byte) 0xFF;
        out[11] = (byte) 0xFF;
        if (addr != null && addr.length == 4) {
            System.arraycopy(addr, 0, out, 12, 4);
        }
        return out;
    }

    private static InetAddress fromIpv4MappedOrIpv6(byte[] addr16) throws Exception {
        boolean v4Mapped = true;
        for (int i = 0; i < 10; i++) {
            if (addr16[i] != 0) {
                v4Mapped = false;
                break;
            }
        }
        if (v4Mapped && (addr16[10] & 0xFF) == 0xFF && (addr16[11] & 0xFF) == 0xFF) {
            byte[] v4 = new byte[4];
            System.arraycopy(addr16, 12, v4, 0, 4);
            return Inet4Address.getByAddress(v4);
        }
        return InetAddress.getByAddress(addr16);
    }
}
