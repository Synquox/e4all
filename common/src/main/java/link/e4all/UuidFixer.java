package link.e4all;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.reflect.TypeToken;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.lang.reflect.Type;
import java.net.URI;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Duration;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Resolves real Mojang UUIDs for offline-mode players with async HTTP lookups,
 * persistent TTL caching, negative caching, and graceful offline-UUID fallback.
 */
public final class UuidFixer {
    private static final Logger LOGGER = LoggerFactory.getLogger(E4allClient.MOD_ID);
    private static final Gson GSON = new GsonBuilder().setPrettyPrinting().create();
    private static final Type CACHE_MAP_TYPE = new TypeToken<Map<String, CacheRecord>>() {}.getType();
    private static final Type OVERRIDE_MAP_TYPE = new TypeToken<Map<String, String>>() {}.getType();

    private static final String[] ENDPOINTS = {
            "https://api.mojang.com/users/profiles/minecraft/",
            "https://api.minecraftservices.com/minecraft/profile/lookup/name/"
    };
    private static final Duration HTTP_TIMEOUT = Duration.ofSeconds(3);
    private static final long POSITIVE_TTL_MS = 24L * 60L * 60L * 1000L;
    private static final long NEGATIVE_TTL_MS = 15L * 60L * 1000L;
    private static final long ERROR_BACKOFF_MS = 30_000L;
    private static final int MAX_CACHE_ENTRIES = 2048;

    private static final AtomicInteger THREAD_ID = new AtomicInteger(0);
    private static final ExecutorService EXECUTOR = Executors.newFixedThreadPool(4, r -> {
        Thread t = new Thread(r, "e4all-uuid-fixer-" + THREAD_ID.incrementAndGet());
        t.setDaemon(true);
        return t;
    });

    private static final ConcurrentHashMap<String, CacheEntry> CACHE = new ConcurrentHashMap<>();
    private static final ConcurrentHashMap<String, CompletableFuture<UUID>> IN_FLIGHT = new ConcurrentHashMap<>();
    private static final Object DISK_LOCK = new Object();

    private static volatile boolean cacheLoaded = false;
    private static volatile long overridesLastModified = -1L;
    private static volatile Map<String, UUID> overrides = Map.of();

    private UuidFixer() {}

    private static final class CacheEntry {
        final UUID uuid; // null means negative/backoff entry
        final long expiresAtMs;
        final boolean persistent;

        CacheEntry(UUID uuid, long expiresAtMs, boolean persistent) {
            this.uuid = uuid;
            this.expiresAtMs = expiresAtMs;
            this.persistent = persistent;
        }

        boolean isValid(long nowMs) {
            return nowMs < expiresAtMs;
        }
    }

    private static final class CacheRecord {
        String uuid;
        long expiresAtMs;
    }

    private static final class MojangProfileResponse {
        String id;
        String name;
    }

    public static UUID offlineUuid(String username) {
        String safe = username == null ? "" : username;
        return UUID.nameUUIDFromBytes(("OfflinePlayer:" + safe).getBytes(StandardCharsets.UTF_8));
    }

    public static boolean isValidUsername(String username) {
        if (username == null || username.isEmpty() || username.length() > 16) {
            return false;
        }
        for (int i = 0; i < username.length(); i++) {
            char c = username.charAt(i);
            boolean ok = (c >= 'a' && c <= 'z')
                    || (c >= 'A' && c <= 'Z')
                    || (c >= '0' && c <= '9')
                    || c == '_';
            if (!ok) {
                return false;
            }
        }
        return true;
    }

    /**
     * Returns a resolved UUID immediately if cached (or an override exists / username is invalid),
     * or {@code null} if an async Mojang API lookup should be performed.
     */
    public static UUID getCachedSync(String username) {
        if (!isValidUsername(username)) {
            return offlineUuid(username);
        }
        ensureCacheLoaded();
        String key = username.toLowerCase(Locale.ROOT);
        UUID override = getOverride(key);
        if (override != null) {
            return override;
        }
        long now = System.currentTimeMillis();
        CacheEntry entry = CACHE.get(key);
        if (entry != null) {
            if (entry.isValid(now)) {
                return entry.uuid != null ? entry.uuid : offlineUuid(username);
            }
            CACHE.remove(key, entry);
        }
        return null;
    }

