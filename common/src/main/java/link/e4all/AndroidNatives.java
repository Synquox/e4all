package link.e4all;

import link.e4all.natives.BundledNatives;
import link.e4all.natives.NativePlatform;

import java.nio.file.Path;
import java.util.concurrent.CompletableFuture;

public final class AndroidNatives {
    private AndroidNatives() {}

    public static void prepare() {
        if (AndroidDetector.isAndroid()) {
            BundledNatives.prepare();
        }
    }

    public static boolean hasIrohNative() {
        return AndroidDetector.isAndroid() && BundledNatives.isLoaded();
    }

    public static CompletableFuture<Path> preparation() {
        return BundledNatives.preparation();
    }

    public static String lastError() {
        return BundledNatives.lastError();
    }

    public static NativePlatform platform() {
        return BundledNatives.platform();
    }

    public static Path cachePath() {
        return BundledNatives.cachePath();
    }

    public static Path loadPath() {
        return BundledNatives.loadedPath();
    }

    public static String hashStatus() {
        return BundledNatives.hashStatus();
    }

    public static void reportUnavailable() {
    }
}
