package link.e4all.natives;

import link.e4all.Agnos;
import link.e4all.AndroidDetector;
import link.e4all.E4allClient;
import link.e4all.NetDns;

import javax.net.ssl.HttpsURLConnection;
import javax.net.ssl.SSLSession;
import javax.net.ssl.SSLSocket;
import javax.net.ssl.SSLSocketFactory;
import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.URL;
import java.net.UnknownHostException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.List;
import java.util.Properties;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

public final class NativeDownloader {
    private static final int CONNECT_TIMEOUT_MS = 10000;
    private static final int READ_TIMEOUT_MS = 20000;
    private static final int PROBE_CONNECT_TIMEOUT_MS = 4000;
    private static final int PROBE_READ_TIMEOUT_MS = 5000;
    private static final long PROBE_OVERALL_TIMEOUT_MS = 12000;
    private static final Properties NATIVE_CONFIG = loadPropertiesResource("/e4all-native-config.properties");
    private static final Properties NATIVE_HASHES = loadPropertiesResource("/e4all-native-hashes.properties");
    private static final ExecutorService PROBE_EXECUTOR = Executors.newFixedThreadPool(4, r -> {
        Thread t = new Thread(r, "e4all-probe");
        t.setDaemon(true);
        return t;
    });
    private static volatile String lastError = "none";
    private static volatile String lastHashResult = "not checked";
    private static volatile String lastHostResults = "not checked";
    private NativeDownloader() {}

    public static CompletableFuture<Path> prepare(NativeFamily family, NativePlatform platform) {
        return prepareFiles(family, platform).thenApply(files -> files.get(family.artifactFilename(platform.key())));
    }

    public static CompletableFuture<Map<String, Path>> prepareFiles(NativeFamily family, NativePlatform platform) {
        return CompletableFuture.supplyAsync(() -> {
            try {
                Map<String, Path> files = acquire(family, platform);
                lastError = "none";
                return files;
            }
            catch (Throwable failure) {
                lastError = failure.toString();
                E4allClient.LOGGER.warn("e4all: {} native unavailable: {}", family.id(), failure.toString());
                throw new java.util.concurrent.CompletionException(failure);
            }
        }, task -> {
            Thread thread = new Thread(task, "e4all-native-download");
            thread.setDaemon(true);
            thread.start();
        });
    }

