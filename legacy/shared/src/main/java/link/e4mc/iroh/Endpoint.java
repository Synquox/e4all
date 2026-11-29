package link.e4mc.iroh;

import java.util.concurrent.CompletableFuture;

public class Endpoint implements AutoCloseable {
    private long ptrEndpointBundle = 0L;
    private long ptrCallbackReceiver = 0L;

    public Endpoint(byte[][] alpns) {
        this(alpns, null);
    }

    public Endpoint(byte[][] alpns, String[] relayMap) {
        Native.ensureLoadedOrThrow();
        Native.initEndpointBundle(this, alpns, relayMap);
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

    public static String sanitizeTicket(String ticket) {
        Native.ensureLoadedOrThrow();
        return Native.sanitizeTicket(ticket);
    }
}
