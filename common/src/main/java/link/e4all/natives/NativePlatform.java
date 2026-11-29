package link.e4all.natives;

import java.util.Locale;

public final class NativePlatform {
    private final String os;
    private final String arch;
    private final String key;
    private final String extension;

    private NativePlatform(String os, String arch, String key, String extension) {
        this.os = os;
        this.arch = arch;
        this.key = key;
        this.extension = extension;
    }

    public static NativePlatform detect(String osName, String osArch) {
        String osValue = osName == null ? "" : osName.toLowerCase(Locale.ROOT);
        String archValue = osArch == null ? "" : osArch.toLowerCase(Locale.ROOT).replace('-', '_');
        String os;
        if (osValue.startsWith("windows")) os = "windows";
        else if (osValue.startsWith("mac") || osValue.startsWith("darwin")) os = "macos";
        else if (osValue.startsWith("linux")) os = "linux";
        else return new NativePlatform("unknown", normalizeArch(archValue), null, "bin");

        String arch = normalizeArch(archValue);
        if (arch.equals("x86_64") || arch.equals("aarch64")) {
            return new NativePlatform(os, arch, os + "-" + (arch.equals("x86_64") ? "x64" : "aarch64"),
                    os.equals("windows") ? "dll" : os.equals("macos") ? "dylib" : "so");
        }
        return new NativePlatform(os, arch, null, os.equals("windows") ? "dll" : os.equals("macos") ? "dylib" : "so");
    }

    public static NativePlatform registered(String os, String arch, String key, String extension) {
        if (key == null || key.trim().isEmpty() || extension == null || extension.trim().isEmpty()) {
            throw new IllegalArgumentException("platform key and extension are required");
        }
        return new NativePlatform(os, arch, key, extension);
    }

    private static String normalizeArch(String arch) {
        if (arch.equals("amd64") || arch.equals("x64") || arch.equals("x86_64") || arch.equals("x86-64")) return "x86_64";
        if (arch.equals("aarch64") || arch.equals("arm64")) return "aarch64";
        return arch.isEmpty() ? "unknown" : arch;
    }

    public String os() { return os; }
    public String arch() { return arch; }
    public String key() { return key; }
    public boolean isSupported() { return key != null; }
    public String extension() {
        return extension;
    }

    @Override public String toString() { return os + "/" + arch + (key == null ? " (unsupported)" : " (" + key + ")"); }
}
