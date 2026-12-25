package link.e4all.natives;

import link.e4all.Agnos;
import link.e4all.AndroidDetector;
import link.e4all.AndroidPlatform;
import link.e4all.E4allClient;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.PosixFilePermission;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Properties;
import java.util.Set;
import java.util.concurrent.CompletableFuture;

// loads bundled iroh native lib from the jar, checks sha256 against manifest
public final class BundledNatives {
    public static final String RESOURCES_ROOT = "assets/e4all/natives/";
    public static final String MANIFEST_RESOURCE = RESOURCES_ROOT + "manifest.properties";
    private static final long MAX_LIBRARY_BYTES = 64L * 1024L * 1024L;
    private static final Set<PosixFilePermission> EXECUTABLE_PERMISSIONS =
            PosixFilePermissions.fromString("rwx------");

    private static final Object LOCK = new Object();
    private static CompletableFuture<Path> preparation;
    private static volatile boolean loaded;
    private static volatile Path loadedPath;
    private static volatile Path cachePath;
    private static volatile String lastError = "none";
    private static volatile String manifestVersion = "unknown";
    private static volatile String expectedSha256 = "";
    private static volatile String actualSha256 = "";
    private static volatile boolean userNotified;

    private BundledNatives() {}

    public static NativePlatform platform() {
        if (AndroidDetector.isAndroid()) {
            String abi = AndroidPlatform.abi();
            if (!AndroidPlatform.isSupported(abi)) {
                return NativePlatform.unsupported("android", abi, NativePlatform.Libc.BIONIC,
                        "unsupported Android ABI: " + abi + " (only arm64-v8a is bundled)");
            }
            return NativePlatform.registered("android", "aarch64", "android-arm64-v8a", "so");
        }
        return NativePlatform.detect(
                System.getProperty("os.name", ""),
                System.getProperty("os.arch", ""),
                linuxLoaderHints(),
                Files.isRegularFile(Path.of("/etc/alpine-release")));
    }

    private static List<String> linuxLoaderHints() {
        List<String> hints = new ArrayList<>();
        String osName = System.getProperty("os.name", "").toLowerCase(Locale.ROOT);
        if (!osName.startsWith("linux")) return hints;
        try {
            if (Files.isDirectory(Path.of("/lib"))) {
                try (var stream = Files.list(Path.of("/lib"))) {
                    stream.limit(64).forEach(p -> hints.add(p.getFileName().toString()));
                }
            }
        } catch (Throwable ignored) {
        }
        return hints;
    }

    public static synchronized void prepare() {
        if (preparation != null) return;
        boolean android = AndroidDetector.isAndroid();
        if (android && !AndroidPlatform.isSupported(AndroidPlatform.abi())) {
            lastError = "unsupported Android ABI: " + AndroidPlatform.abi() + "; only arm64-v8a (Bionic) is bundled";
            E4allClient.LOGGER.warn("e4all: {}", lastError);
            notifyOnce(android
                    ? MirrorText.androidUnsupported(AndroidPlatform.abi())
                    : MirrorText.desktopUnavailable());
            preparation = CompletableFuture.failedFuture(new UnsupportedOperationException(lastError));
            return;
        }
        NativePlatform platform = platform();
        if (!platform.isSupported()) {
            lastError = platform.unsupportedReason() == null
                    ? "unsupported platform: " + platform
                    : platform.unsupportedReason();
            E4allClient.LOGGER.warn("e4all: {} native unavailable: {}", android ? "Android" : "desktop", lastError);
            notifyOnce(android ? MirrorText.androidUnavailable() : MirrorText.desktopUnavailable());
            preparation = CompletableFuture.failedFuture(new UnsupportedOperationException(lastError));
            return;
        }
        preparation = CompletableFuture.supplyAsync(() -> {
            try {
                Path path = extractAndVerify(platform);
                load(path);
                lastError = "none";
                E4allClient.LOGGER.info("e4all: loaded bundled verified native {} (sha256 {}) from {}",
                        platform.key(), actualSha256, path);
                return path;
            } catch (Throwable error) {
                lastError = describe(error);
                loaded = false;
                E4allClient.LOGGER.warn("e4all: {} native unavailable: {}", platform.key(), lastError, error);
                notifyOnce(android ? MirrorText.androidUnavailable() : MirrorText.desktopUnavailable());
                throw new java.util.concurrent.CompletionException(error);
            }
        }, task -> {
            Thread thread = new Thread(task, "e4all-native-loader");
            thread.setDaemon(true);
            thread.start();
        });
    }

