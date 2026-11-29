package link.e4mc.iroh;

class DeferredInitializer<T> {
    private long ptrDeferredObjectMaker = 0L;

    private DeferredInitializer() {
    }

    @SuppressWarnings("unchecked")
    T resolve() {
        return (T) Native.resolveDeferredInitializer(this);
    }
}
