package link.e4mc.iroh;

import java.util.concurrent.CompletableFuture;

final class CompletableFutureResolvable<T> implements Resolvable<T> {
    private final CompletableFuture<T> future;

    CompletableFutureResolvable(CompletableFuture<T> future) {
        this.future = future;
    }

    @Override
    public void resolve(T value) {
        future.complete(value);
    }

    @Override
    public void reject(Throwable throwable) {
        future.completeExceptionally(throwable);
    }

    public CompletableFuture<T> future() {
        return future;
    }
}
