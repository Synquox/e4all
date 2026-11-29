package link.e4mc.iroh;

import dev.dirs.ProjectDirectories;
import link.e4all.natives.NativePlatform;

import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.util.Collections;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;

public final class Native {
    private static final int CONNECT_TIMEOUT_MS = 5000;
    private static final int READ_TIMEOUT_MS = 15000;
    private static final long MAX_NATIVE_BYTES = 128L * 1024L * 1024L;
    private static final Map<String, String> UPSTREAM_SHA256;

    private static volatile boolean loaded = false;
    private static volatile Throwable loadError = null;

    static {
        Map<String, String> hashes = new HashMap<String, String>();
        hashes.put("iroh_java_windows_aarch_64_b296210.dll", "a335872defb229ca6a304a8a005f65af4773766f2632bc3749b7afad9695912c");
        hashes.put("iroh_java_windows_x86_64_b296210.dll", "f8605e1dd2819a351d0ebeceff47e62ed87fbd22d8f82fa2803d38fe228ab7cc");
        hashes.put("libiroh_java_linux_aarch_64_b296210.so", "7617159031d79e95184b09e826c6c394740750a5b8279abfb140a610f0018798");
        hashes.put("libiroh_java_linux_x86_64_b296210.so", "1b666fafd0758c1cb592bc1b16b4b6b5033c614facc94c3ff2b73f530d084242");
        hashes.put("libiroh_java_osx_aarch_64_b296210.dylib", "14fdc1d2840a6369de06c72d1067043b16314972326d5a2055f2deb11cdef13c");
        hashes.put("libiroh_java_osx_x86_64_b296210.dylib", "1f281b875cad7118ec0d727e4555708ceb9c4a03f1d78e12742bbf53c1956aed");
        UPSTREAM_SHA256 = Collections.unmodifiableMap(hashes);
    }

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
            throw new RuntimeException("Failed to load iroh native library", t);
        }
    }

    private static void loadNativeLibrary() throws Exception {
        String explicitPath = System.getProperty("link.e4mc.dialtone.native_path");
        if (explicitPath != null && !explicitPath.trim().isEmpty()) {
            System.load(explicitPath.trim());
            return;
        }

        NativePlatform platform = NativePlatform.detect(
                System.getProperty("os.name", ""),
                System.getProperty("os.arch", "")
        );
        if (!platform.isSupported()) {
            throw new UnsatisfiedLinkError("Unsupported platform for iroh native: " + platform);
        }

        String osToken = "macos".equals(platform.os()) ? "osx" : platform.os();
        String archToken = "aarch64".equals(platform.arch()) ? "aarch_64" : "x86_64";
        String baseName = "iroh_java_" + osToken + "_" + archToken + "_b296210";
        String libName;
        if ("windows".equals(platform.os())) {
            libName = baseName + ".dll";
        } else if ("macos".equals(platform.os())) {
            libName = "lib" + baseName + ".dylib";
        } else {
            libName = "lib" + baseName + ".so";
        }

        String expectedHash = UPSTREAM_SHA256.get(libName);
        if (expectedHash == null) {
            throw new UnsatisfiedLinkError("No embedded SHA-256 hash for native library: " + libName);
        }

        // 1. Check if bundled inside the jar under /natives/ or /assets/e4all/natives/
        Path extractedFromResource = tryExtractBundledResource(libName, expectedHash);
        if (extractedFromResource != null) {
            System.load(extractedFromResource.toAbsolutePath().toString());
            return;
        }

        // 2. Otherwise use verified cache + https://natives.e4mc.link/ download
        Path cacheDir = resolveCacheDir();
        Files.createDirectories(cacheDir);
        Path cachedFile = cacheDir.resolve(libName);

        if (!Files.isRegularFile(cachedFile) || !expectedHash.equals(sha256(cachedFile))) {
            Files.deleteIfExists(cachedFile);
            String downloadUrl = System.getProperty(
                    "link.e4mc.dialtone.native_url",
                    "https://natives.e4mc.link/" + libName
            );
            Path tempDownload = Files.createTempFile(cacheDir, ".iroh-download-", ".tmp");
            try {
                downloadHttps(downloadUrl, tempDownload);
                String actualHash = sha256(tempDownload);
                if (!expectedHash.equals(actualHash)) {
                    throw new SecurityException("SHA-256 mismatch for " + libName + ": expected " + expectedHash + ", got " + actualHash);
                }
                try {
                    Files.move(tempDownload, cachedFile, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
                } catch (IOException ignored) {
                    Files.move(tempDownload, cachedFile, StandardCopyOption.REPLACE_EXISTING);
                }
            } finally {
                Files.deleteIfExists(tempDownload);
            }
        }

        Path tempDir = Files.createTempDirectory("e4mc_temp");
        tempDir.toFile().deleteOnExit();
        Path loadTarget = tempDir.resolve(libName);
        loadTarget.toFile().deleteOnExit();
        Files.copy(cachedFile, loadTarget, StandardCopyOption.REPLACE_EXISTING);
        setExecutableIfPosix(loadTarget);
        System.load(loadTarget.toAbsolutePath().toString());
    }

    private static Path tryExtractBundledResource(String libName, String expectedHash) throws Exception {
        String[] candidates = new String[]{
                "/natives/" + libName,
                "/" + libName
        };
        for (String candidate : candidates) {
            try (InputStream in = Native.class.getResourceAsStream(candidate)) {
                if (in == null) {
                    continue;
                }
                Path tempDir = Files.createTempDirectory("e4mc_temp");
                tempDir.toFile().deleteOnExit();
                Path target = tempDir.resolve(libName);
                target.toFile().deleteOnExit();
                Files.copy(in, target, StandardCopyOption.REPLACE_EXISTING);
                String actual = sha256(target);
                if (!expectedHash.equals(actual)) {
                    Files.deleteIfExists(target);
                    throw new SecurityException("Bundled native SHA-256 mismatch for " + libName);
                }
                setExecutableIfPosix(target);
                return target;
            }
        }
        return null;
    }

    private static Path resolveCacheDir() {
        try {
            String dir = ProjectDirectories.from("link", "e4mc", "e4mc").cacheDir;
            if (dir != null && !dir.trim().isEmpty()) {
                return Paths.get(dir);
            }
        } catch (Throwable ignored) {
        }
        return Paths.get(System.getProperty("user.home", "."), ".e4mc_cache");
    }

    private static void downloadHttps(String rawUrl, Path target) throws IOException {
        String current = rawUrl;
        for (int redirect = 0; redirect < 6; redirect++) {
            URL url = new URL(current);
            if (!"https".equalsIgnoreCase(url.getProtocol())) {
                throw new SecurityException("HTTPS required for native download: " + current);
            }
            HttpURLConnection conn = (HttpURLConnection) url.openConnection();
            conn.setConnectTimeout(CONNECT_TIMEOUT_MS);
            conn.setReadTimeout(READ_TIMEOUT_MS);
            conn.setInstanceFollowRedirects(false);
            conn.setRequestProperty("User-Agent", "e4all-legacy");
            try {
                int status = conn.getResponseCode();
                if (status >= 300 && status < 400) {
                    String location = conn.getHeaderField("Location");
                    if (location == null || location.trim().isEmpty()) {
                        throw new IOException("HTTP " + status + " missing Location header");
                    }
                    URL next = new URL(url, location);
                    if (!"https".equalsIgnoreCase(next.getProtocol())) {
                        throw new SecurityException("Redirected to non-HTTPS URL: " + next);
                    }
                    current = next.toString();
                    continue;
                }
                if (status < 200 || status >= 300) {
                    throw new IOException("HTTP " + status + " downloading " + current);
                }
                try (InputStream in = conn.getInputStream();
                     OutputStream out = Files.newOutputStream(target)) {
                    byte[] buf = new byte[16384];
                    long total = 0L;
                    int read;
                    while ((read = in.read(buf)) >= 0) {
                        total += read;
                        if (total > MAX_NATIVE_BYTES) {
                            throw new IOException("Native library download exceeds size limit");
                        }
                        out.write(buf, 0, read);
                    }
                }
                return;
            } finally {
                conn.disconnect();
            }
        }
        throw new IOException("Too many redirects while downloading " + rawUrl);
    }

    private static void setExecutableIfPosix(Path path) {
        try {
            Files.setPosixFilePermissions(path, java.nio.file.attribute.PosixFilePermissions.fromString("rwxr-xr-x"));
        } catch (UnsupportedOperationException ignored) {
        } catch (IOException ignored) {
        }
    }

    private static String sha256(Path path) throws Exception {
        MessageDigest digest = MessageDigest.getInstance("SHA-256");
        try (InputStream in = Files.newInputStream(path)) {
            byte[] buf = new byte[16384];
            int n;
            while ((n = in.read(buf)) >= 0) {
                digest.update(buf, 0, n);
            }
        }
        StringBuilder sb = new StringBuilder(64);
        for (byte b : digest.digest()) {
            sb.append(String.format(Locale.ROOT, "%02x", b & 0xFF));
        }
        return sb.toString();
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
}
