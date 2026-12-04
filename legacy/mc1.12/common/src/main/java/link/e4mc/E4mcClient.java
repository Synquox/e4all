package link.e4mc;

import dev.xhyrom.e4mc.cloudflared.CloudflaredWrapper;
import io.netty.channel.ChannelHandler;
import io.netty.channel.EventLoopGroup;
import link.e4all.dialtone.DialtoneAmbientSession;
import link.e4all.dialtone.DialtoneRelayMap;
import link.e4all.natives.DesktopNatives;
import link.e4all.voice.ClientVoiceNegotiator;
import link.e4all.voice.HostVoiceNegotiator;
import link.e4all.voice.VoiceConnectionManager;
import link.e4all.voice.VoiceEndpointStack;
import link.e4mc.command.CommandE4mc;
import link.e4mc.platform.Services;
import link.e4mc.session.CloudflaredHostSession;
import link.e4mc.session.E4mcSession;
import link.e4mc.session.QuiclimeSession;
import net.minecraft.client.Minecraft;
import net.minecraft.command.CommandBase;
import net.minecraft.command.server.CommandBanPlayer;
import net.minecraft.command.server.CommandListBans;
import net.minecraft.command.server.CommandPardonPlayer;
import net.minecraft.command.server.CommandWhitelist;
import net.minecraft.server.MinecraftServer;
import net.minecraft.util.text.ITextComponent;
import net.minecraft.util.text.TextComponentString;
import org.tinylog.Logger;
import org.tinylog.TaggedLogger;

import java.net.ServerSocket;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

public class E4mcClient {
    public static final String MOD_ID = "e4all_legacy";

    public static volatile E4mcSession session;
    public static volatile MinecraftServer activeServer;
    public static final Object SESSION_LOCK = new Object();
    public static volatile int localRelayPort;
    public static final TaggedLogger LOGGER = Logger.tag(MOD_ID);

    private static volatile ChannelHandler lastMcChildHandler;
    private static volatile EventLoopGroup lastMcGroup;
    private static volatile MinecraftServer lastOwnerServer;

    private static final Map<String, Integer> activeProxies = new ConcurrentHashMap<>();
    private static final Map<String, CloudflaredWrapper> activeProxyProcesses = new ConcurrentHashMap<>();
    private static final int MAX_ACTIVE_PROXIES = 16;
    private static boolean cloudflaredAvailable = false;

    public static void init() {
        Config.INSTANCE.id();
        link.e4all.UuidFixer.configure(Services.AGNOS.configDir(), null);
        DialtoneRelayMap.setUrl(Config.INSTANCE.dialtoneRelayMap.value());
        DesktopNatives.prepare(Services.AGNOS.configDir(), msg -> {
            if (Services.AGNOS.isClient()) {
                sendClientMessage(new TextComponentString(msg));
            }
        });

        try {
            CloudflaredWrapper.init();
            cloudflaredAvailable = true;
        } catch (Exception e) {
            LOGGER.error(e, "failed to initialize cloudflared");
            LOGGER.error("cloudflared backend will be disabled; falling back to quiclime.");
            cloudflaredAvailable = false;
        }

        Runtime.getRuntime().addShutdownHook(new Thread(() -> {
            synchronized (SESSION_LOCK) {
                if (session != null) {
                    session.stop();
                    session = null;
                }
            }
            HostVoiceNegotiator.INSTANCE.stop();
            VoiceConnectionManager.INSTANCE.closeAll();
            ClientVoiceNegotiator.INSTANCE.stop();
            VoiceEndpointStack.INSTANCE.stop();
            DialtoneAmbientSession.INSTANCE.stop();
            cleanupClientProxies();
        }, "e4all-legacy-shutdown-hook"));
    }

    public static void sendClientMessage(final ITextComponent message) {
        if (message == null || !Services.AGNOS.isClient()) {
            return;
        }
        try {
            final Minecraft mc = Minecraft.getMinecraft();
            if (mc != null) {
                mc.addScheduledTask(() -> {
                    if (mc.ingameGUI != null && mc.ingameGUI.getChatGUI() != null) {
                        mc.ingameGUI.getChatGUI().printChatMessage(message);
                    }
                });
            }
        } catch (Throwable t) {
            LOGGER.warn(t, "Failed to dispatch client chat message");
        }
    }

    private static void ensureProxyCapacity() {
        if (activeProxies.size() >= MAX_ACTIVE_PROXIES) {
            evictOldestProxy();
        }
    }

