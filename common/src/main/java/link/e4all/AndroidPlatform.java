package link.e4all;

import java.util.Locale;

public final class AndroidPlatform {
    private AndroidPlatform() {}

    public static String abi() {
        return abi(System.getProperty("os.arch", ""));
    }

    public static String arch() { return abi(); }

    public static String abi(String osArch) {
        String arch = osArch == null ? "" : osArch.trim().toLowerCase(Locale.ROOT).replace('-', '_');
        if (arch.equals("aarch64") || arch.equals("arm64") || arch.equals("arm64_v8a")
                || arch.equals("armv8") || arch.equals("armv8l")) return "arm64-v8a";
        if (arch.equals("x86_64") || arch.equals("amd64") || arch.equals("x64")) return "x86_64";
        if (arch.equals("arm") || arch.equals("armv7") || arch.equals("armv7l") || arch.equals("armeabi_v7a")) return "armeabi-v7a";
        if (arch.equals("x86") || arch.equals("i686") || arch.equals("i386")) return "x86";
        return arch.isEmpty() ? "unknown" : arch;
    }

    public static boolean isSupported(String abi) {
        return "arm64-v8a".equals(abi);
    }
}
