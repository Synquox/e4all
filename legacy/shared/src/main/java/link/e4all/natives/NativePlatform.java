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
        if (osValue.startsWith("windows")) {
            os = "windows";
        } else if (osValue.startsWith("mac") || osValue.startsWith("darwin")) {
            os = "macos";
        } else if (osValue.startsWith("linux")) {
            os = "linux";
        } else {
            return new NativePlatform("unknown", normalizeArch(archValue), null, "bin");
        }

        String arch = normalizeArch(archValue);
        String ext = "windows".equals(os) ? "dll" : "macos".equals(os) ? "dylib" : "so";
        if ("x86_64".equals(arch) || "aarch64".equals(arch)) {
            return new NativePlatform(os, arch, os + "-" + ("x86_64".equals(arch) ? "x64" : "aarch64"), ext);
        }
        return new NativePlatform(os, arch, null, ext);
    }

    private static String normalizeArch(String arch) {
        if ("amd64".equals(arch) || "x64".equals(arch) || "x86_64".equals(arch) || "x86-64".equals(arch)) {
            return "x86_64";
        }
        if ("aarch64".equals(arch) || "arm64".equals(arch)) {
            return "aarch64";
        }
        return arch.isEmpty() ? "unknown" : arch;
    }

    public String os() {
        return os;
    }

    public String arch() {
        return arch;
    }

    public String key() {
        return key;
    }

    public boolean isSupported() {
        return key != null;
    }

    public String extension() {
        return extension;
    }

    @Override
    public String toString() {
        return os + "/" + arch + (key == null ? " (unsupported)" : " (" + key + ")");
    }
}