    private static Map<String, Path> acquire(NativeFamily family, NativePlatform platform) throws Exception {
        if (!platform.isSupported() || !family.platformKeys().contains(platform.key())) throw new IllegalStateException("Unsupported native platform: " + platform);
        Path cacheDir = cacheDir(family, platform.key());
        Files.createDirectories(cacheDir);
        Path loadDir = loadDir(family, platform.key());
        if ((AndroidDetector.isAndroid() || "android".equals(family.id())) && !isAccessibleAndroidDir(loadDir)) {
            throw new IllegalStateException("No accessible app-internal Android directory found for native libraries (resolved " + loadDir + ")");
        }
        Files.createDirectories(loadDir);
        List<String> registeredNames = family.artifactFilenames(platform.key());
        Map<String, Path> ready = new LinkedHashMap<>();
        List<String> cachedStates = new ArrayList<>();
        boolean completeCache = true;
        for (String filename : registeredNames) {
            String expectedHash = expectedHash(family, platform.key(), filename, registeredNames.size() > 1);
            if (expectedHash == null) throw new IllegalStateException("No build-pinned SHA-256 is embedded for " + platform.key() + "/" + filename);
            Path cached = cacheDir.resolve(filename);
            if (!Files.isRegularFile(cached) || !expectedHash.equals(sha256(cached))) {
                completeCache = false;
                break;
            }
            cachedStates.add(filename + "=cache verified");
            ready.put(filename, copyForLoad(cached, loadDir, filename, expectedHash));
        }
        if (completeCache) {
            lastHashResult = String.join(", ", cachedStates);
            return ready;
        }
        ready.clear();
        NativeManifest manifest = fetchManifest(family);
        if (!family.nativeVersion().equals(manifest.nativeVersion)) throw new IllegalStateException("manifest nativeVersion mismatch");
        NativeManifest.Artifact artifact = manifest.platforms.get(platform.key());
        if (artifact == null) throw new IllegalStateException("manifest has no entry for " + platform.key());
        List<String> manifestNames = new ArrayList<>();
        for (NativeManifest.FileArtifact file : artifact.files) {
            String name = file.name == null ? family.artifactFilename(platform.key()) : file.name;
            if (!registeredNames.contains(name) || manifestNames.contains(name)) {
                throw new IllegalStateException("manifest contains an unregistered or duplicate file: " + name);
            }
            manifestNames.add(name);
        }
        if (manifestNames.size() != registeredNames.size()) {
            throw new IllegalStateException("manifest does not list every registered file for " + platform.key());
        }
        List<String> hashStates = new ArrayList<>();
        List<String> hostStates = new ArrayList<>();
        Exception last = null;
        for (NativeManifest.FileArtifact file : artifact.files) {
            String filename = file.name == null ? family.artifactFilename(platform.key()) : file.name;
            if (!registeredNames.contains(filename)) throw new IllegalStateException("manifest contains unregistered file " + filename);
            String expectedHash = expectedHash(family, platform.key(), filename, artifact.files.size() > 1);
            if (expectedHash == null) throw new IllegalStateException("No build-pinned SHA-256 is embedded for " + platform.key() + "/" + filename);
            Path cached = cacheDir.resolve(filename);
            if (Files.isRegularFile(cached) && expectedHash.equals(sha256(cached))) {
                hashStates.add(filename + "=cache verified");
                ready.put(filename, copyForLoad(cached, loadDir, filename, expectedHash));
                continue;
            }
            for (String mirror : file.urls) {
                for (int attempt = 0; attempt < 2; attempt++) {
                    Path temp = Files.createTempFile(cacheDir, ".download-", ".tmp");
                    try {
                        download(mirror, temp, Math.min(128L * 1024L * 1024L, file.size + 1L));
                        if (Files.size(temp) != file.size) throw new IllegalStateException("size mismatch from " + mirror);
                        String actual = sha256(temp);
                        if (!expectedHash.equals(actual)) throw new SecurityException("SHA-256 mismatch from " + mirror);
                        moveAtomic(temp, cached);
                        hashStates.add(filename + "=verified " + actual);
                        hostStates.add(new URL(mirror).getHost() + "=reachable");
                        ready.put(filename, copyForLoad(cached, loadDir, filename, expectedHash));
                        last = null;
                        break;
                    } catch (Exception ex) {
                        last = ex;
                        hostStates.add(new URL(mirror).getHost() + "=failed(" + ex.getClass().getSimpleName() + ")");
                        Files.deleteIfExists(temp);
                    }
                }
                if (ready.containsKey(filename)) break;
            }
            if (!ready.containsKey(filename)) break;
        }
        lastHostResults = String.join(", ", hostStates);
        if (ready.size() != artifact.files.size()) {
            lastHashResult = "failed: " + (last == null ? "no mirrors" : last.toString());
            throw last == null ? new IllegalStateException("No native mirrors configured") : last;
        }
        lastHashResult = String.join(", ", hashStates);
        return ready;
    }

    private static NativeManifest fetchManifest(NativeFamily family) throws Exception {
        String tag = family.releaseTagPrefix() + family.nativeVersion();
        String url = "https://github.com/" + family.releaseOwner()
                + "/e4all-natives/releases/download/" + tag + "/" + family.manifestName();
        Path temp = Files.createTempFile("e4all-manifest-", ".json");
        try { download(url, temp, 1024L * 1024L); return NativeManifest.parse(new String(Files.readAllBytes(temp), java.nio.charset.StandardCharsets.UTF_8)); }
        finally { Files.deleteIfExists(temp); }
    }

    private static String expectedHash(NativeFamily family, String key) throws Exception {
        return expectedHash(family, key, null, false);
    }

    private static Properties loadPropertiesResource(String resourcePath) {
        Properties properties = new Properties();
        try (InputStream in = NativeDownloader.class.getResourceAsStream(resourcePath)) {
            if (in != null) {
                properties.load(in);
            }
        } catch (IOException ignored) {
        }
        return properties;
    }

    public static String nativeConfigProperty(String key) {
        return NATIVE_CONFIG.getProperty(key);
    }

    public static ExecutorService probeExecutor() {
        return PROBE_EXECUTOR;
    }

