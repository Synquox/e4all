package link.e4mc.iroh;

import java.util.concurrent.CompletableFuture;

public class Endpoint implements AutoCloseable {
    private static final String[] EMPTY_RELAYS = new String[0];

    private long ptrEndpointBundle = 0L;
    private long ptrCallbackReceiver = 0L;

    public Endpoint(byte[][] alpns) {
        this(alpns, EMPTY_RELAYS);
    }

    public Endpoint(byte[][] alpns, String[] relayMap) {
        Native.ensureLoadedOrThrow();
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
        CompletableFuture<String> future = new CompletableFuture<String>();
        Native.onlineEndpointBundle(this, new CompletableFutureResolvable<String>(future));
        return future;
    }

    public CompletableFuture<CompletableFuture<Connection>> accept() {
        final CompletableFuture<Connection> connFuture = new CompletableFuture<Connection>();
        CompletableFuture<Void> preConnFuture = new CompletableFuture<Void>();
        Native.acceptEndpointBundle(
                this,
                new CompletableFutureResolvable<Void>(preConnFuture),
                new CompletableFutureResolvable<Connection>(connFuture)
        );
        return preConnFuture.thenApply(ignored -> connFuture);
    }

    public CompletableFuture<Connection> connect(String address, byte[] alpn) {
        CompletableFuture<Connection> future = new CompletableFuture<Connection>();
        Native.connectEndpointBundle(this, address, alpn, new CompletableFutureResolvable<Connection>(future));
        return future;
    }

    public CompletableFuture<Void> closeAsync() {
        CompletableFuture<Void> future = new CompletableFuture<Void>();
        Native.closeEndpointBundle(this, new CompletableFutureResolvable<Void>(future));
        return future;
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
        CompletableFuture<String> future = new CompletableFuture<String>();
        try {
            Native.discoverReflexiveEndpointBundle(this, stunServers, timeoutMs, new CompletableFutureResolvable<String>(future));
        } catch (UnsatisfiedLinkError e) {
            holePunchHooksAvailable = false;
            future.complete(null);
        }
        return future;
    }

    public CompletableFuture<Integer> punchPeers(String[] peerAddrs, long punchAtEpochMs, int durationMs, int intervalMs) {
        if (!holePunchHooksAvailable || peerAddrs == null || peerAddrs.length == 0) {
            return CompletableFuture.completedFuture(0);
        }
        CompletableFuture<Integer> future = new CompletableFuture<Integer>();
        try {
            Native.punchPeersEndpointBundle(this, peerAddrs, punchAtEpochMs, durationMs, intervalMs, new CompletableFutureResolvable<Integer>(future));
        } catch (UnsatisfiedLinkError e) {
            holePunchHooksAvailable = false;
            future.complete(0);
        }
        return future;
    }

    public CompletableFuture<Connection> connectWithCandidates(String address, String[] peerAddrs, byte[] alpn) {
        if (!holePunchHooksAvailable || peerAddrs == null || peerAddrs.length == 0) {
            return connect(address, alpn);
        }
        CompletableFuture<Connection> future = new CompletableFuture<Connection>();
        try {
            Native.connectWithCandidatesEndpointBundle(this, address, peerAddrs, alpn, new CompletableFutureResolvable<Connection>(future));
            return future;
        } catch (UnsatisfiedLinkError e) {
            holePunchHooksAvailable = false;
            return connect(address, alpn);
        }
    }

    public static String sanitizeTicket(String ticket) {
        Native.ensureLoadedOrThrow();
        return Native.sanitizeTicket(ticket);
    }
}
