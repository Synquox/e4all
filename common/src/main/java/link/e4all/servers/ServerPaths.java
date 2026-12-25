package link.e4all.servers;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonElement;
import com.google.gson.JsonParser;
import link.e4all.Agnos;
import link.e4all.E4allClient;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.PosixFilePermission;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.EnumSet;
import java.util.Locale;

public final class ServerPaths {
    private static final Gson GSON = new GsonBuilder().setPrettyPrinting().disableHtmlEscaping().create();

    private ServerPaths() {}

    public static Path rootDir() {
        // optional override (used by tests too)
        String override = System.getProperty("e4all.configDir");
        Path base;
        if (override != null && !override.isBlank()) {
            base = Path.of(override);
        } else {
            base = Agnos.configDir();
        }
        Path root = base.resolve("e4all");
        try {
            Files.createDirectories(root);
        } catch (Throwable ignored) {
        }
        return root;
    }

    public static Path file(String name) {
        return rootDir().resolve(name);
    }

    public static Path vaultDir() {
        Path dir = rootDir().resolve("vault");
        try {
            Files.createDirectories(dir);
        } catch (Throwable ignored) {
        }
        return dir;
    }

    public static Gson gson() {
        return GSON;
    }

    public static JsonElement readJson(Path path) {
        try {
            if (!Files.isRegularFile(path)) {
                return null;
            }
            String text = Files.readString(path, StandardCharsets.UTF_8);
            if (text.isBlank()) {
                return null;
            }
            return JsonParser.parseString(text);
        } catch (Throwable t) {
            E4allClient.LOGGER.warn("e4all: could not read {}: {}", path.getFileName(), t.getMessage());
            return null;
        }
    }

    public static void writeJson(Path path, JsonElement element) {
        try {
            Files.createDirectories(path.getParent());
            Path tmp = path.resolveSibling(path.getFileName().toString() + ".tmp");
            String text = GSON.toJson(element);
            Files.writeString(tmp, text, StandardCharsets.UTF_8);
            restrictPermissions(tmp);
            try {
                Files.move(tmp, path, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
            } catch (Throwable atomicFailure) {
                Files.move(tmp, path, StandardCopyOption.REPLACE_EXISTING);
            }
        } catch (Throwable t) {
            E4allClient.LOGGER.warn("e4all: could not write {}: {}", path.getFileName(), t.getMessage());
        }
    }

    public static void restrictPermissions(Path path) {
        try {
            if (Files.getFileStore(path).supportsFileAttributeView("posix")) {
                Files.setPosixFilePermissions(path, EnumSet.of(
                        PosixFilePermission.OWNER_READ,
                        PosixFilePermission.OWNER_WRITE
                ));
            }
        } catch (Throwable ignored) {
        }
    }

    public static String safeFileName(String raw) {
        if (raw == null) return null;
        String name = raw.trim();
        if (name.isEmpty() || name.length() > 120) return null;
        if (name.startsWith(".")) return null;
        if (name.contains("/") || name.contains("\\") || name.contains("..")) return null;
        for (int i = 0; i < name.length(); i++) {
            char c = name.charAt(i);
            if (!(Character.isLetterOrDigit(c) || c == '-' || c == '_' || c == '.')) {
                return null;
            }
        }
        String lower = name.toLowerCase(Locale.ROOT);
        if (!(lower.endsWith(".png") || lower.endsWith(".jpg") || lower.endsWith(".jpeg"))) {
            return null;
        }
        return name;
    }

    public static String sanitizeDisplayName(String raw, int maxLen, String fallback) {
        String s = raw == null ? "" : raw.replace('\r', ' ').replace('\n', ' ').replaceAll("[\\x00-\\x1f\\x7f]", "").trim();
        if (s.length() > maxLen) {
            s = s.substring(0, maxLen).trim();
        }
        return s.isEmpty() ? fallback : s;
    }

    public static String sanitizeMotd(String raw) {
        if (raw == null) return "";
        String s = raw.replace("\r\n", "\n").replace('\r', '\n');
        StringBuilder out = new StringBuilder(s.length());
        for (int i = 0; i < s.length() && out.length() < 256; i++) {
            char c = s.charAt(i);
            if (c == '\n' || (c >= 0x20 && c != 0x7f)) {
                out.append(c);
            }
        }
        return out.toString().trim();
    }
}