    /**
     * Resolves a Mojang UUID asynchronously with deduplication, caching, and offline fallback.
     */
    public static CompletableFuture<UUID> resolveAsync(String username) {
        UUID sync = getCachedSync(username);
        if (sync != null) {
            return CompletableFuture.completedFuture(sync);
        }
        String key = username.toLowerCase(Locale.ROOT);
        return IN_FLIGHT.computeIfAbsent(key, k -> {
            CompletableFuture<UUID> future = CompletableFuture.supplyAsync(() -> fetchAndCache(username, k), EXECUTOR);
            future.whenComplete((u, t) -> IN_FLIGHT.remove(k, future));
            return future;
        });
    }

    public static int clearCache() {
        ensureCacheLoaded();
        int count = CACHE.size();
        CACHE.clear();
        IN_FLIGHT.clear();
        synchronized (DISK_LOCK) {
            try {
                Path file = cacheFilePath();
                if (file != null) {
                    Files.deleteIfExists(file);
                }
            } catch (Throwable t) {
                LOGGER.warn("e4all: failed to delete UUID cache file", t);
            }
        }
        return count;
    }

    public static int cacheSize() {
        ensureCacheLoaded();
        long now = System.currentTimeMillis();
        CACHE.entrySet().removeIf(e -> !e.getValue().isValid(now));
        return CACHE.size();
    }

    static UUID parseMojangUuid(String raw) {
        if (raw == null) return null;
        String trimmed = raw.trim();
        if (trimmed.length() == 32) {
            try {
                String dashed = trimmed.substring(0, 8) + "-"
                        + trimmed.substring(8, 12) + "-"
                        + trimmed.substring(12, 16) + "-"
                        + trimmed.substring(16, 20) + "-"
                        + trimmed.substring(20, 32);
                return UUID.fromString(dashed);
            } catch (IllegalArgumentException ignored) {
                return null;
            }
        }
        if (trimmed.length() == 36) {
            try {
                return UUID.fromString(trimmed);
            } catch (IllegalArgumentException ignored) {
                return null;
            }
        }
        return null;
    }

    private static UUID fetchAndCache(String username, String key) {
        long now = System.currentTimeMillis();
        CacheEntry existing = CACHE.get(key);
        if (existing != null && existing.isValid(now)) {
            return existing.uuid != null ? existing.uuid : offlineUuid(username);
        }

        String encodedName = URLEncoder.encode(username, StandardCharsets.UTF_8);
        boolean sawNotFound = false;
        Exception lastError = null;

        for (String endpoint : ENDPOINTS) {
            try {
                NetDns.Response response = NetDns.httpFetch(URI.create(endpoint + encodedName), HTTP_TIMEOUT);
                if (response.status == 200 && response.body != null && !response.body.isEmpty()) {
                    MojangProfileResponse parsed = GSON.fromJson(response.body, MojangProfileResponse.class);
                    UUID resolved = parsed != null ? parseMojangUuid(parsed.id) : null;
                    if (resolved != null) {
                        putCache(key, new CacheEntry(resolved, System.currentTimeMillis() + POSITIVE_TTL_MS, true));
                        LOGGER.debug("e4all: UUID Fixer resolved {} -> {}", username, resolved);
                        return resolved;
                    }
                } else if (response.status == 204 || response.status == 404) {
                    sawNotFound = true;
                    break;
                } else {
                    LOGGER.debug("e4all: UUID Fixer lookup {} returned HTTP {}", endpoint + encodedName, response.status);
                }
            } catch (Exception e) {
                lastError = e;
                LOGGER.debug("e4all: UUID Fixer lookup failed for {} via {}", username, endpoint, e);
            }
        }

        if (sawNotFound) {
            putCache(key, new CacheEntry(null, System.currentTimeMillis() + NEGATIVE_TTL_MS, true));
            LOGGER.debug("e4all: UUID Fixer found no Mojang profile for {}, using offline UUID", username);
        } else {
            putCache(key, new CacheEntry(null, System.currentTimeMillis() + ERROR_BACKOFF_MS, false));
            if (lastError != null) {
                LOGGER.warn("e4all: UUID Fixer could not reach Mojang API for {} ({}), falling back to offline UUID",
                        username, lastError.toString());
            } else {
                LOGGER.warn("e4all: UUID Fixer lookup failed for {}, falling back to offline UUID", username);
            }
        }
        return offlineUuid(username);
    }

