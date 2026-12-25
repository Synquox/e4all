package link.e4all.servers;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import link.e4all.p2p.ConnectionCode;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

public final class GuestServerStore {
    public static final int MAX_NAME_LENGTH = 40;

    private static Path file() {
        return ServerPaths.file("guest-servers.json");
    }

    public static final class Entry {
        public String id;
        public String localName;
        public String code;
        public boolean shortCode;
        public long addedAtMs;
        public long expiresAtMs;
        public String mode = "session";
        public String motd = "";
        public String protocolVersion = "";
        public boolean passwordRequired;
        public String lastStatus = "unknown";
        public String lastError;
        public long lastCheckedAtMs;

        public boolean isExpired() {
            return expiresAtMs > 0 && System.currentTimeMillis() >= expiresAtMs;
        }

        public boolean isShort() {
            return shortCode;
        }

        public String displayCode() {
            if (shortCode) return code;
            return code != null && code.length() > 22 ? code.substring(0, 22) + "..." : (code == null ? "" : code);
        }

        public String displayName() {
            return localName == null || localName.isBlank() ? displayCode() : localName;
        }
    }

    private GuestServerStore() {}

    public static synchronized List<Entry> list() {
        List<Entry> result = new ArrayList<>();
        JsonElement root = ServerPaths.readJson(file());
        JsonArray arr;
        if (root == null) arr = new JsonArray();
        else if (root.isJsonObject() && root.getAsJsonObject().has("servers") && root.getAsJsonObject().get("servers").isJsonArray()) {
            arr = root.getAsJsonObject().getAsJsonArray("servers");
        } else if (root.isJsonArray()) {
            arr = root.getAsJsonArray();
        } else {
            arr = new JsonArray();
        }
        for (JsonElement el : arr) {
            if (!el.isJsonObject()) continue;
            JsonObject obj = el.getAsJsonObject();
            Entry e = new Entry();
            e.id = str(obj, "id");
            e.localName = ServerPaths.sanitizeDisplayName(str(obj, "localName"), MAX_NAME_LENGTH, null);
            e.code = str(obj, "code");
            e.shortCode = bool(obj, "shortCode");
            e.addedAtMs = lng(obj, "addedAtMs");
            e.expiresAtMs = lng(obj, "expiresAtMs");
            e.mode = str(obj, "mode") == null ? "session" : str(obj, "mode");
            e.motd = ServerPaths.sanitizeMotd(str(obj, "motd"));
            e.protocolVersion = ServerPaths.sanitizeDisplayName(str(obj, "protocolVersion"), 64, "");
            e.passwordRequired = bool(obj, "passwordRequired");
            e.lastStatus = str(obj, "lastStatus") == null ? "unknown" : str(obj, "lastStatus");
            e.lastError = ServerPaths.sanitizeDisplayName(str(obj, "lastError"), 160, null);
            e.lastCheckedAtMs = lng(obj, "lastCheckedAtMs");
            if (e.id == null || e.id.isBlank() || e.code == null || e.code.isBlank()) continue;
            if (e.shortCode) {
                String normalized = ConnectionCode.normalizeShortCode(e.code);
                if (normalized == null) continue;
                e.code = normalized;
            }
            result.add(e);
        }
        return result;
    }

    public static synchronized Entry get(String id) {
        if (id == null) return null;
        for (Entry e : list()) {
            if (id.equals(e.id)) return e;
        }
        return null;
    }

