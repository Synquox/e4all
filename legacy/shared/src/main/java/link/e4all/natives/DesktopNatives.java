package link.e4all.natives;

import link.e4mc.iroh.Native;
import org.tinylog.Logger;
import org.tinylog.TaggedLogger;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.PosixFilePermission;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.MessageDigest;
import java.util.Locale;
import java.util.Properties;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

public final class DesktopNatives {
    private static final TaggedLogger LOGGER = Logger.tag("e4all_legacy");
    private static final String RESOURCES_ROOT = "assets/e4all/natives/";
    private static final String MANIFEST_RESOURCE = RESOURCES_ROOT + "manifest.properties";
    private static final long MAX_LIBRARY_BYTES = 64L * 1024L * 1024L;
    private static final Set<PosixFilePermission> EXECUTABLE_PERMISSIONS =
            PosixFilePermissions.fromString("rwx------");

    private static volatile boolean loaded;
    private static volatile Path configuredConfigDir;
    private static volatile String lastError = "none";
    private static volatile String manifestVersion = "unknown";
    private static volatile String expectedSha256 = "";
    private static volatile CompletableFuture<Path> preparation;
    private static volatile Consumer<String> userNotifier;

    private DesktopNatives() {
    }

    public static synchronized void prepare(final Path configDir, final Consumer<String> notifier) {
        if (notifier != null) {
            userNotifier = notifier;
        }
        if (configDir != null) {
            configuredConfigDir = configDir;
        }
        if (preparation != null) {
            return;
        }
        final NativePlatform platform = platform();
        if (!platform.isSupported()) {
            lastError = "unsupported platform: " + platform;
            LOGGER.warn("e4all: {}", lastError);
            preparation = CompletableFuture.completedFuture(null);
            return;
        }
        preparation = CompletableFuture.supplyAsync(() -> {
            try {
                Path path = extractAndVerify(platform);
                load(path);
                lastError = "none";
                LOGGER.info("e4all: loaded native {} from {}", platform.key(), path);
                return path;
            } catch (Throwable error) {
                String summary = summarizeError(error);
                lastError = summary;
                loaded = false;
                NativeDownloader.recordLoadError(error);
                LOGGER.warn("e4all: {} native unavailable: {}", platform.key(), summary, error);
                notifyUser("§c[e4all]§r Native P2P library could not be loaded ("
                        + summary + "). Falling back to relay mode.");
                throw new CompletionException(error);
            }
        }, task -> {
            Thread thread = new Thread(task, "e4all-native-loader");
            thread.setDaemon(true);
            thread.start();
        });
    }

    public static boolean ensureIrohLoaded() {
        if (loaded || Native.isLoaded()) {
            loaded = true;
            return true;
        }
        NativePlatform platform = platform();
        if (!platform.isSupported()) {
            lastError = "unsupported platform: " + platform;
            return false;
        }
        if (preparation == null) {
            prepare(configuredConfigDir, null);
        }
        CompletableFuture<Path> prep = preparation;
        if (prep != null && !prep.isDone()) {
            try {
                prep.get(20, TimeUnit.SECONDS);
            } catch (Throwable t) {
                if (lastError == null || "none".equals(lastError)) {
                    lastError = summarizeError(t);
                }
            }
        }
        return loaded && Native.isLoaded();
    }

    public static boolean isLoaded() {
        return ensureIrohLoaded();
    }

    public static boolean requiresQuicheNative() {
        return false;
    }

    public static boolean hasQuicheNative() {
        return true;
    }

    public static boolean usesUpstreamLoader() {
        return false;
    }

    public static NativePlatform platform() {
        return NativePlatform.detect(
                System.getProperty("os.name", ""),
                System.getProperty("os.arch", "")
        );
    }

    public static Path cachePath(Path configDir) {
        Path base = configDir != null ? configDir : configuredConfigDir;
        if (base == null) {
            base = Paths.get(System.getProperty("user.home", "."), ".e4all");
        }
        NativePlatform platform = platform();
        if (!platform.isSupported()) {
            return base.toAbsolutePath().resolve("e4all").resolve("natives").resolve("unsupported");
        }
        return base.toAbsolutePath().resolve("e4all").resolve("natives")
                .resolve(currentManifestVersion()).resolve(platform.key());
    }

    public static String lastError() {
        Throwable nativeErr = Native.getLoadError();
        if (nativeErr != null) {
            return summarizeError(nativeErr);
        }
        String err = lastError;
        if (err != null && !err.isEmpty() && !"none".equals(err)) {
            return err;
        }
        return NativeDownloader.lastError();
    }

    public static void notifyUser(String message) {
        Consumer<String> notifier = userNotifier;
        if (notifier != null && message != null) {
            try {
                notifier.accept(message);
            } catch (Throwable ignored) {
            }
        }
    }

