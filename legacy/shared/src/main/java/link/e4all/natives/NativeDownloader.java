package link.e4all.natives;

import org.tinylog.Logger;
import org.tinylog.TaggedLogger;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Properties;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;

public final class NativeDownloader {
    private static final TaggedLogger LOGGER = Logger.tag("e4all_legacy");
    private static final int CONNECT_TIMEOUT_MS = 5000;
    private static final int READ_TIMEOUT_MS = 10000;

    private static volatile String lastError = "none";
    private static volatile String lastHashResult = "not checked";
    private static volatile String lastHostResults = "not checked";

    private NativeDownloader() {
    }

    public static CompletableFuture<Map<String, Path>> prepareFiles(
            final Path configDir,
            final NativeFamily family,
            final NativePlatform platform) {
        return CompletableFuture.supplyAsync(() -> {
            try {
                Map<String, Path> files = acquire(configDir, family, platform);
                lastError = "none";
                return files;
            } catch (Throwable failure) {
                lastError = failure.toString();
                LOGGER.warn("e4all: {} native unavailable: {}", family.id(), failure.toString());
                throw new CompletionException(failure);
            }
        }, task -> {
            Thread thread = new Thread(task, "e4all-native-download");
            thread.setDaemon(true);
            thread.start();
        });
    }