    private static void putCache(String key, CacheEntry entry) {
        long now = System.currentTimeMillis();
        if (CACHE.size() >= MAX_CACHE_ENTRIES) {
            CACHE.entrySet().removeIf(e -> !e.getValue().isValid(now));
            if (CACHE.size() >= MAX_CACHE_ENTRIES) {
                Iterator<String> it = CACHE.keySet().iterator();
                while (CACHE.size() >= MAX_CACHE_ENTRIES && it.hasNext()) {
                    it.next();
                    it.remove();
                }
            }
        }
        CACHE.put(key, entry);
        if (entry.persistent) {
            EXECUTOR.execute(UuidFixer::saveDiskCache);
        }
    }

    private static Path configDirSafe() {
        try {
            return Agnos.configDir();
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static Path cacheFilePath() {
        Path dir = configDirSafe();
        return dir == null ? null : dir.resolve("e4all-uuid-cache.json");
    }

    private static Path overridesFilePath() {
        Path dir = configDirSafe();
        return dir == null ? null : dir.resolve("e4all-uuid-overrides.json");
    }

    private static UUID getOverride(String lowerName) {
        Path file = overridesFilePath();
        if (file == null) return null;
        try {
            if (!Files.exists(file)) {
                if (overridesLastModified != -1L) {
                    overridesLastModified = -1L;
                    overrides = Map.of();
                }
                return null;
            }
            long mtime = Files.getLastModifiedTime(file).toMillis();
            if (mtime != overridesLastModified) {
                synchronized (DISK_LOCK) {
                    if (mtime != overridesLastModified) {
                        String json = Files.readString(file, StandardCharsets.UTF_8);
                        Map<String, String> raw = GSON.fromJson(json, OVERRIDE_MAP_TYPE);
                        Map<String, UUID> parsed = new ConcurrentHashMap<>();
                        if (raw != null) {
                            for (Map.Entry<String, String> e : raw.entrySet()) {
                                if (e.getKey() == null || e.getValue() == null) continue;
                                UUID u = parseMojangUuid(e.getValue());
                                if (u != null) {
                                    parsed.put(e.getKey().trim().toLowerCase(Locale.ROOT), u);
                                }
                            }
                        }
                        overrides = parsed;
                        overridesLastModified = mtime;
                    }
                }
            }
            return overrides.get(lowerName);
        } catch (Throwable t) {
            LOGGER.warn("e4all: failed reading UUID overrides from {}", file, t);
            return null;
        }
    }

    private static void ensureCacheLoaded() {
        if (cacheLoaded) return;
        synchronized (DISK_LOCK) {
            if (cacheLoaded) return;
            cacheLoaded = true;
            Path file = cacheFilePath();
            if (file == null || !Files.exists(file)) return;
            try {
                String json = Files.readString(file, StandardCharsets.UTF_8);
                Map<String, CacheRecord> records = GSON.fromJson(json, CACHE_MAP_TYPE);
                if (records == null) return;
                long now = System.currentTimeMillis();
                for (Map.Entry<String, CacheRecord> e : records.entrySet()) {
                    if (e.getKey() == null || e.getValue() == null) continue;
                    CacheRecord rec = e.getValue();
                    if (rec.expiresAtMs <= now) continue;
                    UUID uuid = rec.uuid != null ? parseMojangUuid(rec.uuid) : null;
                    if (rec.uuid != null && uuid == null) continue;
                    CACHE.put(e.getKey().toLowerCase(Locale.ROOT), new CacheEntry(uuid, rec.expiresAtMs, true));
                }
            } catch (Throwable t) {
                LOGGER.warn("e4all: failed to load UUID cache from {}", file, t);
            }
        }
    }

    private static void saveDiskCache() {
        synchronized (DISK_LOCK) {
            Path file = cacheFilePath();
            if (file == null) return;
            try {
                Path parent = file.getParent();
                if (parent != null) {
                    Files.createDirectories(parent);
                }
                long now = System.currentTimeMillis();
                Map<String, CacheRecord> out = new LinkedHashMap<>();
                for (Map.Entry<String, CacheEntry> e : CACHE.entrySet()) {
                    CacheEntry entry = e.getValue();
                    if (!entry.persistent || !entry.isValid(now)) continue;
                    CacheRecord rec = new CacheRecord();
                    rec.uuid = entry.uuid != null ? entry.uuid.toString() : null;
                    rec.expiresAtMs = entry.expiresAtMs;
                    out.put(e.getKey(), rec);
                }
                Path tmp = file.resolveSibling(file.getFileName() + ".tmp");
                Files.writeString(tmp, GSON.toJson(out), StandardCharsets.UTF_8);
                Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING);
            } catch (Throwable t) {
                LOGGER.debug("e4all: failed to save UUID cache", t);
            }
        }
    }
}