    private static Path extractAndVerify(NativePlatform platform) throws Exception {
        Properties manifest = loadManifest();
        String version = manifest.getProperty("version", "").trim();
        if (version.isEmpty() || "unknown".equals(version)) {
            throw new IOException("missing native manifest version");
        }
        manifestVersion = version;
        String filename = requiredSafeProperty(manifest, platform.key() + ".file");
        if (filename.contains("/") || filename.contains("\\") || filename.equals(".") || filename.equals("..")) {
            throw new SecurityException("unsafe native filename: " + filename);
        }
        expectedSha256 = requiredHash(manifest, platform.key() + ".sha256");
        String resource = RESOURCES_ROOT + platform.key() + "/" + filename;
        Path targetDir = extractionDir(platform);
        Files.createDirectories(targetDir);
        Path target = targetDir.resolve(filename);

        if (Files.isRegularFile(target)) {
            String existing = sha256(target);
            if (expectedSha256.equalsIgnoreCase(existing)) {
                makeExecutable(target);
                NativeDownloader.recordHashResult("verified sha256=" + existing);
                return target;
            }
            LOGGER.warn("e4all: cached native failed sha256 check, replacing: {}", target);
            Files.deleteIfExists(target);
        }

        InputStream source = DesktopNatives.class.getClassLoader().getResourceAsStream(resource);
        if (source == null) {
            source = DesktopNatives.class.getResourceAsStream("/" + resource);
        }
        if (source == null) {
            throw new IOException("missing native resource: " + resource);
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
                        throw new IOException("native too large: " + resource);
                    }
                    out.write(buffer, 0, read);
                    digest.update(buffer, 0, read);
                }
            }
            String actual = toHex(digest.digest());
            if (!expectedSha256.equalsIgnoreCase(actual)) {
                throw new SecurityException("sha256 mismatch for " + resource
                        + ": expected " + expectedSha256 + ", got " + actual);
            }
            makeExecutable(temp);
            try {
                Files.move(temp, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            } catch (Exception atomicFailure) {
                Files.move(temp, target, StandardCopyOption.REPLACE_EXISTING);
            }
            moved = true;
            makeExecutable(target);
            String extracted = sha256(target);
            if (!expectedSha256.equalsIgnoreCase(extracted)) {
                Files.deleteIfExists(target);
                throw new SecurityException("native changed after extraction");
            }
            NativeDownloader.recordHashResult("verified sha256=" + extracted);
            return target;
        } finally {
            if (!moved) {
                Files.deleteIfExists(temp);
            }
        }
    }

    private static void load(Path path) {
        String absolute = path.toAbsolutePath().toString();
        System.setProperty("link.e4all.native_path", absolute);
        System.setProperty("link.e4mc.dialtone.native_path", absolute);
        Native.ensureLoadedOrThrow();
        loaded = true;
    }

    private static Path extractionDir(NativePlatform platform) {
        Path base = configuredConfigDir;
        if (base == null) {
            base = Paths.get(System.getProperty("user.home", "."), ".e4all");
        }
        return base.toAbsolutePath().resolve("e4all").resolve("natives")
                .resolve(manifestVersion).resolve(platform.key());
    }

    private static String currentManifestVersion() {
        String version = manifestVersion;
        if (version != null && !version.isEmpty() && !"unknown".equals(version)) {
            return version;
        }
        try {
            Properties manifest = loadManifest();
            String loadedVersion = manifest.getProperty("version", "").trim();
            if (!loadedVersion.isEmpty()) {
                manifestVersion = loadedVersion;
                return loadedVersion;
            }
        } catch (Throwable ignored) {
        }
        return "unknown";
    }

    private static Properties loadManifest() throws IOException {
        InputStream in = DesktopNatives.class.getClassLoader().getResourceAsStream(MANIFEST_RESOURCE);
        if (in == null) {
            in = DesktopNatives.class.getResourceAsStream("/" + MANIFEST_RESOURCE);
        }
        if (in == null) {
            throw new IOException("missing native manifest: " + MANIFEST_RESOURCE);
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
            throw new IllegalArgumentException("missing manifest entry: " + key);
        }
        return value.trim();
    }

    private static String requiredHash(Properties properties, String key) {
        String value = requiredSafeProperty(properties, key).toLowerCase(Locale.ROOT);
        if (!value.matches("[0-9a-f]{64}")) {
            throw new IllegalArgumentException("invalid sha256 in manifest: " + key);
        }
        return value;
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
            while ((read = in.read(buffer)) >= 0) {
                digest.update(buffer, 0, read);
            }
        }
        return toHex(digest.digest());
    }

    private static String toHex(byte[] bytes) {
        StringBuilder out = new StringBuilder(bytes.length * 2);
        for (byte b : bytes) {
            out.append(String.format(Locale.ROOT, "%02x", b & 255));
        }
        return out.toString();
    }

    private static String summarizeError(Throwable t) {
        Throwable curr = t;
        while (curr.getCause() != null && (curr instanceof CompletionException
                || curr instanceof ExecutionException
                || curr instanceof java.lang.reflect.InvocationTargetException
                || curr.getMessage() == null)) {
            curr = curr.getCause();
        }
        String msg = curr.getMessage();
        return msg == null || msg.trim().isEmpty()
                ? curr.getClass().getSimpleName()
                : curr.getClass().getSimpleName() + ": " + msg;
    }
}