    private static String expectedHash(NativeFamily family, String key, String filename, boolean multiFile) {
        if (NATIVE_HASHES.isEmpty()) return null;
        String property = multiFile ? family.id() + "." + key + "." + filename : family.id() + "." + key;
        String hash = NATIVE_HASHES.getProperty(property, "").trim().toLowerCase(java.util.Locale.ROOT);
        if (hash.isEmpty() && !multiFile) hash = NATIVE_HASHES.getProperty(family.id() + "." + key + "." + filename, "").trim().toLowerCase(java.util.Locale.ROOT);
        return hash.matches("[0-9a-f]{64}") ? hash : null;
    }

    private static void download(String raw, Path target, long maxBytes) throws Exception {
        String current = raw;
        for (int redirect = 0; redirect < 6; redirect++) {
            URL url = new URL(current);
            if (!"https".equalsIgnoreCase(url.getProtocol())) throw new SecurityException("HTTPS required");
            HttpURLConnection connection = (HttpURLConnection) url.openConnection();
            connection.setConnectTimeout(CONNECT_TIMEOUT_MS);
            connection.setReadTimeout(READ_TIMEOUT_MS);
            connection.setInstanceFollowRedirects(false);
            try {
                int status = connection.getResponseCode();
                if (status >= 300 && status < 400) {
                    String location = connection.getHeaderField("Location");
                    if (location == null || location.isBlank()) throw new IOException("HTTP " + status + " missing Location");
                    URL next = new URL(url, location);
                    if (!"https".equalsIgnoreCase(next.getProtocol())) throw new SecurityException("redirected to non-HTTPS URL");
                    current = next.toString();
                    continue;
                }
                if (status < 200 || status >= 300) throw new IOException("HTTP " + status);
                try (InputStream in = connection.getInputStream(); OutputStream out = Files.newOutputStream(target)) {
                    copyBounded(in, out, maxBytes);
                }
                return;
            } catch (UnknownHostException dnsError) {
                if (!AndroidDetector.isAndroid()) throw dnsError;
                String redirected = downloadViaNetDns(url, target, maxBytes);
                if (redirected == null) return;
                current = redirected;
            } finally {
                connection.disconnect();
            }
        }
        throw new IOException("Too many redirects while downloading " + raw);
    }

    private static String downloadViaNetDns(URL url, Path target, long maxBytes) throws Exception {
        String host = url.getHost();
        int port = url.getPort() > 0 ? url.getPort() : 443;
        InetAddress addr = NetDns.resolve(host);
        String path = (url.getFile() == null || url.getFile().isEmpty()) ? "/" : url.getFile();
        try (Socket rawSocket = new Socket()) {
            rawSocket.connect(new InetSocketAddress(addr, port), CONNECT_TIMEOUT_MS);
            rawSocket.setSoTimeout(READ_TIMEOUT_MS);
            SSLSocketFactory factory = (SSLSocketFactory) SSLSocketFactory.getDefault();
            try (SSLSocket ssl = (SSLSocket) factory.createSocket(rawSocket, host, port, true)) {
                ssl.startHandshake();
                SSLSession session = ssl.getSession();
                if (!HttpsURLConnection.getDefaultHostnameVerifier().verify(host, session)) {
                    throw new SecurityException("TLS hostname verification failed for " + host);
                }
                OutputStream out = ssl.getOutputStream();
                String req = "GET " + path + " HTTP/1.1\r\n"
                        + "Host: " + host + (url.getPort() > 0 ? ":" + port : "") + "\r\n"
                        + "User-Agent: e4all\r\n"
                        + "Connection: close\r\n\r\n";
                out.write(req.getBytes(java.nio.charset.StandardCharsets.US_ASCII));
                out.flush();

                BufferedInputStream in = new BufferedInputStream(ssl.getInputStream());
                String statusLine = readHeaderLine(in);
                if (statusLine == null) throw new IOException("Empty HTTP response from " + host);
                String[] parts = statusLine.split(" ", 3);
                int status = parts.length >= 2 ? Integer.parseInt(parts[1]) : 0;
                String location = null;
                boolean chunked = false;
                String line;
                while ((line = readHeaderLine(in)) != null && !line.isEmpty()) {
                    int colon = line.indexOf(':');
                    if (colon <= 0) continue;
                    String key = line.substring(0, colon).trim();
                    String val = line.substring(colon + 1).trim();
                    if ("location".equalsIgnoreCase(key)) location = val;
                    else if ("transfer-encoding".equalsIgnoreCase(key) && val.toLowerCase(java.util.Locale.ROOT).contains("chunked")) chunked = true;
                }
                if (status >= 300 && status < 400) {
                    if (location == null || location.isBlank()) throw new IOException("HTTP " + status + " missing Location");
                    URL next = new URL(url, location);
                    if (!"https".equalsIgnoreCase(next.getProtocol())) throw new SecurityException("redirected to non-HTTPS URL");
                    return next.toString();
                }
                if (status < 200 || status >= 300) throw new IOException("HTTP " + status);
                try (OutputStream fileOut = Files.newOutputStream(target)) {
                    if (chunked) copyChunkedBounded(in, fileOut, maxBytes);
                    else copyBounded(in, fileOut, maxBytes);
                }
                return null;
            }
        }
    }

