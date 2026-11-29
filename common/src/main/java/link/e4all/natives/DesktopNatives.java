package link.e4all.natives;

import link.e4all.E4allClient;
import link.e4all.Mirror;
import dev.dirs.ProjectDirectories;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.concurrent.CompletableFuture;

public final class DesktopNatives {
    private static volatile boolean loaded;
    private static volatile boolean quicheLoaded;
    private static volatile CompletableFuture<Path> preparation;

    private DesktopNatives() {}

    public static synchronized void prepare() {
        if (link.e4all.AndroidDetector.isAndroid() || preparation != null) return;
        NativePlatform platform = platform();
        if (usesUpstreamLoader()) {
            preparation = CompletableFuture.completedFuture(null);
            return;
        }
        preparation = NativeDownloader.prepareFiles(DesktopNativeFamily.INSTANCE, platform).thenApply(files -> {
            try {
                String quicheName = DesktopNativeFamily.INSTANCE.quicheFilename(platform.key());
                if (quicheName != null) {
                    Path quiche = files.get(quicheName);
                    if (quiche == null) throw new IllegalStateException("Desktop manifest did not provide " + quicheName);
                    Path loadPath = stageQuicheForLoad(quiche);
                    System.setProperty("link.e4mc.native_path", loadPath.toAbsolutePath().toString());
                    quicheLoaded = true;
                    E4allClient.LOGGER.info("e4all: verified QUIC native for {} at {}", platform, loadPath);
                }
                String irohName = DesktopNativeFamily.INSTANCE.artifactFilename(platform.key());
                Path path = files.get(irohName);
                if (path == null) throw new IllegalStateException("Desktop manifest did not provide " + irohName);
                System.setProperty("link.e4mc.dialtone.native_path", path.toAbsolutePath().toString());
                System.load(path.toAbsolutePath().toString());
                loaded = true;
                E4allClient.LOGGER.info("e4all: loaded verified iroh native for {}", platform);
                return path;
            } catch (Throwable error) {
                NativeDownloader.recordLoadError(error);
                throw new java.util.concurrent.CompletionException(error);
            }
        }).whenComplete((path, failure) -> {
            if (failure != null) Mirror.addMessage(Mirror.translatable("text.e4all_minecraft.desktop.nativesUnavailable"));
        });
    }

    public static boolean requiresQuicheNative() {
        if (link.e4all.AndroidDetector.isAndroid()) return false;
        NativePlatform platform = platform();
        return platform.isSupported() && DesktopNativeFamily.INSTANCE.quicheFilename(platform.key()) != null;
    }

    public static boolean hasQuicheNative() {
        if (!requiresQuicheNative()) return true;
        if (quicheLoaded) return true;
        CompletableFuture<Path> prep = preparation;
        if (prep != null && !prep.isDone()) {
            try {
                prep.get(20, java.util.concurrent.TimeUnit.SECONDS);
            } catch (Throwable ignored) {}
        }
        return quicheLoaded;
    }

    public static boolean isLoaded() {
        if (loaded) return true;
        if (usesUpstreamLoader()) {
            // For x86_64, iroh-java uses the upstream class loader; check that it actually loaded.
            try {
                Class.forName("link.e4mc.iroh.Native");
                return true;
            } catch (ClassNotFoundException ignored) {
                return false;
            }
        }
        CompletableFuture<Path> prep = preparation;
        if (prep != null && !prep.isDone()) {
            try {
                prep.get(20, java.util.concurrent.TimeUnit.SECONDS);
            } catch (Throwable ignored) {}
        }
        return loaded;
    }
    public static boolean usesUpstreamLoader() {
        if (link.e4all.AndroidDetector.isAndroid()) return false;
        NativePlatform platform = platform();
        return platform.isSupported() && "x86_64".equals(platform.arch());
    }
    public static boolean usesGithubLoader() {
        if (link.e4all.AndroidDetector.isAndroid()) return false;
        NativePlatform platform = platform();
        return platform.isSupported() && "aarch64".equals(platform.arch());
    }
    public static Path cachePath() {
        if (usesUpstreamLoader()) {
            try {
                String dir = ProjectDirectories.from("link", "e4mc", "e4mc").cacheDir;
                if (dir != null && !dir.isEmpty()) return java.nio.file.Paths.get(dir);
                return java.nio.file.Paths.get(System.getProperty("user.home", "."), ".e4mc_cache");
            } catch (Throwable ignored) {
                return java.nio.file.Paths.get(System.getProperty("user.home", "."), ".e4mc_cache");
            }
        }
        return NativeDownloader.cacheDir(DesktopNativeFamily.INSTANCE, platform());
    }
    public static NativePlatform platform() {
        if (link.e4all.AndroidDetector.isAndroid()) {
            return NativePlatform.registered("android", link.e4all.AndroidPlatform.arch(),
                    "android-" + link.e4all.AndroidPlatform.abi(), "so");
        }
        return NativePlatform.detect(System.getProperty("os.name", ""), System.getProperty("os.arch", ""));
    }
    static Path stageQuicheForLoad(Path verifiedQuiche) throws java.io.IOException {
        // netty_jni_util's JNI_OnLoad requires the DLL filename to start with "netty_quiche".
        Path target = verifiedQuiche.resolveSibling("netty_quiche_windows_aarch_64_74.dll");
        long expectedSize = Files.size(verifiedQuiche);
        if (!Files.isRegularFile(target) || Files.size(target) != expectedSize) {
            Files.copy(verifiedQuiche, target, StandardCopyOption.REPLACE_EXISTING);
        }
        return target.toAbsolutePath();
    }

    public static CompletableFuture<Path> preparation() { return preparation; }
}
