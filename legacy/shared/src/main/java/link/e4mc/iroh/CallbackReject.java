package link.e4mc.iroh;

final class CallbackReject implements Runnable {
    private final Resolvable<?> future;
    private final Throwable ex;

    CallbackReject(Resolvable<?> future, Throwable ex) {
        this.future = future;
        this.ex = ex;
    }

    @Override
    public void run() {
        future.reject(ex);
    }
}