    private static Map<String, Path> acquire(Path configDir, NativeFamily family, NativePlatform platform) throws Exception {
        if (!platform.isSupported() || !family.platformKeys().contains(platform.key())) {
            throw new IllegalStateException("Unsupported native platform: " + platform);
        }
        Path cacheDir = cacheDir(configDir, family, platform.key());
        Files.createDirectories(cacheDir);
        Path loadDir = Files.createTempDirectory("e4all_natives_");
        loadDir.toFile().deleteOnExit();

        List<String> registeredNames = family.artifactFilenames(platform.key());
        Map<String, Path> ready = new LinkedHashMap<String, Path>();
        List<String> cachedStates = new ArrayList<String>();
        boolean completeCache = true;
        for (String filename : registeredNames) {
            String expectedHash = expectedHash(family, platform.key(), filename, registeredNames.size() > 1);
            if (expectedHash == null) {
                throw new IllegalStateException("No build-pinned SHA-256 is embedded for " + platform.key() + "/" + filename);
            }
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
        if (!family.nativeVersion().equals(manifest.nativeVersion)) {
            throw new IllegalStateException("manifest nativeVersion mismatch");
        }
        NativeManifest.Artifact artifact = manifest.platforms.get(platform.key());
        if (artifact == null) {
            throw new IllegalStateException("manifest has no entry for " + platform.key());
        }
        List<String> manifestNames = new ArrayList<String>();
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

        List<String> hashStates = new ArrayList<String>();
        List<String> hostStates = new ArrayList<String>();
        Exception last = null;
        for (NativeManifest.FileArtifact file : artifact.files) {
            String filename = file.name == null ? family.artifactFilename(platform.key()) : file.name;
            String expectedHash = expectedHash(family, platform.key(), filename, artifact.files.size() > 1);
            if (expectedHash == null) {
                throw new IllegalStateException("No build-pinned SHA-256 is embedded for " + platform.key() + "/" + filename);
            }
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
                        if (Files.size(temp) != file.size) {
                            throw new IllegalStateException("size mismatch from " + mirror);
                        }
                        String actual = sha256(temp);
                        if (!expectedHash.equals(actual)) {
                            throw new SecurityException("SHA-256 mismatch from " + mirror);
                        }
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
                if (ready.containsKey(filename)) {
                    break;
                }
            }
            if (!ready.containsKey(filename)) {
                break;
            }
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
        try {
            download(url, temp, 1024L * 1024L);
            return NativeManifest.parse(new String(Files.readAllBytes(temp), StandardCharsets.UTF_8));
        } finally {
            Files.deleteIfExists(temp);
        }
    }

    private static String expectedHash(NativeFamily family, String key, String filename, boolean multiFile) throws Exception {
        Properties hashes = new Properties();
        try (InputStream in = NativeDownloader.class.getResourceAsStream("/e4all-native-hashes.properties")) {
            if (in == null) {
                return null;
            }
            hashes.load(in);
        }
        String property = multiFile ? family.id() + "." + key + "." + filename : family.id() + "." + key;
        String hash = hashes.getProperty(property, "").trim().toLowerCase(Locale.ROOT);
        if (hash.isEmpty() && !multiFile) {
            hash = hashes.getProperty(family.id() + "." + key + "." + filename, "").trim().toLowerCase(Locale.ROOT);
        }
        return hash.matches("[0-9a-f]{64}") ? hash : null;
    }

    private static void download(String raw, Path target, long maxBytes) throws Exception {
        String current = raw;
        for (int redirect = 0; redirect < 6; redirect++) {
            URL url = new URL(current);
            if (!"https".equalsIgnoreCase(url.getProtocol())) {
                throw new SecurityException("HTTPS required");
            }
            HttpURLConnection connection = (HttpURLConnection) url.openConnection();
            connection.setConnectTimeout(CONNECT_TIMEOUT_MS);
            connection.setReadTimeout(READ_TIMEOUT_MS);
            connection.setInstanceFollowRedirects(false);
            try {
                int status = connection.getResponseCode();
                if (status >= 300 && status < 400) {
                    String location = connection.getHeaderField("Location");
                    if (location == null || location.trim().isEmpty()) {
                        throw new IOException("HTTP " + status + " missing Location");
                    }
                    URL next = new URL(url, location);
                    if (!"https".equalsIgnoreCase(next.getProtocol())) {
                        throw new SecurityException("redirected to non-HTTPS URL");
                    }
                    current = next.toString();
                    continue;
                }
                if (status < 200 || status >= 300) {
                    throw new IOException("HTTP " + status);
                }
                try (InputStream in = connection.getInputStream();
                     OutputStream out = Files.newOutputStream(target)) {
                    copyBounded(in, out, maxBytes);
                }
                return;
            } finally {
                connection.disconnect();
            }
        }
        throw new IOException("Too many redirects while downloading " + raw);
    }

    private static void copyBounded(InputStream in, OutputStream out, long maxBytes) throws IOException {
        byte[] buffer = new byte[16384];
        int read;
        long total = 0;
        while ((read = in.read(buffer)) >= 0) {
            total += read;
            if (total > maxBytes) {
                throw new IOException("download exceeds size limit");
            }
            out.write(buffer, 0, read);
        }
    }

    private static Path copyForLoad(Path cached, Path dir, String filename, String expectedHash) throws Exception {
        Path target = dir.resolve(filename);
        target.toFile().deleteOnExit();
        Files.copy(cached, target, StandardCopyOption.REPLACE_EXISTING);
        if (!expectedHash.equals(sha256(target))) {
            throw new SecurityException("load copy failed SHA-256 verification");
        }
        try {
            Files.setPosixFilePermissions(target, java.nio.file.attribute.PosixFilePermissions.fromString("rwxr-xr-x"));
        } catch (UnsupportedOperationException ignored) {
        }
        return target.toAbsolutePath();
    }

    public static Path cacheDir(Path configDir, NativeFamily family, String key) {
        return configDir.resolve("e4all").resolve("natives").resolve(family.nativeVersion()).resolve(key);
    }

    public static Path cacheDir(Path configDir, NativeFamily family, NativePlatform platform) {
        return cacheDir(configDir, family,
                platform.key() == null ? "unsupported-" + platform.os() + "-" + platform.arch() : platform.key());
    }

    private static String sha256(Path path) throws Exception {
        MessageDigest digest = MessageDigest.getInstance("SHA-256");
        try (InputStream in = Files.newInputStream(path)) {
            byte[] b = new byte[16384];
            int n;
            while ((n = in.read(b)) >= 0) {
                digest.update(b, 0, n);
            }
        }
        StringBuilder out = new StringBuilder();
        for (byte b : digest.digest()) {
            out.append(String.format(Locale.ROOT, "%02x", b & 255));
        }
        return out.toString();
    }

    private static void moveAtomic(Path source, Path target) throws Exception {
        try {
            Files.move(source, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        } catch (IOException ignored) {
            Files.move(source, target, StandardCopyOption.REPLACE_EXISTING);
        }
    }

    public static String lastError() {
        return lastError;
    }

    public static String lastHashResult() {
        return lastHashResult;
    }

    public static String lastHostResults() {
        return lastHostResults;
    }

    public static void recordLoadError(Throwable error) {
        if (error != null) {
            lastError = error.toString();
        }
    }

    public static void recordHashResult(String result) {
        if (result != null) {
            lastHashResult = result;
        }
    }
}
