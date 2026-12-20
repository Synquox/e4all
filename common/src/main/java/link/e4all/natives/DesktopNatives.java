package link.e4all.natives;

import java.nio.file.Path;
import java.util.concurrent.CompletableFuture;

public final class DesktopNatives {
    private DesktopNatives() {}

    public static void prepare() {
        BundledNatives.prepare();
    }

    public static boolean isLoaded() {
        return !link.e4all.AndroidDetector.isAndroid() && BundledNatives.isLoaded();
    }

    public static CompletableFuture<Path> preparation() {
        return BundledNatives.preparation();
    }

    public static NativePlatform platform() {
        return BundledNatives.platform();
    }

    public static java.nio.file.Path cachePath() {
        return BundledNatives.cachePath();
    }

    public static java.nio.file.Path loadPath() {
        return BundledNatives.loadedPath();
    }

    public static String lastError() {
        return BundledNatives.lastError();
    }

    public static String hashStatus() {
        return BundledNatives.hashStatus();
    }
}
