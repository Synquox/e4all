package link.e4mc;

import com.mojang.authlib.GameProfile;
import link.e4all.UuidFixer;
import link.e4mc.platform.Services;
import net.minecraft.client.Minecraft;
import net.minecraft.network.NetworkManager;
import net.minecraft.server.MinecraftServer;

import java.lang.reflect.Field;
import java.util.UUID;
import java.util.function.Consumer;

public final class LoginUuidFixHelper {
    private static final String HOST_IMPERSONATION_MSG =
            "e4all: You cannot join with the host's username while Offline Mode is enabled.";

    private LoginUuidFixHelper() {}

    public static boolean isOwnerUsername(MinecraftServer server, String username) {
        if (server == null || username == null || username.isEmpty() || server.isDedicatedServer()) {
            return false;
        }
        try {
            String owner = server.getServerOwner();
            if (owner != null && username.equalsIgnoreCase(owner)) {
                return true;
            }
        } catch (Throwable ignored) {}
        try {
            if (Services.AGNOS.isClient() && Minecraft.getMinecraft().getSession() != null) {
                String clientName = Minecraft.getMinecraft().getSession().getUsername();
                if (clientName != null && username.equalsIgnoreCase(clientName)) {
                    return true;
                }
            }
        } catch (Throwable ignored) {}
        return false;
    }

    public static boolean isOwnerUuid(MinecraftServer server, UUID uuid) {
        if (server == null || uuid == null || server.isDedicatedServer()) {
            return false;
        }
        try {
            if (Services.AGNOS.isClient() && Minecraft.getMinecraft().getSession() != null) {
                GameProfile gp = Minecraft.getMinecraft().getSession().getProfile();
                if (gp != null && uuid.equals(gp.getId())) {
                    return true;
                }
            }
        } catch (Throwable ignored) {}
        return false;
    }

    public static boolean preventHostImpersonation(
            Object loginListener,
            NetworkManager networkManager,
            GameProfile requestedProfile,
            Consumer<String> disconnectFn) {
        if (!Config.INSTANCE.offlineMode.value() || networkManager == null || networkManager.isLocalChannel()) {
            return false;
        }
        MinecraftServer server = findServer(loginListener);
        String username = requestedProfile != null ? requestedProfile.getName() : null;
        if (isOwnerUsername(server, username)) {
            disconnectFn.accept(HOST_IMPERSONATION_MSG);
            return true;
        }
        return false;
    }

    public static void resolveOfflineUuidTail(
            final Object loginListener,
            final NetworkManager networkManager,
            final Consumer<String> disconnectFn) {
        if (loginListener == null || networkManager == null) return;
        if (!Config.INSTANCE.offlineMode.value()
                || !Config.INSTANCE.uuidFixer.value()
                || networkManager.isLocalChannel()) {
            return;
        }
        if (!"READY_TO_ACCEPT".equals(getStateName(loginListener))) {
            return;
        }
        final MinecraftServer server = findServer(loginListener);
        if (server == null) return;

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
                Runnable applyResolved = new Runnable() {
                    @Override
                    public void run() {
                        if (!networkManager.isChannelOpen()) return;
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
                    }
                };
                if (server instanceof ServerTaskScheduler) {
                    ((ServerTaskScheduler) server).e4all$scheduleServerTask(applyResolved);
                } else {
                    applyResolved.run();
                }
            });
        } catch (Throwable t) {
            E4mcClient.LOGGER.warn("e4all: UUID Fixer login hook failed", t);
        }
    }

    private static MinecraftServer findServer(Object listener) {
        if (listener != null) {
            try {
                for (Field f : listener.getClass().getDeclaredFields()) {
                    if (MinecraftServer.class.isAssignableFrom(f.getType())) {
                        f.setAccessible(true);
                        Object v = f.get(listener);
                        if (v instanceof MinecraftServer) return (MinecraftServer) v;
                    }
                }
            } catch (Throwable ignored) {}
        }
        return MinecraftServer.getServer();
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