    public static boolean isLoaded() {
        if (loaded) return true;
        CompletableFuture<Path> prep = preparation;
        if (prep != null && !prep.isDone()) {
            try {
                prep.get(20, java.util.concurrent.TimeUnit.SECONDS);
            } catch (Throwable ignored) {
            }
        }
        return loaded;
    }

    public static CompletableFuture<Path> preparation() {
        return preparation;
    }

    public static Path loadedPath() {
        return loadedPath;
    }

    public static Path cachePath() {
        return cachePath;
    }

    public static String lastError() {
        return lastError;
    }

    public static String manifestVersion() {
        return manifestVersion;
    }

    public static String expectedSha256() {
        return expectedSha256;
    }

    public static String actualSha256() {
        return actualSha256;
    }

    public static String hashStatus() {
        if (expectedSha256.isEmpty()) return "manifest not checked";
        String actual = actualSha256;
        if (actual.isEmpty()) {
            Path path = loadedPath != null ? loadedPath : cachePath;
            if (path != null && Files.isRegularFile(path)) {
                try {
                    actual = sha256(path);
                } catch (Throwable error) {
                    return "hash check failed: " + error.getMessage();
                }
            }
        }
        if (actual.isEmpty()) return "not extracted yet (expected " + expectedSha256 + ")";
        return expectedSha256.equalsIgnoreCase(actual)
                ? "verified sha256=" + actual
                : "MISMATCH expected=" + expectedSha256 + " actual=" + actual;
    }

    public static String sourceDescription() {
        return "bundled in mod jar (" + MANIFEST_RESOURCE + "), SHA-256 verified before load; no runtime download";
    }

    private static Path extractAndVerify(NativePlatform platform) throws Exception {
        Properties manifest = loadManifest();
        manifestVersion = manifest.getProperty("version", "unknown").trim();
        if (manifestVersion.isEmpty() || manifestVersion.equals("unknown")) {
            throw new IOException("bundled native manifest is missing version");
        }
        String filename = requiredSafeProperty(manifest, platform.key() + ".file");
        if (filename.contains("/") || filename.contains("\\") || filename.equals(".") || filename.equals("..")) {
            throw new SecurityException("bundled native manifest has unsafe filename: " + filename);
        }
        expectedSha256 = requiredHash(manifest, platform.key() + ".sha256");
        String resource = RESOURCES_ROOT + platform.key() + "/" + filename;
        Path targetDir = extractionDir(platform);
        Files.createDirectories(targetDir);
        Path target = targetDir.resolve(filename);
        cachePath = target;

        if (Files.isRegularFile(target)) {
            String existing = sha256(target);
            if (expectedSha256.equalsIgnoreCase(existing)) {
                actualSha256 = existing;
                makeExecutable(target);
                return target;
            }
            E4allClient.LOGGER.warn("e4all: existing native at {} failed SHA-256 verification; replacing", target);
            Files.deleteIfExists(target);
        }

        InputStream source = BundledNatives.class.getClassLoader().getResourceAsStream(resource);
        if (source == null) {
            source = BundledNatives.class.getResourceAsStream("/" + resource);
        }
        if (source == null) {
            throw new IOException("bundled native resource is missing: " + resource
                    + " (the mod jar was not packaged with natives for " + platform.key() + ")");
        }
        String extension = filename.contains(".") ? filename.substring(filename.lastIndexOf('.')) : "." + platform.extension();
        Path temp = Files.createTempFile(targetDir, ".e4all-native-", extension);
        boolean moved = false;
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            byte[] buffer = new byte[65536];
            long total = 0;
            try (InputStream in = source; OutputStream out = Files.newOutputStream(temp)) {
                int read;
                while ((read = in.read(buffer)) >= 0) {
                    total += read;
                    if (total > MAX_LIBRARY_BYTES) {
                        throw new IOException("bundled native exceeds size limit: " + resource);
                    }
                    out.write(buffer, 0, read);
                    digest.update(buffer, 0, read);
                }
            }
            String actual = toHex(digest.digest());
            actualSha256 = actual;
            if (!expectedSha256.equalsIgnoreCase(actual)) {
                throw new SecurityException("bundled native SHA-256 mismatch for " + resource
                        + ": expected " + expectedSha256 + ", got " + actual + " (refusing to load)");
            }
            makeExecutable(temp);
            try {
                Files.move(temp, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            } catch (Exception atomicFailure) {
                Files.move(temp, target, StandardCopyOption.REPLACE_EXISTING);
            }
            moved = true;
            makeExecutable(target);
            actualSha256 = sha256(target);
            if (!expectedSha256.equalsIgnoreCase(actualSha256)) {
                Files.deleteIfExists(target);
                throw new SecurityException("native changed after extraction; refusing to load");
            }
            return target;
        } finally {
            if (!moved) Files.deleteIfExists(temp);
        }
    }

