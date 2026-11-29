package link.e4all;

import io.netty.channel.ChannelHandler;
import io.netty.channel.EventLoopGroup;
import net.minecraft.server.MinecraftServer;

public final class SessionManager {
    private static final Object LOCK = new Object();
    private static volatile QuiclimeSession session;

    private SessionManager() {}

    public static QuiclimeSession current() {
        return session;
    }

    public static boolean isHosting(MinecraftServer server) {
        QuiclimeSession s = session;
        return s != null && s.ownsServer(server);
    }

    public static boolean ownsActiveSession(MinecraftServer server) {
        QuiclimeSession s = session;
        return s == null || s.ownsServer(server);
    }

    public static boolean startForServer(ChannelHandler childHandler, EventLoopGroup group, MinecraftServer server, int localPort) {
        synchronized (LOCK) {
            QuiclimeSession existing = session;
            if (existing != null && existing.ownsServer(server)
                    && (existing.state == QuiclimeSession.State.STARTING
                        || existing.state == QuiclimeSession.State.STARTED)) {
                E4allClient.LOGGER.info("e4all: relay session already active for this world (state: {}), keeping it",
                        existing.state);
                return false;
            }

            if (existing != null) {
                E4allClient.LOGGER.info("e4all: dropping stale relay session (state: {}, owns this world: {}), starting the new one",
                        existing.state, existing.ownsServer(server));
                session = null;
                existing.stop(); // asynchronous, never blocks the server thread
            }

            QuiclimeSession created = new QuiclimeSession(childHandler, group, server, localPort);
            session = created;
            E4allClient.LOGGER.info("e4all: starting a relay session for the current world ({})",
                    ServerStartupTracker.describe(server));
            long readyTimeout = 0L;
            try {
                readyTimeout = Config.INSTANCE.loginReadyTimeoutMs.value();
            } catch (Throwable ignored) {}
            E4allClient.LOGGER.info("e4all: guest logins are admitted once this world is ticking, "
                    + "owns the tunnel and has a player in it (login ready timeout: {} ms)", readyTimeout);
            created.startAsync();
            return true;
        }
    }

    public static void stopIfOwns(MinecraftServer server, String stopReason, String keepReason) {
        synchronized (LOCK) {
            QuiclimeSession current = session;
            if (current == null) return;
            if (!current.ownsServer(server)) {
                if (current.state == QuiclimeSession.State.STOPPED) {
                    session = null;
                    return;
                }
                if (keepReason != null) {
                    E4allClient.LOGGER.info(keepReason);
                }
                return;
            }
            if (current.state != QuiclimeSession.State.STOPPED) {
                if (stopReason != null) {
                    E4allClient.LOGGER.info(stopReason);
                }
                current.stop();
            }
            session = null;
            try { link.e4all.voice.HostVoiceNegotiator.INSTANCE.stop(); } catch (Throwable ignored) {}
            LOCK.notifyAll();
        }
    }

    public static boolean stopCurrent() {
        synchronized (LOCK) {
            QuiclimeSession current = session;
            if (current != null && current.state != QuiclimeSession.State.STOPPED) {
                current.stop();
                try { link.e4all.voice.HostVoiceNegotiator.INSTANCE.stop(); } catch (Throwable ignored) {}
                return true;
            }
            return false;
        }
    }

    public static boolean restartCurrent() {
        synchronized (LOCK) {
            QuiclimeSession current = session;
            if (current == null) {
                return false;
            }
            ChannelHandler rawHandler = current.handler;
            EventLoopGroup group = current.group;
            MinecraftServer owner = current.ownerServer();
            int port = current.localPort();
            if (current.state != QuiclimeSession.State.STOPPED) {
                current.stopSync();
            }
            QuiclimeSession restarted = new QuiclimeSession(rawHandler, group, owner, port);
            session = restarted;
            restarted.startAsync();
            return true;
        }
    }
}