    private static String readHeaderLine(InputStream in) throws IOException {
        ByteArrayOutputStream buf = new ByteArrayOutputStream();
        int b;
        while ((b = in.read()) != -1) {
            if (b == '\n') break;
            if (b != '\r') buf.write(b);
            if (buf.size() > 16384) throw new IOException("HTTP header line too long");
        }
        if (b == -1 && buf.size() == 0) return null;
        return buf.toString(java.nio.charset.StandardCharsets.ISO_8859_1);
    }

    private static void copyBounded(InputStream in, OutputStream out, long maxBytes) throws IOException {
        byte[] buffer = new byte[16384];
        int read;
        long total = 0;
        while ((read = in.read(buffer)) >= 0) {
            total += read;
            if (total > maxBytes) throw new IOException("download exceeds size limit");
            out.write(buffer, 0, read);
        }
    }

    private static void copyChunkedBounded(InputStream in, OutputStream out, long maxBytes) throws IOException {
        long total = 0;
        byte[] buffer = new byte[16384];
        while (true) {
            String sizeLine = readHeaderLine(in);
            if (sizeLine == null) throw new IOException("Unexpected EOF in chunked stream");
            int semi = sizeLine.indexOf(';');
            if (semi >= 0) sizeLine = sizeLine.substring(0, semi);
            int chunkSize = Integer.parseInt(sizeLine.trim(), 16);
            if (chunkSize == 0) break;
            int remaining = chunkSize;
            while (remaining > 0) {
                int read = in.read(buffer, 0, Math.min(buffer.length, remaining));
                if (read < 0) throw new IOException("Unexpected EOF inside HTTP chunk");
                total += read;
                if (total > maxBytes) throw new IOException("download exceeds size limit");
                out.write(buffer, 0, read);
                remaining -= read;
            }
            readHeaderLine(in);
        }
    }

    private static Path copyForLoad(Path cached, Path dir, String filename, String expectedHash) throws Exception {
        Path target = dir.resolve(filename);
        if (Files.isRegularFile(target) && expectedHash.equals(sha256(target))) {
            try {
                Files.setPosixFilePermissions(target, java.nio.file.attribute.PosixFilePermissions.fromString("rwxr-xr-x"));
            } catch (UnsupportedOperationException ignored) { }
            return target.toAbsolutePath();
        }
        if (target.equals(cached)) {
            return target.toAbsolutePath();
        }
        String extension = filename.contains(".") ? filename.substring(filename.lastIndexOf('.')) : ".so";
        Path temp = Files.createTempFile(dir, ".load-", extension);
        try {
            Files.copy(cached, temp, StandardCopyOption.REPLACE_EXISTING);
            if (!expectedHash.equals(sha256(temp))) {
                throw new SecurityException("load copy failed SHA-256 verification");
            }
            try {
                Files.setPosixFilePermissions(temp, java.nio.file.attribute.PosixFilePermissions.fromString("rwxr-xr-x"));
            } catch (UnsupportedOperationException ignored) { }
            try {
                moveAtomic(temp, target);
            } catch (Exception moveError) {
                Files.copy(temp, target, StandardCopyOption.REPLACE_EXISTING);
            }
        } finally {
            Files.deleteIfExists(temp);
        }
        try {
            Files.setPosixFilePermissions(target, java.nio.file.attribute.PosixFilePermissions.fromString("rwxr-xr-x"));
        } catch (UnsupportedOperationException ignored) { }
        return target.toAbsolutePath();
    }

