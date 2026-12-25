package link.e4all.servers;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import link.e4all.E4allClient;
import link.e4all.p2p.ConnectionCode;

import java.nio.file.Path;

public final class HostSettingsStore {
    private static Path file() {
        return ServerPaths.file("host-settings.json");
    }

    public static final class Settings {
        public String mode = "session";
        public int savedTtlDays = 7;
        public String reuseSavedCode = null;
        public String motd = "";
        public String protocolVersion = "";
        public String passwordProfileId = null;

        public boolean isSavedMode() {
            return "saved".equalsIgnoreCase(mode);
        }

        public Settings copy() {
            Settings s = new Settings();
            s.mode = mode;
            s.savedTtlDays = savedTtlDays;
            s.reuseSavedCode = reuseSavedCode;
            s.motd = motd;
            s.protocolVersion = protocolVersion;
            s.passwordProfileId = passwordProfileId;
            return s;
        }
    }

    private HostSettingsStore() {}

    public static synchronized Settings load() {
        Settings s = new Settings();
        JsonElement root = ServerPaths.readJson(file());
        if (root == null || !root.isJsonObject()) {
            s.protocolVersion = runtimeProtocolVersion();
            return s;
        }
        JsonObject obj = root.getAsJsonObject();
        String mode = str(obj, "mode");
        s.mode = "saved".equalsIgnoreCase(mode) ? "saved" : "session";
        try {
            s.savedTtlDays = PasswordProfileStore.clampDays(intVal(obj, "savedTtlDays", 7));
        } catch (Throwable ignored) {
            s.savedTtlDays = 7;
        }
        String reuse = str(obj, "reuseSavedCode");
        s.reuseSavedCode = reuse != null ? ConnectionCode.normalizeShortCode(reuse) : null;
        s.motd = ServerPaths.sanitizeMotd(str(obj, "motd"));
        s.protocolVersion = ServerPaths.sanitizeDisplayName(str(obj, "protocolVersion"), 64, runtimeProtocolVersion());
        if (s.protocolVersion.isBlank()) s.protocolVersion = runtimeProtocolVersion();
        String profile = str(obj, "passwordProfileId");
        s.passwordProfileId = profile == null || profile.isBlank() ? null : profile;
        return s;
    }

    public static synchronized void save(Settings settings) {
        Settings s = settings == null ? new Settings() : settings.copy();
        s.mode = "saved".equalsIgnoreCase(s.mode) ? "saved" : "session";
        s.savedTtlDays = PasswordProfileStore.clampDays(s.savedTtlDays);
        s.reuseSavedCode = s.reuseSavedCode != null ? ConnectionCode.normalizeShortCode(s.reuseSavedCode) : null;
        s.motd = ServerPaths.sanitizeMotd(s.motd);
        String runtime = runtimeProtocolVersion();
        s.protocolVersion = ServerPaths.sanitizeDisplayName(s.protocolVersion, 64, runtime);
        if (s.protocolVersion.isBlank()) s.protocolVersion = runtime;

        JsonObject obj = new JsonObject();
        obj.addProperty("mode", s.mode);
        obj.addProperty("savedTtlDays", s.savedTtlDays);
        if (s.reuseSavedCode != null) obj.addProperty("reuseSavedCode", s.reuseSavedCode);
        obj.addProperty("motd", s.motd);
        obj.addProperty("protocolVersion", s.protocolVersion);
        if (s.passwordProfileId != null) obj.addProperty("passwordProfileId", s.passwordProfileId);
        ServerPaths.writeJson(file(), obj);
    }

    public static String runtimeProtocolVersion() {
        try {
            Class<?> sc = Class.forName("net.minecraft.SharedConstants");
            try {
                Object version = sc.getMethod("getCurrentVersion").invoke(null);
                if (version != null) {
                    try {
                        Object name = version.getClass().getMethod("getName").invoke(version);
                        if (name != null && !name.toString().isBlank()) return name.toString();
                    } catch (Throwable ignored) {
                    }
                    try {
                        Object name = version.getClass().getMethod("name").invoke(version);
                        if (name != null && !name.toString().isBlank()) return name.toString();
                    } catch (Throwable ignored) {
                    }
                }
            } catch (Throwable ignored) {
            }
            try {
                java.lang.reflect.Field f = sc.getField("VERSION_STRING");
                Object v = f.get(null);
                if (v != null && !v.toString().isBlank()) return v.toString();
            } catch (Throwable ignored) {
            }
        } catch (Throwable ignored) {
        }
        return "";
    }

    private static String str(JsonObject obj, String key) {
        return obj.has(key) && !obj.get(key).isJsonNull() ? obj.get(key).getAsString() : null;
    }

    private static int intVal(JsonObject obj, String key, int fallback) {
        try {
            return obj.has(key) && !obj.get(key).isJsonNull() ? obj.get(key).getAsInt() : fallback;
        } catch (Throwable t) {
            return fallback;
        }
    }
}