    public static synchronized Entry add(String localName, String rawCode) {
        String trimmed = rawCode == null ? "" : rawCode.trim();
        String shortNormalized = ConnectionCode.normalizeShortCode(trimmed);
        boolean isShort = shortNormalized != null;
        String code;
        if (isShort) {
            code = shortNormalized;
        } else {
            ConnectionCode.Parsed parsed = ConnectionCode.parse(trimmed);
            if (parsed.kind() != ConnectionCode.Kind.LONG_DIRECT || parsed.irohTicket() == null) {
                throw new IllegalArgumentException(link.e4all.Mirror.translatedStringOrDefault(
                        "text.e4all_minecraft.servers.browser.error.invalidCodeFormat",
                        "Enter a valid XXXX-XXXX invite code or full v1_... code."));
            }
            code = trimmed;
        }
        String name = ServerPaths.sanitizeDisplayName(localName, MAX_NAME_LENGTH, isShort ? code : "Direct server");
        List<Entry> all = list();
        for (Entry existing : all) {
            if (code.equals(existing.code)) {
                if (localName != null && !localName.isBlank()) {
                    existing.localName = name;
                }
                persist(all);
                return existing;
            }
        }
        Entry e = new Entry();
        e.id = "srv_" + UUID.randomUUID().toString().replace("-", "");
        e.localName = name;
        e.code = code;
        e.shortCode = isShort;
        e.addedAtMs = System.currentTimeMillis();
        if (isShort) {
            e.lastStatus = "unknown";
        } else {
            ConnectionCode.Parsed parsed = ConnectionCode.parse(code);
            e.expiresAtMs = parsed.createdAtMs() > 0 ? parsed.createdAtMs() + ConnectionCode.DEFAULT_MAX_AGE_MS : 0L;
            e.passwordRequired = parsed.passwordRequired();
            e.lastStatus = "unknown";
        }
        all.add(e);
        persist(all);
        return e;
    }

    public static synchronized boolean rename(String id, String newName) {
        List<Entry> all = list();
        for (Entry e : all) {
            if (id != null && id.equals(e.id)) {
                e.localName = ServerPaths.sanitizeDisplayName(newName, MAX_NAME_LENGTH, e.displayCode());
                persist(all);
                return true;
            }
        }
        return false;
    }

    public static synchronized void update(Entry updated) {
        if (updated == null || updated.id == null) return;
        List<Entry> all = list();
        for (int i = 0; i < all.size(); i++) {
            if (updated.id.equals(all.get(i).id)) {
                all.set(i, updated);
                persist(all);
                return;
            }
        }
    }

    public static synchronized boolean delete(String id) {
        List<Entry> all = list();
        Entry found = null;
        for (Entry e : all) {
            if (id != null && id.equals(e.id)) {
                found = e;
                break;
            }
        }
        if (found == null) return false;
        all.remove(found);
        persist(all);
        return true;
    }

    private static void persist(List<Entry> all) {
        JsonArray arr = new JsonArray();
        for (Entry e : all) {
            JsonObject obj = new JsonObject();
            obj.addProperty("id", e.id);
            obj.addProperty("localName", e.localName);
            obj.addProperty("code", e.code);
            obj.addProperty("shortCode", e.shortCode);
            obj.addProperty("addedAtMs", e.addedAtMs);
            obj.addProperty("expiresAtMs", e.expiresAtMs);
            obj.addProperty("mode", e.mode == null ? "session" : e.mode);
            obj.addProperty("motd", ServerPaths.sanitizeMotd(e.motd));
            obj.addProperty("protocolVersion", e.protocolVersion == null ? "" : e.protocolVersion);
            obj.addProperty("passwordRequired", e.passwordRequired);
            obj.addProperty("lastStatus", e.lastStatus == null ? "unknown" : e.lastStatus);
            if (e.lastError != null) obj.addProperty("lastError", e.lastError);
            obj.addProperty("lastCheckedAtMs", e.lastCheckedAtMs);
            arr.add(obj);
        }
        JsonObject root = new JsonObject();
        root.add("servers", arr);
        ServerPaths.writeJson(file(), root);
    }

    private static String str(JsonObject obj, String key) {
        return obj.has(key) && !obj.get(key).isJsonNull() ? obj.get(key).getAsString() : null;
    }

    private static long lng(JsonObject obj, String key) {
        try {
            return obj.has(key) && !obj.get(key).isJsonNull() ? obj.get(key).getAsLong() : 0L;
        } catch (Throwable t) {
            return 0L;
        }
    }

    private static boolean bool(JsonObject obj, String key) {
        try {
            return obj.has(key) && !obj.get(key).isJsonNull() && obj.get(key).getAsBoolean();
        } catch (Throwable t) {
            return false;
        }
    }
}
