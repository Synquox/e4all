package link.e4mc.iroh;

final class CallbackResolve<T> implements Runnable {
    private final Resolvable<T> future;
    private final DeferredInitializer<T> value;

    CallbackResolve(Resolvable<T> future, DeferredInitializer<T> value) {
        this.future = future;
        this.value = value;
    }

    @Override
    public void run() {
        T resolved;
        try {
            resolved = value.resolve();
        } catch (Throwable t) {
            future.reject(t);
            return;
        }
        future.resolve(resolved);
    }
}
