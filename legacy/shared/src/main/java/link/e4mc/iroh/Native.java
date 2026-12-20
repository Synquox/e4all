package link.e4mc.iroh;

public final class Native {
    private static volatile boolean loaded = false;
    private static volatile Throwable loadError = null;

    public Native() {
    }

    public static boolean isLoaded() {
        return loaded;
    }

    public static Throwable getLoadError() {
        return loadError;
    }

    public static synchronized void ensureLoadedOrThrow() {
        if (loaded) {
            return;
        }
        try {
            loadNativeLibrary();
            loaded = true;
            loadError = null;
        } catch (Throwable t) {
            loadError = t;
            if (t instanceof RuntimeException) {
                throw (RuntimeException) t;
            }
            if (t instanceof Error) {
                throw (Error) t;
            }
            throw new RuntimeException("Failed to load bundled iroh native library", t);
        }
    }

    private static void loadNativeLibrary() {
        String explicitPath = System.getProperty("link.e4all.native_path");
        if (explicitPath == null || explicitPath.trim().isEmpty()) {
            explicitPath = System.getProperty("link.e4mc.dialtone.native_path");
        }
        if (explicitPath == null || explicitPath.trim().isEmpty()) {
            throw new UnsatisfiedLinkError(
                    "Bundled iroh native library has not been prepared. Runtime downloads are disabled.");
        }
        System.load(explicitPath.trim());
    }

    static native Object resolveDeferredInitializer(DeferredInitializer<?> initializer);

    static native void initEndpointBundle(Endpoint endpoint, byte[][] alpns, String[] relayMap);

    static native void freeEndpointBundle(Endpoint endpoint);

    static native Runnable pollEndpointBundle(Endpoint endpoint);

    static native String addrEndpointBundle(Endpoint endpoint);

    static native void watchAddrEndpointBundle(Endpoint endpoint, Resolvable<String> resolvable);

    static native void onlineEndpointBundle(Endpoint endpoint, Resolvable<String> resolvable);

    static native void closeEndpointBundle(Endpoint endpoint, Resolvable<Void> resolvable);

    static native void acceptEndpointBundle(Endpoint endpoint, Resolvable<Void> preConn, Resolvable<Connection> conn);

    static native void connectEndpointBundle(Endpoint endpoint, String addr, byte[] alpn, Resolvable<Connection> conn);

    static native void closeIrohConnection(Connection connection, long errorCode, byte[] reason);

    static native String addrIrohConnection(Connection connection);

    static native byte[] exportKeyingMaterialIrohConnection(Connection connection, byte[] label, byte[] context, int length);

    static native void acceptBiIrohConnection(Connection connection, Resolvable<Stream> stream);

    static native void acceptUniIrohConnection(Connection connection, Resolvable<Stream> stream);

    static native void openBiIrohConnection(Connection connection, Resolvable<Stream> stream);

    static native void openUniIrohConnection(Connection connection, Resolvable<Stream> stream);

    static native void readIrohStreamByteBuffer(Stream stream, java.nio.ByteBuffer buffer, long position, long length, Resolvable<Long> resolvable);

    static native void readIrohStreamByteArray(Stream stream, long maxBytes, Resolvable<byte[]> resolvable);

    static native void writeIrohStreamByteBuffer(Stream stream, java.nio.ByteBuffer buffer, long position, long length, Resolvable<Void> resolvable);

    static native void writeIrohStreamByteArray(Stream stream, byte[] bytes, long offset, long length, Resolvable<Void> resolvable);

    static native void freeIrohStream(Stream stream);

    static native String sanitizeTicket(String ticket);

    static native String debugInfo(Connection connection);

    static native int localPortEndpointBundle(Endpoint endpoint);

    static native void discoverReflexiveEndpointBundle(Endpoint endpoint, String[] stunServers, int timeoutMs, Resolvable<String> resolvable);

    static native void punchPeersEndpointBundle(Endpoint endpoint, String[] peerAddrs, long punchAtEpochMs, int durationMs, int intervalMs, Resolvable<Integer> resolvable);

    static native void connectWithCandidatesEndpointBundle(Endpoint endpoint, String addr, String[] peerAddrs, byte[] alpn, Resolvable<Connection> resolvable);
}
