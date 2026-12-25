package link.e4all.servers;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import link.e4all.E4allClient;
import link.e4all.p2p.ConnectionCode;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

public final class HostCodeStore {
    public static final int MAX_SAVED_CODES = 3;
    private static final String SERVICE = "e4all-owner-token";

    private static Path file() {
        return ServerPaths.file("host-codes.json");
    }

    private static Path tokenFallbackFile() {
        return ServerPaths.file("owner-tokens-fallback.json");
    }

    public static final class SavedCode {
        public String code;
        public long createdAtMs;
        public long expiresAtMs;

        public boolean isExpired() {
            return expiresAtMs > 0 && System.currentTimeMillis() >= expiresAtMs;
        }

        public boolean isUsable() {
            return !isExpired() && getDeleteToken(code) != null;
        }
    }

    private HostCodeStore() {}

    public static synchronized List<SavedCode> list() {
        List<SavedCode> result = new ArrayList<>();
        JsonElement root = ServerPaths.readJson(file());
        JsonArray arr;
        if (root == null) arr = new JsonArray();
        else if (root.isJsonObject() && root.getAsJsonObject().has("codes") && root.getAsJsonObject().get("codes").isJsonArray()) {
            arr = root.getAsJsonObject().getAsJsonArray("codes");
        } else if (root.isJsonArray()) {
            arr = root.getAsJsonArray();
        } else {
            arr = new JsonArray();
        }
        for (JsonElement el : arr) {
            if (!el.isJsonObject()) continue;
            JsonObject obj = el.getAsJsonObject();
            SavedCode c = new SavedCode();
            c.code = str(obj, "code");
            c.createdAtMs = lng(obj, "createdAtMs");
            c.expiresAtMs = lng(obj, "expiresAtMs");
            if (c.code != null && ConnectionCode.normalizeShortCode(c.code) != null) {
                c.code = ConnectionCode.normalizeShortCode(c.code);
                result.add(c);
            }
        }
        return result;
    }

    public static synchronized SavedCode get(String code) {
        String normalized = ConnectionCode.normalizeShortCode(code);
        if (normalized == null) return null;
        for (SavedCode c : list()) {
            if (normalized.equals(c.code)) return c;
        }
        return null;
    }

    public static synchronized int activeSavedCount() {
        int count = 0;
        for (SavedCode c : list()) {
            if (!c.isExpired()) count++;
        }
        return count;
    }

    public static synchronized boolean canSaveNewCode() {
        return activeSavedCount() < MAX_SAVED_CODES;
    }

    public static synchronized void save(String code, long createdAtMs, long expiresAtMs, String deleteToken) {
        String normalized = ConnectionCode.normalizeShortCode(code);
        if (normalized == null) {
            throw new IllegalArgumentException("Invalid saved code format.");
        }
        List<SavedCode> all = list();
        SavedCode record = null;
        for (SavedCode c : all) {
            if (normalized.equals(c.code)) {
                record = c;
                break;
            }
        }
        boolean isNew = record == null;
        if (isNew) {
            int active = 0;
            for (SavedCode c : all) {
                if (!c.isExpired()) active++;
            }
            if (active >= MAX_SAVED_CODES) {
                throw new IllegalArgumentException(link.e4all.Mirror.translatedStringOrDefault(
                        "text.e4all_minecraft.servers.settings.error.maxSavedCodes",
                        "Maximum of %s saved codes reached. Reuse an existing code or use a session code.",
                        MAX_SAVED_CODES));
            }
            record = new SavedCode();
            record.code = normalized;
            all.add(record);
        }
        if (isNew) {
            record.createdAtMs = createdAtMs;
            record.expiresAtMs = expiresAtMs;
        } else {
            // reuse shouldn't reset expiry
            if (record.createdAtMs <= 0 && createdAtMs > 0) record.createdAtMs = createdAtMs;
            if (record.expiresAtMs <= 0 && expiresAtMs > 0) record.expiresAtMs = expiresAtMs;
        }
        persist(all);
        if (deleteToken != null && !deleteToken.isBlank()) {
            storeToken(normalized, deleteToken);
        }
    }

    public static synchronized void update(String code, long createdAtMs, long expiresAtMs) {
        String normalized = ConnectionCode.normalizeShortCode(code);
        if (normalized == null) return;
        List<SavedCode> all = list();
        for (SavedCode c : all) {
            if (normalized.equals(c.code)) {
                if (createdAtMs > 0) c.createdAtMs = createdAtMs;
                if (expiresAtMs > 0) c.expiresAtMs = expiresAtMs;
                persist(all);
                return;
            }
        }
    }

    public static synchronized void remove(String code) {
        String normalized = ConnectionCode.normalizeShortCode(code);
        if (normalized == null) return;
        List<SavedCode> all = list();
        if (all.removeIf(c -> normalized.equals(c.code))) {
            persist(all);
        }
        CredentialVault.INSTANCE.deleteSecret(SERVICE, normalized);
        removeTokenFallback(normalized);
    }

    public static synchronized String getDeleteToken(String code) {
        String normalized = ConnectionCode.normalizeShortCode(code);
        if (normalized == null) return null;
        char[] secret = CredentialVault.INSTANCE.loadSecret(SERVICE, normalized);
        if (secret != null && secret.length > 0) {
            return new String(secret);
        }
        return getTokenFallback(normalized);
    }

    private static void storeToken(String code, String token) {
        char[] chars = token.toCharArray();
        boolean secure = CredentialVault.INSTANCE.storeSecret(SERVICE, code, chars);
        if (!secure) {
            storeTokenFallback(code, token);
        } else {
            removeTokenFallback(code);
        }
    }

    private static void persist(List<SavedCode> all) {
        JsonArray arr = new JsonArray();
        for (SavedCode c : all) {
            JsonObject obj = new JsonObject();
            obj.addProperty("code", c.code);
            obj.addProperty("createdAtMs", c.createdAtMs);
            obj.addProperty("expiresAtMs", c.expiresAtMs);
            arr.add(obj);
        }
        JsonObject root = new JsonObject();
        root.add("codes", arr);
        ServerPaths.writeJson(file(), root);
    }

    private static JsonObject readFallback() {
        JsonElement el = ServerPaths.readJson(tokenFallbackFile());
        return el != null && el.isJsonObject() ? el.getAsJsonObject() : new JsonObject();
    }

    private static void storeTokenFallback(String code, String token) {
        JsonObject obj = readFallback();
        obj.addProperty(code, token);
        ServerPaths.writeJson(tokenFallbackFile(), obj);
        E4allClient.LOGGER.warn("e4all: OS vault unavailable; saved code owner token stored in local fallback file.");
    }

    private static String getTokenFallback(String code) {
        JsonObject obj = readFallback();
        if (obj.has(code) && !obj.get(code).isJsonNull()) {
            return obj.get(code).getAsString();
        }
        return null;
    }

    private static void removeTokenFallback(String code) {
        JsonObject obj = readFallback();
        if (obj.has(code)) {
            obj.remove(code);
            ServerPaths.writeJson(tokenFallbackFile(), obj);
        }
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
}