    public static Path cacheDir(NativeFamily family, String key) {
        return Agnos.configDir().resolve("e4all").resolve("natives").resolve(family.nativeVersion()).resolve(key);
    }

    public static Path loadDir(NativeFamily family, String key) {
        if (AndroidDetector.isAndroid() || "android".equals(family.id())) {
            Path execBase = pickAndroidExecDir();
            if (execBase != null) {
                return execBase.resolve("e4all-natives").resolve(family.nativeVersion()).resolve(key);
            }
        }
        return cacheDir(family, key);
    }

    public static Path pickAndroidExecDir() {
        List<String> rawCandidates = new ArrayList<>();
        addIfNonEmpty(rawCandidates, System.getProperty("java.io.tmpdir"));
        addIfNonEmpty(rawCandidates, System.getenv("TMPDIR"));
        addIfNonEmpty(rawCandidates, System.getenv("MOD_ANDROID_RUNTIME"));
        addWithParent(rawCandidates, System.getProperty("jna.tmpdir"));
        addWithParent(rawCandidates, System.getProperty("io.netty.native.workdir"));
        addWithParent(rawCandidates, System.getProperty("org.lwjgl.system.SharedLibraryExtractPath"));

        String ldPath = System.getenv("LD_LIBRARY_PATH");
        if (ldPath != null && !ldPath.isBlank()) {
            for (String entry : ldPath.split(File.pathSeparator)) {
                if (entry != null && !entry.isBlank()) {
                    rawCandidates.add(entry.trim());
                    try {
                        Path p = Path.of(entry.trim()).getParent();
                        if (p != null) rawCandidates.add(p.toString());
                    } catch (Throwable ignored) {}
                }
            }
        }

        for (String raw : rawCandidates) {
            try {
                Path candidate = Path.of(raw);
                if (!isAccessibleAndroidDir(candidate)) {
                    continue;
                }
                Files.createDirectories(candidate);
                if (!Files.isWritable(candidate)) {
                    continue;
                }
                Path testDir = candidate.resolve("e4all-natives");
                Files.createDirectories(testDir);
                if (Files.isWritable(testDir)) {
                    return candidate;
                }
            } catch (Throwable ignored) {}
        }
        return null;
    }

    private static void addIfNonEmpty(List<String> list, String value) {
        if (value != null && !value.isBlank()) {
            list.add(value.trim());
        }
    }

    private static void addWithParent(List<String> list, String value) {
        if (value != null && !value.isBlank()) {
            String trimmed = value.trim();
            try {
                Path p = Path.of(trimmed).getParent();
                if (p != null) list.add(p.toString());
            } catch (Throwable ignored) {}
            list.add(trimmed);
        }
    }

    public static boolean isAccessibleAndroidDir(Path path) {
        if (path == null) return false;
        String abs = path.toAbsolutePath().toString().replace('\\', '/');
        if (abs.length() >= 2 && abs.charAt(1) == ':') {
            abs = abs.substring(2);
        }
        if (abs.startsWith("/storage/") || abs.startsWith("/storage")
                || abs.startsWith("/sdcard/") || abs.startsWith("/sdcard")
                || abs.startsWith("/mnt/sdcard/") || abs.startsWith("/mnt/sdcard")
                || abs.startsWith("/mnt/user/")
                || abs.startsWith("/mnt/runtime/")
                || abs.startsWith("/mnt/media_rw/")) {
            return false;
        }
        if (!abs.startsWith("/data/") && !abs.startsWith("/data")
                && !abs.startsWith("/mnt/expand/") && !abs.startsWith("/mnt/expand")) {
            return false;
        }
        return true;
    }

    private static String sha256(Path path) throws Exception {
        MessageDigest digest = MessageDigest.getInstance("SHA-256");
        try (InputStream in = Files.newInputStream(path)) { byte[] b = new byte[16384]; int n; while ((n = in.read(b)) >= 0) digest.update(b, 0, n); }
        StringBuilder out = new StringBuilder(); for (byte b : digest.digest()) out.append(String.format("%02x", b & 255)); return out.toString();
    }

