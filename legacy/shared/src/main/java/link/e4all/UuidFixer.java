package link.e4all;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.reflect.TypeToken;
import org.tinylog.Logger;
import org.tinylog.TaggedLogger;

import javax.net.ssl.HttpsURLConnection;
import javax.net.ssl.SSLSocketFactory;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.lang.reflect.Type;
import java.net.HttpURLConnection;
import java.net.URL;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.Collections;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Supplier;

/**
 * Java 8 compatible Mojang UUID resolver and cache shared across legacy MC versions (1.8, 1.12, 1.16).
 */
public final class UuidFixer {
    private static final TaggedLogger LOGGER = Logger.tag("e4all_legacy");
    private static final Gson GSON = new GsonBuilder().setPrettyPrinting().create();
    private static final Type CACHE_MAP_TYPE = new TypeToken<Map<String, CacheRecord>>() {}.getType();
    private static final Type OVERRIDE_MAP_TYPE = new TypeToken<Map<String, String>>() {}.getType();

    private static final String[] ENDPOINTS = {
            "https://api.mojang.com/users/profiles/minecraft/",
            "https://api.minecraftservices.com/minecraft/profile/lookup/name/"
    };
    private static final int CONNECT_TIMEOUT_MS = 3000;
    private static final int READ_TIMEOUT_MS = 3000;
    private static final int MAX_HTTP_BYTES = 1024 * 1024;
    private static final long POSITIVE_TTL_MS = 24L * 60L * 60L * 1000L;
    private static final long NEGATIVE_TTL_MS = 15L * 60L * 1000L;
    private static final long ERROR_BACKOFF_MS = 30_000L;
    private static final int MAX_CACHE_ENTRIES = 2048;

    private static final AtomicInteger THREAD_ID = new AtomicInteger(0);
    private static final ExecutorService EXECUTOR = Executors.newFixedThreadPool(4, new ThreadFactory() {
        @Override
        public Thread newThread(Runnable r) {
            Thread t = new Thread(r, "e4all-uuid-fixer-" + THREAD_ID.incrementAndGet());
            t.setDaemon(true);
            return t;
        }
    });

    private static final ConcurrentHashMap<String, CacheEntry> CACHE = new ConcurrentHashMap<String, CacheEntry>();
    private static final ConcurrentHashMap<String, CompletableFuture<UUID>> IN_FLIGHT = new ConcurrentHashMap<String, CompletableFuture<UUID>>();
    private static final Object DISK_LOCK = new Object();

    private static volatile Path configDir;
    private static volatile Supplier<SSLSocketFactory> sslSocketFactorySupplier;
    private static volatile boolean cacheLoaded = false;
    private static volatile long overridesLastModified = -1L;
    private static volatile Map<String, UUID> overrides = Collections.emptyMap();

    private UuidFixer() {}

    private static final class CacheEntry {
        final UUID uuid;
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

