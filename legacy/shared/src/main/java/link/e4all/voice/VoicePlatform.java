package link.e4all.voice;

import java.util.Collections;
import java.util.List;
import java.util.UUID;

/**
 * Version-specific bridge implemented by each legacy Minecraft module (1.16.5, 1.12.2, ...).
 */
public final class VoicePlatform {
    public interface Bridge {
        boolean isVoiceP2PEnabled();
        boolean isDialtoneHostEnabled();
        void sendControlToServer(byte[] data);
        void sendControlToPlayer(UUID playerUuid, byte[] data);
        void runOnServer(Runnable task);
        void runOnClient(Runnable task);
        boolean isClientSessionAlive();
        UUID getClientPlayerUuid();
        void showClientTranslatable(String langKey, Object... args);
        List<RemotePlayerInfo> getRemotePlayers();
    }

    public static final class RemotePlayerInfo {
        public final UUID uuid;
        public final String name;

        public RemotePlayerInfo(UUID uuid, String name) {
            this.uuid = uuid;
            this.name = name;
        }
    }

    private static final Bridge NOOP = new Bridge() {
        @Override public boolean isVoiceP2PEnabled() { return false; }
        @Override public boolean isDialtoneHostEnabled() { return false; }
        @Override public void sendControlToServer(byte[] data) {}
        @Override public void sendControlToPlayer(UUID playerUuid, byte[] data) {}
        @Override public void runOnServer(Runnable task) { task.run(); }
        @Override public void runOnClient(Runnable task) { task.run(); }
        @Override public boolean isClientSessionAlive() { return false; }
        @Override public UUID getClientPlayerUuid() { return UUID.randomUUID(); }
        @Override public void showClientTranslatable(String langKey, Object... args) {}
        @Override public List<RemotePlayerInfo> getRemotePlayers() { return Collections.emptyList(); }
    };

    private static volatile Bridge bridge = NOOP;

    private VoicePlatform() {}

    public static void setBridge(Bridge impl) {
        bridge = impl != null ? impl : NOOP;
    }

    public static Bridge get() {
        return bridge;
    }
}
