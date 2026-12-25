package link.e4all.servers;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.UUID;

public final class PasswordProfileStore {
    private static final String SERVICE = "e4all-password";

    private static Path file() {
        return ServerPaths.file("passwords.json");
    }
    public static final int MIN_EXPIRY_DAYS = 1;
    public static final int MAX_EXPIRY_DAYS = 30;
    public static final int MAX_LABEL_LENGTH = 40;
    public static final int MAX_PASSWORD_LENGTH = 128;

    public static final class Profile {
        public String id;
        public String label;
        public long createdAtMs;
        public long expiresAtMs;
        public boolean secretStored;

        public boolean isExpired() {
            return expiresAtMs > 0 && System.currentTimeMillis() >= expiresAtMs;
        }

        public boolean isUsable() {
            return !isExpired() && resolveSecret() != null;
        }

        public boolean secretAvailable() {
            return resolveSecret() != null;
        }

        public char[] resolveSecret() {
            return PasswordProfileStore.resolveSecret(id);
        }
    }

    private PasswordProfileStore() {}

    public static synchronized List<Profile> list() {
        List<Profile> result = new ArrayList<>();
        JsonElement root = ServerPaths.readJson(file());
        if (root == null || !root.isJsonObject()) return result;
        JsonArray arr = root.getAsJsonObject().has("profiles") && root.getAsJsonObject().get("profiles").isJsonArray()
                ? root.getAsJsonObject().getAsJsonArray("profiles") : new JsonArray();
        for (JsonElement el : arr) {
            if (!el.isJsonObject()) continue;
            JsonObject obj = el.getAsJsonObject();
            Profile p = new Profile();
            p.id = str(obj, "id");
            p.label = str(obj, "label");
            p.createdAtMs = lng(obj, "createdAtMs");
            p.expiresAtMs = lng(obj, "expiresAtMs");
            p.secretStored = bool(obj, "secretStored");
            if (p.id != null && !p.id.isBlank()) {
                result.add(p);
            }
        }
        return result;
    }

    public static Profile get(String id) {
        if (id == null) return null;
        for (Profile p : list()) {
            if (id.equals(p.id)) return p;
        }
        return null;
    }

    public static synchronized Profile createPermanent(String label, char[] password) {
        String cleanLabel = ServerPaths.sanitizeDisplayName(label, MAX_LABEL_LENGTH, "Password");
        validatePassword(password);
        Profile p = new Profile();
        p.id = "pw_" + UUID.randomUUID().toString().replace("-", "");
        p.label = cleanLabel;
        p.createdAtMs = System.currentTimeMillis();
        p.expiresAtMs = 0L;
        p.secretStored = CredentialVault.INSTANCE.storeSecret(SERVICE, p.id, password);
        List<Profile> profiles = list();
        profiles.add(p);
        save(profiles);
        return p;
    }

    public static synchronized Profile create(String label, char[] password, int expiryDays) {
        String cleanLabel = ServerPaths.sanitizeDisplayName(label, MAX_LABEL_LENGTH, "Password");
        validatePassword(password);
        int days = clampDays(expiryDays);
        Profile p = new Profile();
        p.id = "pw_" + UUID.randomUUID().toString().replace("-", "");
        p.label = cleanLabel;
        long now = System.currentTimeMillis();
        p.createdAtMs = now;
        p.expiresAtMs = now + days * 86_400_000L;
        p.secretStored = CredentialVault.INSTANCE.storeSecret(SERVICE, p.id, password);
        List<Profile> profiles = list();
        profiles.add(p);
        save(profiles);
        return p;
    }

    public static synchronized boolean rename(String id, String label) {
        List<Profile> profiles = list();
        for (Profile p : profiles) {
            if (id != null && id.equals(p.id)) {
                p.label = ServerPaths.sanitizeDisplayName(label, MAX_LABEL_LENGTH, p.label == null ? "Password" : p.label);
                save(profiles);
                return true;
            }
        }
        return false;
    }

    public static synchronized boolean reenterSecret(String id, char[] password) {
        validatePassword(password);
        List<Profile> profiles = list();
        for (Profile p : profiles) {
            if (id != null && id.equals(p.id)) {
                if (p.isExpired()) {
                    return false;
                }
                p.secretStored = CredentialVault.INSTANCE.storeSecret(SERVICE, p.id, password);
                save(profiles);
                return true;
            }
        }
        return false;
    }

    public static synchronized boolean delete(String id) {
        if (id == null) return false;
        List<Profile> profiles = list();
        boolean removed = profiles.removeIf(p -> id.equals(p.id));
        if (removed) {
            CredentialVault.INSTANCE.deleteSecret(SERVICE, id);
            save(profiles);
        }
        return removed;
    }

    public static char[] resolveSecret(String id) {
        if (id == null || id.isBlank()) return null;
        char[] secret = CredentialVault.INSTANCE.loadSecret(SERVICE, id);
        return secret;
    }

    private static void validatePassword(char[] password) {
        if (password == null || password.length == 0) {
            throw new IllegalArgumentException("Password cannot be empty.");
        }
        if (password.length > MAX_PASSWORD_LENGTH) {
            throw new IllegalArgumentException("Password is too long (maximum " + MAX_PASSWORD_LENGTH + " characters).");
        }
        for (char c : password) {
            if (c == '\0' || c == '\r' || c == '\n') {
                throw new IllegalArgumentException("Password contains unsupported characters.");
            }
        }
    }

    public static int clampDays(int days) {
        if (!(days >= MIN_EXPIRY_DAYS)) return MIN_EXPIRY_DAYS;
        return Math.min(days, MAX_EXPIRY_DAYS);
    }

    private static void save(List<Profile> profiles) {
        JsonObject root = new JsonObject();
        JsonArray arr = new JsonArray();
        for (Profile p : profiles) {
            JsonObject obj = new JsonObject();
            obj.addProperty("id", p.id);
            obj.addProperty("label", p.label);
            obj.addProperty("createdAtMs", p.createdAtMs);
            obj.addProperty("expiresAtMs", p.expiresAtMs);
            obj.addProperty("secretStored", p.secretStored);
            arr.add(obj);
        }
        root.add("profiles", arr);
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
