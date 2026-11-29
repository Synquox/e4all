package link.e4all;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.File;
import java.util.Collections;
import java.util.Map;

public final class AndroidDetector {
    private static final Logger LOGGER = LoggerFactory.getLogger(E4allClient.MOD_ID);

    private static volatile DetectionResult cachedResult;

    private AndroidDetector() {}

    public static final class DetectionResult {
        private final boolean android;
        private final String reason;

        DetectionResult(boolean android, String reason) {
            this.android = android;
            this.reason = reason;
        }

        public boolean isAndroid() {
            return android;
        }

        public String reason() {
            return reason;
        }

        @Override
        public String toString() {
            return "DetectionResult{android=" + android + ", reason='" + reason + "'}";
        }
    }

    public static DetectionResult detect() {
        DetectionResult result = cachedResult;
        if (result != null) {
            return result;
        }
        result = performDetection();
        cachedResult = result;
        if (result.isAndroid()) {
            LOGGER.warn("e4all: Android detected ({}). Native QUIC/Iroh might not work.", result.reason());
        } else {
            LOGGER.debug("e4all: Not running on Android ({})", result.reason());
        }
        return result;
    }

    public static boolean isAndroid() {
        return detect().isAndroid();
    }

    private static DetectionResult performDetection() {
        Map<String, String> env;
        try { env = System.getenv(); }
        catch (SecurityException ignored) { env = Collections.emptyMap(); }
        boolean androidFiles = new File("/system/build.prop").exists()
                || new File("/system/lib64/libc.so").exists()
                || new File("/system/lib/libc.so").exists()
                || new File("/system/bin/linker64").exists()
                || new File("/system/bin/linker").exists();
        boolean androidClass = hasAndroidBuildClass();
        try {
            return detectSignals(System.getProperty("os.name", ""), System.getProperty("os.version", ""),
                    System.getProperty("java.vm.name", ""), System.getProperty("java.runtime.name", ""),
                    System.getProperty("pojav.path.minecraft", ""), env, androidFiles, androidClass);
        } catch (SecurityException ignored) {}
        return new DetectionResult(false, "system properties unavailable");
    }

    static DetectionResult detectSignals(String osName, String osVersion, String vmName, String runtimeName,
                                         String pojavMinecraftPath, Map<String, String> env,
                                         boolean androidFiles, boolean androidClass) {
        String vm = lower(vmName);
        if (vm.contains("dalvik") || vm.equals("art") || vm.startsWith("art ")) {
            return new DetectionResult(true, "java.vm.name identifies Dalvik/ART: " + vmName);
        }
        if (lower(runtimeName).contains("android")) return new DetectionResult(true, "java.runtime.name identifies Android: " + runtimeName);
        if (lower(osVersion).startsWith("android")) return new DetectionResult(true, "os.version identifies Android: " + osVersion);
        if (androidClass) return new DetectionResult(true, "android.os.Build class is available");
        if (env != null && (nonEmpty(env.get("POJAV_LAUNCHER")) || nonEmpty(env.get("POJAV_NATIVEDIR")))) {
            return new DetectionResult(true, "Pojav launcher environment is present");
        }
        if (nonEmpty(pojavMinecraftPath)) return new DetectionResult(true, "pojav.path.minecraft system property is present");
        if (env != null && (nonEmpty(env.get("ANDROID_ROOT")) || nonEmpty(env.get("ANDROID_DATA"))
                || nonEmpty(env.get("ANDROID_RUNTIME_ROOT")))) return new DetectionResult(true, "Android runtime environment is present");
        if (androidFiles) return new DetectionResult(true, "Android system files or Bionic linker are present");
        return new DetectionResult(false, "no Android indicators found (os.name=" + osName + ")");
    }

    private static boolean hasAndroidBuildClass() {
        try { Class.forName("android.os.Build", false, ClassLoader.getSystemClassLoader()); return true; }
        catch (Throwable ignored) { }
        try {
            ClassLoader loader = Thread.currentThread().getContextClassLoader();
            if (loader != null) { Class.forName("android.os.Build", false, loader); return true; }
        } catch (Throwable ignored) { }
        return false;
    }

    private static String lower(String value) { return value == null ? "" : value.toLowerCase(java.util.Locale.ROOT); }
    private static boolean nonEmpty(String value) { return value != null && !value.trim().isEmpty(); }
}
