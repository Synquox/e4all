package link.e4mc.iroh;

import java.util.concurrent.CompletableFuture;

public class Endpoint implements AutoCloseable {
    /**
     * Direct-only invariant: no relay servers are ever passed to the native layer.
     * In e4all-native-4 (Synquox/iroh-java commit 148580823375e16dbeb75fed4706121f25c6a36d),
     * Native.initEndpointBundle unconditionally enforces RelayMode::Disabled and
     * clear_address_lookup() and ignores the relays parameter. Passing an empty array
     * guarantees defense-in-depth at the Java boundary as well.
     */
    private static final String[] EMPTY_RELAYS = new String[0];

    @SuppressWarnings({"unused", "FieldMayBeFinal"})
    private long ptrEndpointBundle = 0;
    @SuppressWarnings({"unused", "FieldMayBeFinal"})
    private long ptrCallbackReceiver = 0;

    public Endpoint(byte[][] alpns) {
        this(alpns, EMPTY_RELAYS);
    }

    public Endpoint(byte[][] alpns, String[] relays) {
        // Relays are unconditionally disabled; ignore any caller-supplied relay URLs.
        Native.initEndpointBundle(this, alpns, EMPTY_RELAYS);
    }

    public Runnable pollCallbackLoop() {
        return Native.pollEndpointBundle(this);
    }

    public String address() {
        return Native.addrEndpointBundle(this);
    }

    public void watchAddress(Resolvable<String> resolvable) {
        Native.watchAddrEndpointBundle(this, resolvable);
    }

    public CompletableFuture<String> waitOnline() {
        CompletableFuture<String> fut = new CompletableFuture<>();
        Native.onlineEndpointBundle(this, new CompletableFutureResolvable<>(fut));
        return fut;
    }

    public CompletableFuture<CompletableFuture<Connection>> accept() {
        CompletableFuture<Connection> fut = new CompletableFuture<>();
        CompletableFuture<Void> preFuture = new CompletableFuture<>();
        Native.acceptEndpointBundle(this, new CompletableFutureResolvable<>(preFuture), new CompletableFutureResolvable<>(fut));
        return preFuture.thenApply(nothing -> fut);
    }

    public CompletableFuture<Connection> connect(String addr, byte[] alpn) {
        CompletableFuture<Connection> fut = new CompletableFuture<>();
        Native.connectEndpointBundle(this, addr, alpn, new CompletableFutureResolvable<>(fut));
        return fut;
    }

    public CompletableFuture<Void> closeAsync() {
        CompletableFuture<Void> fut = new CompletableFuture<>();
        Native.closeEndpointBundle(this, new CompletableFutureResolvable<>(fut));
        return fut;
    }

    @Override
    public void close() {
        Native.freeEndpointBundle(this);
    }

    private static volatile boolean holePunchHooksAvailable = true;

    public boolean supportsHolePunch() {
        return holePunchHooksAvailable;
    }

    public int localPort() {
        if (!holePunchHooksAvailable) {
            return -1;
        }
        try {
            return Native.localPortEndpointBundle(this);
        } catch (UnsatisfiedLinkError e) {
            holePunchHooksAvailable = false;
            return -1;
        }
    }

    public CompletableFuture<String> discoverReflexive(String[] stunServers, int timeoutMs) {
        if (!holePunchHooksAvailable || stunServers == null || stunServers.length == 0) {
            return CompletableFuture.completedFuture(null);
        }
        CompletableFuture<String> fut = new CompletableFuture<>();
        try {
            Native.discoverReflexiveEndpointBundle(this, stunServers, timeoutMs, new CompletableFutureResolvable<>(fut));
        } catch (UnsatisfiedLinkError e) {
            holePunchHooksAvailable = false;
            fut.complete(null);
        }
        return fut;
    }

    public CompletableFuture<Integer> punchPeers(String[] peerAddrs, long punchAtEpochMs, int durationMs, int intervalMs) {
        if (!holePunchHooksAvailable || peerAddrs == null || peerAddrs.length == 0) {
            return CompletableFuture.completedFuture(0);
        }
        CompletableFuture<Integer> fut = new CompletableFuture<>();
        try {
            Native.punchPeersEndpointBundle(this, peerAddrs, punchAtEpochMs, durationMs, intervalMs, new CompletableFutureResolvable<>(fut));
        } catch (UnsatisfiedLinkError e) {
            holePunchHooksAvailable = false;
            fut.complete(0);
        }
        return fut;
    }

    public CompletableFuture<Connection> connectWithCandidates(String addr, String[] peerAddrs, byte[] alpn) {
        if (!holePunchHooksAvailable || peerAddrs == null || peerAddrs.length == 0) {
            return connect(addr, alpn);
        }
        CompletableFuture<Connection> fut = new CompletableFuture<>();
        try {
            Native.connectWithCandidatesEndpointBundle(this, addr, peerAddrs, alpn, new CompletableFutureResolvable<>(fut));
            return fut;
        } catch (UnsatisfiedLinkError e) {
            holePunchHooksAvailable = false;
            return connect(addr, alpn);
        }
    }

    public static String sanitizeTicket(String ticket) {
        return Native.sanitizeTicket(ticket);
    }
}