    public static void configure(Path dir, Supplier<SSLSocketFactory> sslFactorySupplier) {
        configDir = dir;
        sslSocketFactorySupplier = sslFactorySupplier;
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

    public static CompletableFuture<UUID> resolveAsync(final String username) {
        UUID sync = getCachedSync(username);
        if (sync != null) {
            return CompletableFuture.completedFuture(sync);
        }
        final String key = username.toLowerCase(Locale.ROOT);
        CompletableFuture<UUID> existing = IN_FLIGHT.get(key);
        if (existing != null) {
            return existing;
        }
        final CompletableFuture<UUID> created = new CompletableFuture<UUID>();
        CompletableFuture<UUID> race = IN_FLIGHT.putIfAbsent(key, created);
        if (race != null) {
            return race;
        }
        EXECUTOR.execute(new Runnable() {
            @Override
            public void run() {
                try {
                    created.complete(fetchAndCache(username, key));
                } catch (Throwable t) {
                    LOGGER.warn("e4all: unexpected UUID Fixer error for {}", username, t);
                    created.complete(offlineUuid(username));
                } finally {
                    IN_FLIGHT.remove(key, created);
                }
            }
        });
        return created;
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
        Iterator<Map.Entry<String, CacheEntry>> it = CACHE.entrySet().iterator();
        while (it.hasNext()) {
            if (!it.next().getValue().isValid(now)) {
                it.remove();
            }
        }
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

        boolean sawNotFound = false;
        Exception lastError = null;

        try {
            String encodedName = URLEncoder.encode(username, "UTF-8");
            for (String endpoint : ENDPOINTS) {
                HttpURLConnection conn = null;
                try {
                    URL url = new URL(endpoint + encodedName);
                    conn = (HttpURLConnection) url.openConnection();
                    conn.setConnectTimeout(CONNECT_TIMEOUT_MS);
                    conn.setReadTimeout(READ_TIMEOUT_MS);
                    conn.setRequestProperty("Accept", "application/json");
                    conn.setRequestProperty("User-Agent", "e4all");
                    if (conn instanceof HttpsURLConnection && sslSocketFactorySupplier != null) {
                        SSLSocketFactory factory = sslSocketFactorySupplier.get();
                        if (factory != null) {
                            ((HttpsURLConnection) conn).setSSLSocketFactory(factory);
                        }
                    }

                    int status = conn.getResponseCode();
                    if (status == 200) {
                        String body = readUtf8(conn.getInputStream());
                        MojangProfileResponse parsed = GSON.fromJson(body, MojangProfileResponse.class);
                        UUID resolved = parsed != null ? parseMojangUuid(parsed.id) : null;
                        if (resolved != null) {
                            putCache(key, new CacheEntry(resolved, System.currentTimeMillis() + POSITIVE_TTL_MS, true));
                            LOGGER.debug("e4all: UUID Fixer resolved {} -> {}", username, resolved);
                            return resolved;
                        }
                    } else if (status == 204 || status == 404) {
                        sawNotFound = true;
                        break;
                    } else {
                        LOGGER.debug("e4all: UUID Fixer lookup {}{} returned HTTP {}", endpoint, encodedName, status);
                    }
                } catch (Exception e) {
                    lastError = e;
                    LOGGER.debug("e4all: UUID Fixer lookup failed for {} via {}", username, endpoint, e);
                } finally {
                    if (conn != null) {
                        conn.disconnect();
                    }
                }
            }
        } catch (Exception e) {
            lastError = e;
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

    private static String readUtf8(InputStream in) throws IOException {
        if (in == null) return "";
        try {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] buf = new byte[4096];
            int total = 0;
            int read;
            while ((read = in.read(buf)) >= 0) {
                total += read;
                if (total > MAX_HTTP_BYTES) {
                    throw new IOException("Response exceeds max size");
                }
                out.write(buf, 0, read);
            }
            return new String(out.toByteArray(), StandardCharsets.UTF_8);
        } finally {
            try {
                in.close();
            } catch (IOException ignored) {}
        }
    }

    private static void putCache(String key, CacheEntry entry) {
        long now = System.currentTimeMillis();
        if (CACHE.size() >= MAX_CACHE_ENTRIES) {
            Iterator<Map.Entry<String, CacheEntry>> it = CACHE.entrySet().iterator();
            while (it.hasNext()) {
                if (!it.next().getValue().isValid(now)) {
                    it.remove();
                }
            }
            if (CACHE.size() >= MAX_CACHE_ENTRIES) {
                Iterator<String> keyIt = CACHE.keySet().iterator();
                while (CACHE.size() >= MAX_CACHE_ENTRIES && keyIt.hasNext()) {
                    keyIt.next();
                    keyIt.remove();
                }
            }
        }
        CACHE.put(key, entry);
        if (entry.persistent) {
            EXECUTOR.execute(new Runnable() {
                @Override
                public void run() {
                    saveDiskCache();
                }
            });
        }
    }

    private static Path cacheFilePath() {
        Path dir = configDir;
        return dir == null ? null : dir.resolve("e4all-uuid-cache.json");
    }

    private static Path overridesFilePath() {
        Path dir = configDir;
        return dir == null ? null : dir.resolve("e4all-uuid-overrides.json");
    }

    private static UUID getOverride(String lowerName) {
        Path file = overridesFilePath();
        if (file == null) return null;
        try {
            if (!Files.exists(file)) {
                if (overridesLastModified != -1L) {
                    overridesLastModified = -1L;
                    overrides = Collections.emptyMap();
                }
                return null;
            }
            long mtime = Files.getLastModifiedTime(file).toMillis();
            if (mtime != overridesLastModified) {
                synchronized (DISK_LOCK) {
                    if (mtime != overridesLastModified) {
                        String json = new String(Files.readAllBytes(file), StandardCharsets.UTF_8);
                        Map<String, String> raw = GSON.fromJson(json, OVERRIDE_MAP_TYPE);
                        Map<String, UUID> parsed = new ConcurrentHashMap<String, UUID>();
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
            Path file = cacheFilePath();
            if (file == null) return;
            cacheLoaded = true;
            if (!Files.exists(file)) return;
            try {
                String json = new String(Files.readAllBytes(file), StandardCharsets.UTF_8);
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
                Map<String, CacheRecord> out = new LinkedHashMap<String, CacheRecord>();
                for (Map.Entry<String, CacheEntry> e : CACHE.entrySet()) {
                    CacheEntry entry = e.getValue();
                    if (!entry.persistent || !entry.isValid(now)) continue;
                    CacheRecord rec = new CacheRecord();
                    rec.uuid = entry.uuid != null ? entry.uuid.toString() : null;
                    rec.expiresAtMs = entry.expiresAtMs;
                    out.put(e.getKey(), rec);
                }
                Path tmp = file.resolveSibling(file.getFileName() + ".tmp");
                Files.write(tmp, GSON.toJson(out).getBytes(StandardCharsets.UTF_8));
                Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING);
            } catch (Throwable t) {
                LOGGER.debug("e4all: failed to save UUID cache", t);
            }
        }
    }
}