    private static void evictOldestProxy() {
        synchronized (activeProxies) {
            if (activeProxies.isEmpty()) {
                return;
            }

            String hostToEvict = activeProxies.keySet().iterator().next();
            activeProxies.remove(hostToEvict);
            CloudflaredWrapper wrapper = activeProxyProcesses.remove(hostToEvict);

            if (wrapper != null) {
                try {
                    wrapper.stop();
                } catch (Exception e) {
                    LOGGER.error(e, "failed to stop cloudflared client proxy for host {} during eviction", hostToEvict);
                }
            }
        }
    }

    public static void startHostSession() {
        startHostSession(lastMcChildHandler, lastMcGroup, lastOwnerServer);
    }

    public static void startHostSession(ChannelHandler childHandler, EventLoopGroup group, MinecraftServer server) {
        if (!Config.INSTANCE.hostEnabled.value()) {
            return;
        }
        synchronized (SESSION_LOCK) {
            if (childHandler != null) {
                lastMcChildHandler = childHandler;
            }
            if (group != null) {
                lastMcGroup = group;
            }
            if (server != null) {
                lastOwnerServer = server;
                activeServer = server;
            }

            E4mcSession existing = session;
            if (existing instanceof QuiclimeSession && ((QuiclimeSession) existing).ownsServer(lastOwnerServer)
                    && (existing.getState() == E4mcSession.State.STARTING
                    || existing.getState() == E4mcSession.State.STARTED)) {
                LOGGER.info("e4all: session already active for this world, keeping it");
                return;
            }
            if (existing != null && existing.getState() != E4mcSession.State.STOPPED) {
                existing.stop();
            }

            if (Config.INSTANCE.backend.value() == Config.Backend.CLOUDFLARED) {
                if (cloudflaredAvailable) {
                    session = new CloudflaredHostSession();
                } else {
                    LOGGER.error("cloudflared backend selected in config, but cloudflared is not available. falling back to quiclime.");
                    session = new QuiclimeSession(lastMcChildHandler, lastMcGroup, lastOwnerServer);
                }
            } else {
                session = new QuiclimeSession(lastMcChildHandler, lastMcGroup, lastOwnerServer);
            }

            session.startAsync();
        }
    }

    public static void stopHostSessionForServer(MinecraftServer server) {
        synchronized (SESSION_LOCK) {
            E4mcSession s = session;
            if (s != null) {
                if (s instanceof QuiclimeSession) {
                    QuiclimeSession qs = (QuiclimeSession) s;
                    if (qs.ownerServer() == null || qs.ownsServer(server)) {
                        if (qs.getState() != E4mcSession.State.STOPPED) {
                            qs.stop();
                        }
                    }
                } else if (s.getState() != E4mcSession.State.STOPPED) {
                    s.stop();
                }
            }
        }
        try {
            HostVoiceNegotiator.INSTANCE.stop();
            VoiceConnectionManager.INSTANCE.closeAll();
        } catch (Throwable ignored) {
        }
    }

    public static void cleanupClientProxies() {
        for (CloudflaredWrapper wrapper : activeProxyProcesses.values()) {
            try {
                wrapper.stop();
            } catch (Exception e) {
                LOGGER.error(e, "failed to stop cloudflared client proxy during cleanup");
            }
        }

        activeProxyProcesses.clear();
        activeProxies.clear();
    }

    public static int getOrCreateClientProxy(String host) {
        if (!cloudflaredAvailable) {
            LOGGER.error("cannot create cloudflared client proxy for host {} because cloudflared is not available.", host);
            throw new IllegalStateException(
                    "cloudflared is not available; cannot create client proxy for host: " + host
            );
        }

        ensureProxyCapacity();

        return activeProxies.computeIfAbsent(host, targetHost -> {
            try (ServerSocket s = new ServerSocket(0)) {
                int port = s.getLocalPort();
                CloudflaredWrapper wrapper = new CloudflaredWrapper();
                wrapper.startClientProxy(targetHost, port);

                activeProxyProcesses.put(targetHost, wrapper);
                return port;
            } catch (Exception e) {
                throw new IllegalStateException(
                        "failed to allocate port for cloudflared proxy on host: " + targetHost, e
                );
            }
        });
    }

    public static List<CommandBase> commands() {
        if (Services.AGNOS.isClient() && Config.INSTANCE.restoreDedicatedCommands.value()) {
            return Arrays.asList(
                    new CommandBanPlayer(),
                    new CommandListBans(),
                    new CommandPardonPlayer(),
                    new CommandWhitelist(),
                    new CommandE4mc()
            );
        } else {
            return Collections.singletonList(
                    new CommandE4mc()
            );
        }
    }
}
