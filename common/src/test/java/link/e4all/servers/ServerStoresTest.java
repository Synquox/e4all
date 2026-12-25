package link.e4all.servers;

import com.google.gson.JsonObject;
import link.e4all.p2p.ConnectionCode;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class ServerStoresTest {

    @TempDir
    Path tempDir;

    private String previousMemoryOnly;

    @BeforeEach
    void isolateConfigDirAndVault() {
        System.setProperty("e4all.configDir", tempDir.toString());
        previousMemoryOnly = System.getProperty("e4all.vault.memoryOnly");
        System.setProperty("e4all.vault.memoryOnly", "true");
    }

    @AfterEach
    void restoreConfigDirAndVault() {
        System.clearProperty("e4all.configDir");
        if (previousMemoryOnly == null) {
            System.clearProperty("e4all.vault.memoryOnly");
        } else {
            System.setProperty("e4all.vault.memoryOnly", previousMemoryOnly);
        }
    }

    @Test
    void hostCodeStorePreservesTimestampsOnReuseAndStoresTokenOutsideConfig() throws Exception {
        long now = System.currentTimeMillis();
        long created = now - 1000L;
        long expires = now + 86_400_000L;
        HostCodeStore.save("ab12cd34", created, expires, null);
        HostCodeStore.SavedCode saved = HostCodeStore.get("AB12-CD34");
        assertNotNull(saved);
        assertEquals("AB12-CD34", saved.code);
        assertEquals(created, saved.createdAtMs);
        assertEquals(expires, saved.expiresAtMs);
        assertFalse(saved.isExpired());
        assertFalse(saved.isUsable(), "no owner token yet");

        // Reuse with a later expiry must never extend the existing saved code's expiry.
        HostCodeStore.save("AB12-CD34", now + 9_000L, now + 100L * 86_400_000L, "owner-token-secret");
        saved = HostCodeStore.get("AB12-CD34");
        assertEquals(created, saved.createdAtMs);
        assertEquals(expires, saved.expiresAtMs);
        assertTrue(saved.isUsable());
        assertEquals("owner-token-secret", HostCodeStore.getDeleteToken("AB12-CD34"));

        String metadataFile = Files.readString(ServerPaths.file("host-codes.json"), StandardCharsets.UTF_8);
        assertFalse(metadataFile.contains("owner-token-secret"), "owner token is not in host-codes.json");
        // With no OS vault (memory-only test mode), the documented fallback holds only the owner token.
        assertTrue(Files.exists(ServerPaths.file("owner-tokens-fallback.json")));

        long updatedCreated = now - 500L;
        long updatedExpires = now + 2L * 86_400_000L;
        HostCodeStore.update("AB12-CD34", updatedCreated, updatedExpires);
        assertEquals(updatedExpires, HostCodeStore.get("AB12-CD34").expiresAtMs);
        assertEquals(updatedCreated, HostCodeStore.get("AB12-CD34").createdAtMs);

        HostCodeStore.remove("AB12-CD34");
        assertNull(HostCodeStore.get("AB12-CD34"));
        assertNull(HostCodeStore.getDeleteToken("AB12-CD34"));
        assertTrue(HostCodeStore.list().isEmpty());
        assertThrows(IllegalArgumentException.class,
                () -> HostCodeStore.save("x", 1L, 2L, null));
    }

    @Test
    void hostCodeStoreDetectsExpiredCodes() {
        long past = System.currentTimeMillis() - 10_000L;
        HostCodeStore.save("CD34-EF56", past - 1000L, past, "token");
        HostCodeStore.SavedCode saved = HostCodeStore.get("CD34-EF56");
        assertTrue(saved.isExpired());
        assertFalse(saved.isUsable());
    }

    @Test
    void passwordProfileStoreKeepsMetadataOnlyAndNeverExtendsExpiryOnReuse() throws Exception {
        assertEquals(1, PasswordProfileStore.clampDays(-5));
        assertEquals(1, PasswordProfileStore.clampDays(0));
        assertEquals(30, PasswordProfileStore.clampDays(31));
        assertEquals(7, PasswordProfileStore.clampDays(7));

        char[] secret = "sup3r-secret-pw".toCharArray();
        PasswordProfileStore.Profile created = PasswordProfileStore.create("  Host Password  ", secret, 5);
        assertEquals("Host Password", created.label);
        assertFalse(created.secretStored, "memory-only test mode is not an OS-backed vault");
        assertTrue(created.expiresAtMs > System.currentTimeMillis() + 4L * 86_400_000L);
        assertTrue(created.expiresAtMs <= System.currentTimeMillis() + 5L * 86_400_000L);
        assertFalse(created.isExpired());

        String metadata = Files.readString(ServerPaths.file("passwords.json"), StandardCharsets.UTF_8);
        assertFalse(metadata.contains("sup3r-secret-pw"), "plaintext password must never be in config");
        assertFalse(metadata.contains("sup3r"), "plaintext password must never be in config");
        assertEquals("Host Password", PasswordProfileStore.get(created.id).label);

        char[] resolved = PasswordProfileStore.resolveSecret(created.id);
        assertNotNull(resolved);
        assertArrayEquals(secret, resolved);

        // Adding/reentering does not touch the original expiry except re-entry of secret.
        long originalExpiry = created.expiresAtMs;
        assertTrue(PasswordProfileStore.reenterSecret(created.id, "new-pw".toCharArray()));
        assertEquals(originalExpiry, PasswordProfileStore.get(created.id).expiresAtMs);
        char[] updated = PasswordProfileStore.resolveSecret(created.id);
        assertEquals("new-pw", new String(updated));

        // Force the profile to look expired and verify re-entry is refused and it is unusable.
        JsonObject root = ServerPaths.readJson(ServerPaths.file("passwords.json")).getAsJsonObject();
        root.getAsJsonArray("profiles").get(0).getAsJsonObject()
                .addProperty("expiresAtMs", System.currentTimeMillis() - 1000L);
        ServerPaths.writeJson(ServerPaths.file("passwords.json"), root);
        PasswordProfileStore.Profile expired = PasswordProfileStore.get(created.id);
        assertTrue(expired.isExpired());
        assertFalse(expired.isUsable());
        assertFalse(PasswordProfileStore.reenterSecret(created.id, "revive".toCharArray()));

        assertThrows(IllegalArgumentException.class,
                () -> PasswordProfileStore.create("x", new char[0], 7));
        assertThrows(IllegalArgumentException.class,
                () -> PasswordProfileStore.create("x", "line\nbreak".toCharArray(), 7));
        assertThrows(IllegalArgumentException.class,
                () -> PasswordProfileStore.create("x", new char[PasswordProfileStore.MAX_PASSWORD_LENGTH + 1], 7));

        assertTrue(PasswordProfileStore.rename(created.id, "Renamed"));
        assertEquals("Renamed", PasswordProfileStore.get(created.id).label);
        assertTrue(PasswordProfileStore.delete(created.id));
        assertNull(PasswordProfileStore.get(created.id));
        assertNull(PasswordProfileStore.resolveSecret(created.id));
    }

    @Test
    void hostSettingsStoreSanitizesAndPersistsSettings() {
        HostSettingsStore.Settings defaults = HostSettingsStore.load();
        assertEquals("session", defaults.mode);
        assertEquals(7, defaults.savedTtlDays);
        assertEquals("", defaults.motd);
        assertNull(defaults.reuseSavedCode);

        HostSettingsStore.Settings s = new HostSettingsStore.Settings();
        s.mode = "saved";
        s.savedTtlDays = 99;
        s.reuseSavedCode = "ab12cd34";
        s.motd = "Hello\r\nworld\u0007!";
        s.protocolVersion = "   ";
        s.passwordProfileId = "pw_123";
        HostSettingsStore.save(s);

        HostSettingsStore.Settings loaded = HostSettingsStore.load();
        assertTrue(loaded.isSavedMode());
        assertEquals(30, loaded.savedTtlDays);
        assertEquals("AB12-CD34", loaded.reuseSavedCode);
        assertEquals("Hello\nworld!", loaded.motd);
        assertEquals("pw_123", loaded.passwordProfileId);

        HostSettingsStore.Settings session = loaded.copy();
        session.mode = "something-else";
        session.savedTtlDays = 0;
        HostSettingsStore.save(session);
        HostSettingsStore.Settings reloaded = HostSettingsStore.load();
        assertEquals("session", reloaded.mode);
        assertEquals(1, reloaded.savedTtlDays);
    }

    @Test
    void guestServerStoreNormalizesAndDeduplicatesEntries() throws Exception {
        GuestServerStore.Entry shortEntry = GuestServerStore.add("  My Server  ", "ab12cd34");
        assertEquals("AB12-CD34", shortEntry.code);
        assertEquals("My Server", shortEntry.localName);
        assertTrue(shortEntry.shortCode);
        assertEquals(0L, shortEntry.expiresAtMs);

        GuestServerStore.Entry duplicate = GuestServerStore.add("Renamed", "AB12-CD34");
        assertEquals(shortEntry.id, duplicate.id);
        assertEquals(1, GuestServerStore.list().size());
        assertEquals("Renamed", GuestServerStore.get(shortEntry.id).localName);

        // A duplicate without a new name keeps the existing local name.
        GuestServerStore.Entry duplicate2 = GuestServerStore.add("", "AB12-CD34");
        assertEquals("Renamed", duplicate2.localName);

        long created = 1_700_000_000_000L;
        String longCode = ConnectionCode.encodeLongCode("ticketLong123", List.of(), created, true);
        GuestServerStore.Entry longEntry = GuestServerStore.add(null, longCode);
        assertFalse(longEntry.shortCode);
        assertEquals(longCode, longEntry.code);
        assertEquals(created + ConnectionCode.DEFAULT_MAX_AGE_MS, longEntry.expiresAtMs);
        assertTrue(longEntry.passwordRequired);
        assertNotNull(longEntry.localName);

        assertThrows(IllegalArgumentException.class, () -> GuestServerStore.add("x", "abc"));
        assertThrows(IllegalArgumentException.class, () -> GuestServerStore.add("x", ""));

        assertTrue(GuestServerStore.delete(longEntry.id));
        assertNull(GuestServerStore.get(longEntry.id));
        assertFalse(GuestServerStore.delete("missing"));
    }
}