    private static void load(Path path) {
        String previous = System.getProperty("link.e4mc.dialtone.native_path");
        if (previous != null && !previous.equals(path.toAbsolutePath().toString())) {
            E4allClient.LOGGER.debug("e4all: ignoring legacy dialtone native path {}", previous);
        }
        System.setProperty("link.e4all.native_path", path.toAbsolutePath().toString());
        System.setProperty("link.e4mc.dialtone.native_path", path.toAbsolutePath().toString());
        System.load(path.toAbsolutePath().toString());
        loadedPath = path.toAbsolutePath();
        loaded = true;
    }

    private static Properties loadManifest() throws IOException {
        InputStream in = BundledNatives.class.getClassLoader().getResourceAsStream(MANIFEST_RESOURCE);
        if (in == null) {
            in = BundledNatives.class.getResourceAsStream("/" + MANIFEST_RESOURCE);
        }
        if (in == null) {
            throw new IOException("bundled native manifest is missing: " + MANIFEST_RESOURCE);
        }
        Properties properties = new Properties();
        try (InputStream stream = in) {
            properties.load(stream);
        }
        return properties;
    }

    private static String requiredSafeProperty(Properties properties, String key) {
        String value = properties.getProperty(key);
        if (value == null || value.trim().isEmpty()) {
            throw new IllegalArgumentException("bundled native manifest is missing " + key);
        }
        return value.trim();
    }

    private static String requiredHash(Properties properties, String key) {
        String value = requiredSafeProperty(properties, key).toLowerCase(Locale.ROOT);
        if (!value.matches("[0-9a-f]{64}")) {
            throw new IllegalArgumentException("bundled native manifest has invalid SHA-256 for " + key);
        }
        return value;
    }

    private static Path extractionDir(NativePlatform platform) throws IOException {
        Path base = null;
        try {
            base = Agnos.configDir();
        } catch (Throwable ignored) {
        }
        if (base == null) {
            base = Path.of(System.getProperty("user.home", "."), ".e4all");
        }
        if (AndroidDetector.isAndroid() && !isAccessibleAndroidDir(base)) {
            base = pickAndroidPrivateDir();
        }
        if (base == null) {
            throw new IOException("no accessible private directory for native extraction on Android");
        }
        return base.toAbsolutePath().resolve("e4all").resolve("natives")
                .resolve(manifestVersion).resolve(platform.key());
    }

    private static Path pickAndroidPrivateDir() {
        List<String> candidates = new ArrayList<>();
        addCandidate(candidates, System.getProperty("java.io.tmpdir"));
        addCandidate(candidates, System.getenv("TMPDIR"));
        addCandidate(candidates, System.getenv("MOD_ANDROID_RUNTIME"));
        addCandidate(candidates, System.getProperty("user.home"));
        for (String raw : candidates) {
            try {
                Path candidate = Path.of(raw);
                if (!isAccessibleAndroidDir(candidate)) continue;
                Files.createDirectories(candidate);
                if (Files.isWritable(candidate)) return candidate;
            } catch (Throwable ignored) {
            }
        }
        return null;
    }

    private static void addCandidate(List<String> list, String value) {
        if (value != null && !value.isBlank()) list.add(value.trim());
    }

