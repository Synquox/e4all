package link.e4all.natives;

import link.e4all.AndroidDetector;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Locale;

public final class NativePlatform {
    public enum Libc {
        MSVC("msvc"),
        GLIBC("glibc"),
        MUSL("musl"),
        BIONIC("bionic"),
        DARWIN("darwin"),
        UNKNOWN("unknown");

        private final String display;

        Libc(String display) {
            this.display = display;
        }

        public String display() {
            return display;
        }
    }

    private final String os;
    private final String arch;
    private final String key;
    private final String extension;
    private final Libc libc;
    private final String unsupportedReason;

    private NativePlatform(String os, String arch, String key, String extension, Libc libc, String unsupportedReason) {
        this.os = os;
        this.arch = arch;
        this.key = key;
        this.extension = extension;
        this.libc = libc;
        this.unsupportedReason = unsupportedReason;
    }

    public static NativePlatform detect(String osName, String osArch) {
        return detect(osName, osArch, List.of(), false);
    }

    public static NativePlatform detect(String osName, String osArch, List<String> linuxLoaderHints, boolean alpineRelease) {
        String osValue = osName == null ? "" : osName.toLowerCase(Locale.ROOT);
        String archValue = osArch == null ? "" : osArch.toLowerCase(Locale.ROOT).replace('-', '_');
        String os;
        if (osValue.startsWith("windows")) os = "windows";
        else if (osValue.startsWith("mac") || osValue.startsWith("darwin")) os = "macos";
        else if (osValue.startsWith("linux")) os = "linux";
        else return new NativePlatform("unknown", normalizeArch(archValue), null, "bin", Libc.UNKNOWN,
                "unsupported operating system: " + (osName == null ? "unknown" : osName));

        Libc libc = detectLibc(os, linuxLoaderHints, alpineRelease);
        String arch = normalizeArch(archValue);
        if (!arch.equals("x86_64") && !arch.equals("aarch64")) {
            return new NativePlatform(os, arch, null, "bin", libc,
                    "unsupported CPU architecture: " + (osArch == null ? "unknown" : osArch) + " (bundled natives support x86_64 and aarch64 only)");
        }
        if (os.equals("linux") && libc != Libc.GLIBC) {
            return new NativePlatform(os, arch, null, "so", libc,
                    "unsupported Linux C library: " + libc.display() + " (bundled natives require glibc)");
        }
        String key = os + "-" + (arch.equals("x86_64") ? "x64" : "aarch64");
        String extension = os.equals("windows") ? "dll" : os.equals("macos") ? "dylib" : "so";
        return new NativePlatform(os, arch, key, extension, libc, null);
    }

    public static NativePlatform registered(String os, String arch, String key, String extension) {
        if (key == null || key.trim().isEmpty() || extension == null || extension.trim().isEmpty()) {
            throw new IllegalArgumentException("platform key and extension are required");
        }
        Libc libc = "android".equals(os) ? Libc.BIONIC : Libc.UNKNOWN;
        return new NativePlatform(os, arch, key, extension, libc, null);
    }

    public static NativePlatform unsupported(String os, String arch, Libc libc, String reason) {
        return new NativePlatform(os, arch, null, "bin", libc == null ? Libc.UNKNOWN : libc, reason);
    }

    private static String normalizeArch(String arch) {
        if (arch.equals("amd64") || arch.equals("x64") || arch.equals("x86_64") || arch.equals("x86-64")) return "x86_64";
        if (arch.equals("aarch64") || arch.equals("arm64")) return "aarch64";
        return arch.isEmpty() ? "unknown" : arch;
    }

    private static Libc detectLibc(String os, List<String> loaderHints, boolean alpineRelease) {
        if (os.equals("windows")) return Libc.MSVC;
        if (os.equals("macos")) return Libc.DARWIN;
        if (AndroidDetector.isAndroid()) return Libc.BIONIC;
        if (alpineRelease) return Libc.MUSL;
        if (loaderHints != null) {
            for (String hint : loaderHints) {
                if (hint != null) {
                    String lower = hint.toLowerCase(Locale.ROOT);
                    if (lower.contains("ld-musl")) return Libc.MUSL;
                    if (lower.contains("ld-linux") || lower.contains("ld.so")) return Libc.GLIBC;
                }
            }
        }
        try {
            if (Files.isRegularFile(Path.of("/etc/alpine-release"))) return Libc.MUSL;
            if (Files.isDirectory(Path.of("/lib"))) {
                try (var stream = Files.list(Path.of("/lib"))) {
                    if (stream.anyMatch(p -> p.getFileName().toString().startsWith("ld-musl-"))) return Libc.MUSL;
                }
            }
            if (Files.isRegularFile(Path.of("/lib64/ld-linux-x86-64.so.2"))
                    || Files.isRegularFile(Path.of("/lib64/ld-linux-aarch64.so.1"))
                    || Files.isRegularFile(Path.of("/lib/x86_64-linux-gnu/ld-linux-x86-64.so.2"))
                    || Files.isRegularFile(Path.of("/lib/aarch64-linux-gnu/ld-linux-aarch64.so.1"))) {
                return Libc.GLIBC;
            }
        } catch (Throwable ignored) {
        }
        return Libc.GLIBC;
    }

    public String os() { return os; }
    public String arch() { return arch; }
    public String key() { return key; }
    public Libc libc() { return libc; }
    public boolean isSupported() { return key != null; }
    public String extension() {
        return extension;
    }
    public String unsupportedReason() { return unsupportedReason; }

    @Override public String toString() {
        return os + "/" + arch + "/" + libc.display() + (key == null ? " (unsupported)" : " (" + key + ")");
    }
}
