package link.e4mc;

import com.mojang.authlib.GameProfile;
import link.e4all.UuidFixer;
import link.e4mc.platform.Services;
import net.minecraft.client.Minecraft;
import net.minecraft.network.Connection;
import net.minecraft.server.MinecraftServer;

import java.lang.reflect.Field;
import java.util.UUID;
import java.util.function.Consumer;

/**
 * Shared UUID Fixer & host-impersonation login helper for MC 1.16.
 */
public final class LoginUuidFixHelper {
    private static final String HOST_IMPERSONATION_MSG =
            "e4all: You cannot join with the host's username while Offline Mode is enabled.";

    private LoginUuidFixHelper() {}

    public static boolean isOwnerUsername(MinecraftServer server, String username) {
        if (server == null || username == null || username.isEmpty() || server.isDedicatedServer()) {
            return false;
        }
        try {
            String spName = server.getSingleplayerName();
            if (spName != null && username.equalsIgnoreCase(spName)) {
                return true;
            }
        } catch (Throwable ignored) {}
        try {
            if (Services.AGNOS.isClient() && Minecraft.getInstance().getUser() != null) {
                String clientName = Minecraft.getInstance().getUser().getName();
                if (clientName != null && username.equalsIgnoreCase(clientName)) {
                    return true;
                }
            }
        } catch (Throwable ignored) {}
        try {
            if (server.isSingleplayerOwner(new GameProfile(null, username))) {
                return true;
            }
        } catch (Throwable ignored) {}
        return false;
    }

    public static boolean isOwnerUuid(MinecraftServer server, UUID uuid) {
        if (server == null || uuid == null || server.isDedicatedServer()) {
            return false;
        }
        try {
            if (Services.AGNOS.isClient() && Minecraft.getInstance().getUser() != null) {
                GameProfile gp = Minecraft.getInstance().getUser().getGameProfile();
                if (gp != null && uuid.equals(gp.getId())) {
                    return true;
                }
            }
        } catch (Throwable ignored) {}
        return false;
    }

    public static boolean preventHostImpersonation(
            MinecraftServer server,
            Connection connection,
            GameProfile requestedProfile,
            Consumer<String> disconnectFn) {
        if (!Config.INSTANCE.offlineMode.value() || connection == null || connection.isMemoryConnection()) {
            return false;
        }
        String username = requestedProfile != null ? requestedProfile.getName() : null;
        if (isOwnerUsername(server, username)) {
            disconnectFn.accept(HOST_IMPERSONATION_MSG);
            return true;
        }
        return false;
    }

    public static void resolveOfflineUuidTail(
            Object loginListener,
            MinecraftServer server,
            Connection connection,
            Consumer<String> disconnectFn) {
        if (loginListener == null || server == null || connection == null) return;
        if (!Config.INSTANCE.offlineMode.value()
                || !Config.INSTANCE.uuidFixer.value()
                || connection.isMemoryConnection()) {
            return;
        }
        if (!"READY_TO_ACCEPT".equals(getStateName(loginListener))) {
            return;
        }
        try {
            final Field gpField = findGameProfileField(loginListener.getClass());
            if (gpField == null) return;
            Object rawProfile = gpField.get(loginListener);
            if (!(rawProfile instanceof GameProfile)) return;
            GameProfile profile = (GameProfile) rawProfile;
            if (profile.isComplete()) return;

            final String username = profile.getName();
            if (username == null || username.isEmpty()) return;

            UUID cached = UuidFixer.getCachedSync(username);
            if (cached != null) {
                if (isOwnerUuid(server, cached)) {
                    disconnectFn.accept(HOST_IMPERSONATION_MSG);
                    return;
                }
                gpField.set(loginListener, new GameProfile(cached, username));
                return;
            }

            if (!setStateByName(loginListener, "AUTHENTICATING")) {
                return;
            }
            UuidFixer.resolveAsync(username).whenComplete((uuid, err) -> {
                final UUID resolved = uuid != null ? uuid : UuidFixer.offlineUuid(username);
                server.execute(() -> {
                    if (!connection.isConnected()) return;
                    if (isOwnerUuid(server, resolved)) {
                        disconnectFn.accept(HOST_IMPERSONATION_MSG);
                        return;
                    }
                    try {
                        gpField.set(loginListener, new GameProfile(resolved, username));
                    } catch (Throwable t) {
                        E4mcClient.LOGGER.warn("e4all: failed to apply resolved UUID for {}", username, t);
                    }
                    setStateByName(loginListener, "READY_TO_ACCEPT");
                });
            });
        } catch (Throwable t) {
            E4mcClient.LOGGER.warn("e4all: UUID Fixer login hook failed", t);
        }
    }

    private static Field findStateField(Class<?> cls) {
        for (Field f : cls.getDeclaredFields()) {
            if (f.getType().isEnum()) {
                f.setAccessible(true);
                return f;
            }
        }
        return null;
    }

    private static Field findGameProfileField(Class<?> cls) {
        for (Field f : cls.getDeclaredFields()) {
            if (f.getType() == GameProfile.class) {
                f.setAccessible(true);
                return f;
            }
        }
        return null;
    }

    private static String getStateName(Object listener) {
        try {
            Field f = findStateField(listener.getClass());
            if (f != null) {
                Object val = f.get(listener);
                if (val instanceof Enum<?>) {
                    return ((Enum<?>) val).name();
                }
            }
        } catch (Throwable ignored) {}
        return null;
    }

    private static boolean setStateByName(Object listener, String stateName) {
        try {
            Field f = findStateField(listener.getClass());
            if (f == null) return false;
            Object[] constants = f.getType().getEnumConstants();
            if (constants == null) return false;
            for (Object c : constants) {
                if (c instanceof Enum<?> && stateName.equals(((Enum<?>) c).name())) {
                    f.set(listener, c);
                    return true;
                }
            }
        } catch (Throwable t) {
            E4mcClient.LOGGER.warn("e4all: failed setting login state {}", stateName, t);
        }
        return false;
    }
}