    private static void moveAtomic(Path source, Path target) throws Exception {
        Files.move(source, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
    }

    public static Path cacheDir(NativeFamily family, NativePlatform platform) {
        return cacheDir(family, platform.key() == null ? "unsupported-" + platform.os() + "-" + platform.arch() : platform.key());
    }

    public static Path loadDir(NativeFamily family, NativePlatform platform) {
        return loadDir(family, platform.key() == null ? "unsupported-" + platform.os() + "-" + platform.arch() : platform.key());
    }
    public static String lastError() { return lastError; }
    public static String lastHashResult() { return lastHashResult; }
    public static String lastHostResults() { return lastHostResults; }
    static void recordLoadError(Throwable error) { lastError = error.toString(); }

    public static String cacheHashStatus(NativeFamily family, NativePlatform platform) {
        if (!platform.isSupported() || !family.platformKeys().contains(platform.key())) return "unsupported platform";
        try {
            List<String> results = new ArrayList<>();
            List<String> names = family.artifactFilenames(platform.key());
            for (String filename : names) {
                String expected = expectedHash(family, platform.key(), filename, names.size() > 1);
                if (expected == null) return "no build-pinned SHA-256 embedded for " + filename;
                Path cache = cacheDir(family, platform.key()).resolve(filename);
                if (!Files.isRegularFile(cache)) results.add(filename + "=absent");
                else {
                    String actual = sha256(cache);
                    results.add(filename + (expected.equals(actual) ? "=matches" : "=mismatch") + " " + actual);
                }
            }
            return String.join(", ", results);
        } catch (Exception error) { return "check failed: " + error; }
    }

    public static String probeHosts(NativeFamily family, NativePlatform platform) {
        List<String> states = new ArrayList<>();
        try {
            NativeManifest manifest = fetchManifest(family);
            String manifestHost = new URL("https://github.com/" + family.releaseOwner() + "/e4all-natives/releases/download/"
                    + family.releaseTagPrefix() + family.nativeVersion() + "/" + family.manifestName()).getHost();
            states.add(manifestHost + "=reachable");
            NativeManifest.Artifact artifact = manifest.platforms.get(platform.key());
            if (artifact != null) {
                List<String> mirrorUrls = new ArrayList<>();
                for (NativeManifest.FileArtifact file : artifact.files) {
                    if (file.urls != null) {
                        mirrorUrls.addAll(file.urls);
                    }
                }
                List<CompletableFuture<String>> futures = new ArrayList<>(mirrorUrls.size());
                for (String raw : mirrorUrls) {
                    futures.add(CompletableFuture.supplyAsync(() -> probeHost(raw), PROBE_EXECUTOR));
                }
                try {
                    CompletableFuture.allOf(futures.toArray(new CompletableFuture[0]))
                            .get(PROBE_OVERALL_TIMEOUT_MS, TimeUnit.MILLISECONDS);
                } catch (Exception ignored) {
                }
                for (int i = 0; i < futures.size(); i++) {
                    CompletableFuture<String> future = futures.get(i);
                    if (future.isDone()) {
                        states.add(future.getNow("probe failed"));
                    } else {
                        String raw = mirrorUrls.get(i);
                        String host;
                        try { host = new URL(raw).getHost(); } catch (Exception ignored) { host = raw; }
                        states.add(host + "=unreachable(Timeout)");
                    }
                }
            } else {
                states.add("artifact host=manifest missing " + platform.key());
            }
        } catch (Exception error) {
            states.add("manifest host=unreachable(" + error.getClass().getSimpleName() + ")");
        }
        lastHostResults = String.join(", ", states);
        return lastHostResults;
    }

    public static String probeHost(String raw) {
        try {
            URL url = new URL(raw);
            HttpURLConnection connection = (HttpURLConnection) url.openConnection();
            connection.setConnectTimeout(PROBE_CONNECT_TIMEOUT_MS);
            connection.setReadTimeout(PROBE_READ_TIMEOUT_MS);
            connection.setInstanceFollowRedirects(true);
            connection.setRequestMethod("HEAD");
            try {
                int status = connection.getResponseCode();
                if ("https".equalsIgnoreCase(connection.getURL().getProtocol()) && status >= 200 && status < 400) return url.getHost() + "=reachable";
                return url.getHost() + "=unreachable(HTTP " + status + ")";
            } finally { connection.disconnect(); }
        } catch (Exception error) {
            String host;
            try { host = new java.net.URL(raw).getHost(); } catch (Exception ignored) { host = raw; }
            return host + "=unreachable(" + error.getClass().getSimpleName() + ")";
        }
    }

}
