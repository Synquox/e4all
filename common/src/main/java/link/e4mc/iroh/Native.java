package link.e4mc.iroh;

import java.nio.ByteBuffer;

public class Native {
    static {
        loadNativeLibrary();
    }

    private static void loadNativeLibrary() {
        String libraryPath = System.getProperty("link.e4all.native_path");
        if (libraryPath == null || libraryPath.isBlank()) {
            libraryPath = System.getProperty("link.e4mc.dialtone.native_path");
        }
        if (libraryPath == null || libraryPath.isBlank()) {
            throw new UnsatisfiedLinkError(
                    "Bundled iroh native library has not been prepared. "
                            + "Runtime downloads are disabled; ensure BundledNatives.prepare() succeeded.");
        }
        System.load(libraryPath);
    }

    static native Object resolveDeferredInitializer(DeferredInitializer<?> deferredInitializer);
    static native void initEndpointBundle(Endpoint bundle, byte[][] alpns, String[] relays);
    static native void freeEndpointBundle(Endpoint bundle);
    static native Runnable pollEndpointBundle(Endpoint bundle);
    static native String addrEndpointBundle(Endpoint bundle);
    static native void watchAddrEndpointBundle(Endpoint bundle, Resolvable<String> future);
    static native void onlineEndpointBundle(Endpoint bundle, Resolvable<String> future);
    static native void closeEndpointBundle(Endpoint bundle, Resolvable<Void> future);
    static native void acceptEndpointBundle(Endpoint bundle, Resolvable<Void> preFuture, Resolvable<Connection> future);
    static native void connectEndpointBundle(Endpoint bundle, String addr, byte[] alpn, Resolvable<Connection> future);
    static native void closeIrohConnection(Connection connection, long code, byte[] reason);
    static native String addrIrohConnection(Connection connection);
    static native byte[] exportKeyingMaterialIrohConnection(Connection connection, byte[] label, byte[] context, int length);
    static native void acceptBiIrohConnection(Connection connection, Resolvable<Stream> future);
    static native void acceptUniIrohConnection(Connection connection, Resolvable<Stream> future);
    static native void openBiIrohConnection(Connection connection, Resolvable<Stream> future);
    static native void openUniIrohConnection(Connection connection, Resolvable<Stream> future);
    static native void readIrohStreamByteBuffer(Stream stream, ByteBuffer buffer, long offset, long maxlen, Resolvable<Long> future);
    static native void readIrohStreamByteArray(Stream stream, long maxlen, Resolvable<byte[]> future);
    static native void writeIrohStreamByteBuffer(Stream stream, ByteBuffer buffer, long offset, long len, Resolvable<Void> future);
    static native void writeIrohStreamByteArray(Stream stream, byte[] array, long offset, long len, Resolvable<Void> future);
    static native void freeIrohStream(Stream stream);
    static native String sanitizeTicket(String ticket);
    static native String debugInfo(Connection connection);

    static native int localPortEndpointBundle(Endpoint bundle);
    static native void discoverReflexiveEndpointBundle(Endpoint bundle, String[] stunServers, int timeoutMs, Resolvable<String> future);
    static native void punchPeersEndpointBundle(Endpoint bundle, String[] peerAddrs, long punchAtEpochMs, int durationMs, int intervalMs, Resolvable<Integer> future);
    static native void connectWithCandidatesEndpointBundle(Endpoint bundle, String addr, String[] peerAddrs, byte[] alpn, Resolvable<Connection> future);
}
