package link.e4mc.iroh;

import java.util.concurrent.CompletableFuture;

public class Connection implements AutoCloseable {
    private long ptrIrohConnection = 0L;

    private Connection() {
    }

    public CompletableFuture<Stream> acceptBi() {
        CompletableFuture<Stream> future = new CompletableFuture<Stream>();
        Native.acceptBiIrohConnection(this, new CompletableFutureResolvable<Stream>(future));
        return future;
    }

    public CompletableFuture<Stream> acceptUni() {
        CompletableFuture<Stream> future = new CompletableFuture<Stream>();
        Native.acceptUniIrohConnection(this, new CompletableFutureResolvable<Stream>(future));
        return future;
    }

    public CompletableFuture<Stream> openBi() {
        CompletableFuture<Stream> future = new CompletableFuture<Stream>();
        Native.openBiIrohConnection(this, new CompletableFutureResolvable<Stream>(future));
        return future;
    }

    public CompletableFuture<Stream> openUni() {
        CompletableFuture<Stream> future = new CompletableFuture<Stream>();
        Native.openUniIrohConnection(this, new CompletableFutureResolvable<Stream>(future));
        return future;
    }

    public String peerAddress() {
        return Native.addrIrohConnection(this);
    }

    public String debugInfo() {
        return Native.debugInfo(this);
    }

    public byte[] exportKeyingMaterial(byte[] label, byte[] context, int length) {
        return Native.exportKeyingMaterialIrohConnection(this, label, context, length);
    }

    public void close(long errorCode, byte[] reason) {
        Native.closeIrohConnection(this, errorCode, reason);
    }

    @Override
    public void close() {
        close(0L, new byte[0]);
    }
}