    public static boolean isAccessibleAndroidDir(Path path) {
        if (path == null) return false;
        String abs = path.toAbsolutePath().toString().replace('\\', '/');
        if (abs.length() >= 2 && abs.charAt(1) == ':') abs = abs.substring(2);
        if (abs.startsWith("/storage/") || abs.startsWith("/storage")
                || abs.startsWith("/sdcard/") || abs.startsWith("/sdcard")
                || abs.startsWith("/mnt/sdcard/") || abs.startsWith("/mnt/sdcard")
                || abs.startsWith("/mnt/user/") || abs.startsWith("/mnt/runtime/")
                || abs.startsWith("/mnt/media_rw/")) {
            return false;
        }
        return abs.startsWith("/data/") || abs.startsWith("/data")
                || abs.startsWith("/mnt/expand/") || abs.startsWith("/mnt/expand");
    }

    private static void makeExecutable(Path path) {
        try {
            Files.setPosixFilePermissions(path, EXECUTABLE_PERMISSIONS);
        } catch (UnsupportedOperationException | IOException ignored) {
        }
        try {
            path.toFile().setExecutable(true, true);
            path.toFile().setReadable(true, true);
        } catch (Throwable ignored) {
        }
    }

    private static String sha256(Path path) throws Exception {
        MessageDigest digest = MessageDigest.getInstance("SHA-256");
        try (InputStream in = Files.newInputStream(path)) {
            byte[] buffer = new byte[65536];
            int read;
            while ((read = in.read(buffer)) >= 0) digest.update(buffer, 0, read);
        }
        return toHex(digest.digest());
    }

    private static String toHex(byte[] bytes) {
        StringBuilder out = new StringBuilder(bytes.length * 2);
        for (byte b : bytes) out.append(String.format("%02x", b & 255));
        return out.toString();
    }

    private static String describe(Throwable error) {
        Throwable cause = error;
        while (cause.getCause() != null && (cause instanceof java.util.concurrent.CompletionException
                || cause instanceof java.lang.reflect.InvocationTargetException)) {
            cause = cause.getCause();
        }
        String message = cause.getMessage();
        return cause.getClass().getSimpleName() + (message == null || message.isBlank() ? "" : ": " + message);
    }

    public static boolean isPolicyBlocked() {
        String err = lastError;
        if (err == null || err.isEmpty() || err.equals("none")) return false;
        String lower = err.toLowerCase(Locale.ROOT);
        return lower.contains("application control")
                || lower.contains("anwendungssteuerungsrichtlinie")
                || lower.contains("code integrity")
                || lower.contains("device guard")
                || lower.contains("applocker")
                || lower.contains("app locker");
    }

    public static void notifyUnavailable() {
        if (loaded) return;
        boolean android = AndroidDetector.isAndroid();
        if (android && !AndroidPlatform.isSupported(AndroidPlatform.abi())) {
            notifyOnce(MirrorText.androidUnsupported(AndroidPlatform.abi()));
        } else if (android) {
            notifyOnce(MirrorText.androidUnavailable());
        } else if (isPolicyBlocked()) {
            notifyOnce(link.e4all.Mirror.literal(
                    "e4all: Windows Application Control / Smart App Control blocked the unsigned native library. "
                            + "Direct P2P hosting is disabled. Run /e4all doctor for details."));
        } else {
            notifyOnce(MirrorText.desktopUnavailable());
        }
    }

    private static void notifyOnce(net.minecraft.network.chat.Component message) {
        if (userNotified) return;
        try {
            if (link.e4all.Agnos.isClient() && link.e4all.Mirror.isInWorld()) {
                userNotified = true;
                link.e4all.Mirror.addMessage(message);
            }
        } catch (Throwable ignored) {
        }
    }

    private static final class MirrorText {
        static net.minecraft.network.chat.Component desktopUnavailable() {
            return link.e4all.Mirror.translatable("text.e4all_minecraft.desktop.nativesUnavailable");
        }

        static net.minecraft.network.chat.Component androidUnavailable() {
            return link.e4all.Mirror.translatable("text.e4all_minecraft.android.nativesUnavailable");
        }

        static net.minecraft.network.chat.Component androidUnsupported(String abi) {
            return link.e4all.Mirror.translatable("text.e4all_minecraft.android.unsupportedAbi", abi);
        }
    }
}
