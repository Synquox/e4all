package link.e4mc.iroh;

import java.nio.ByteBuffer;
import java.util.concurrent.CompletableFuture;

public class Stream implements AutoCloseable {
    private long ptrIrohStream = 0L;

    private Stream() {
    }

    public CompletableFuture<Long> readIrohStreamByteBuffer(ByteBuffer buffer, long position, long length) {
        CompletableFuture<Long> future = new CompletableFuture<Long>();
        Native.readIrohStreamByteBuffer(this, buffer, position, length, new CompletableFutureResolvable<Long>(future));
        return future;
    }

    public CompletableFuture<byte[]> readIrohStreamByteArray(long maxBytes) {
        CompletableFuture<byte[]> future = new CompletableFuture<byte[]>();
        Native.readIrohStreamByteArray(this, maxBytes, new CompletableFutureResolvable<byte[]>(future));
        return future;
    }

    public CompletableFuture<Void> writeIrohStreamByteBuffer(ByteBuffer buffer, long position, long length) {
        CompletableFuture<Void> future = new CompletableFuture<Void>();
        Native.writeIrohStreamByteBuffer(this, buffer, position, length, new CompletableFutureResolvable<Void>(future));
        return future;
    }

    public CompletableFuture<Void> writeIrohStreamByteArray(byte[] bytes, long offset, long length) {
        CompletableFuture<Void> future = new CompletableFuture<Void>();
        Native.writeIrohStreamByteArray(this, bytes, offset, length, new CompletableFutureResolvable<Void>(future));
        return future;
    }

    @Override
    public void close() {
        Native.freeIrohStream(this);
    }
}
