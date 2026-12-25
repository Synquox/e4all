package link.e4mc;

import io.netty.channel.ChannelHandler;
import io.netty.channel.EventLoopGroup;
import link.e4all.dialtone.DialtoneAmbientSession;
import link.e4all.dialtone.DialtoneRelayMap;
import link.e4all.natives.DesktopNatives;
import link.e4mc.command.CommandE4mc;
import link.e4mc.platform.Services;
import net.minecraft.client.Minecraft;
import net.minecraft.command.CommandBase;
import net.minecraft.command.server.CommandBanPlayer;
import net.minecraft.command.server.CommandListBans;
import net.minecraft.command.server.CommandPardonPlayer;
import net.minecraft.command.server.CommandWhitelist;
import net.minecraft.server.MinecraftServer;
import net.minecraft.util.ChatComponentText;
import net.minecraft.util.IChatComponent;
import org.tinylog.Logger;
import org.tinylog.TaggedLogger;

import java.util.Arrays;
import java.util.Collections;
import java.util.List;

public class E4mcClient {
    public static final String MOD_ID = "e4all_legacy";

    public static volatile QuiclimeSession session;
    public static final Object SESSION_LOCK = new Object();
    public static volatile int localRelayPort;
    public static final TaggedLogger LOGGER = Logger.tag(MOD_ID);

    private static volatile ChannelHandler lastMcChildHandler;
    private static volatile EventLoopGroup lastMcGroup;
    private static volatile MinecraftServer lastOwnerServer;

    public static void init() {
        Config.INSTANCE.id();
        migrateRetiredInviteCodeUrl();
        link.e4all.UuidFixer.configure(Services.AGNOS.configDir(), null);
        DialtoneRelayMap.setUrl(Config.INSTANCE.dialtoneRelayMap.value());
        DesktopNatives.prepare(Services.AGNOS.configDir(), msg -> {
            if (Services.AGNOS.isClient()) {
                sendClientMessage(new ChatComponentText(msg));
            }
        });

        Runtime.getRuntime().addShutdownHook(new Thread(() -> {
            synchronized (SESSION_LOCK) {
                if (session != null) {
                    session.stop();
                    session = null;
                }
            }
            DialtoneAmbientSession.INSTANCE.stop();
        }, "e4all-legacy-shutdown-hook"));
    }

    private static void migrateRetiredInviteCodeUrl() {
        String configured = Config.INSTANCE.inviteCodeServiceUrl.value();
        if (configured == null) return;
        String normalized = configured.trim().replaceAll("/+$", "");
        if (normalized.equalsIgnoreCase("https://invite.e4all.link")) {
            Config.INSTANCE.inviteCodeServiceUrl.setValue(Config.DEFAULT_INVITE_CODE_SERVICE_URL);
            LOGGER.info("Updated the retired invite-code URL to the current service endpoint");
        }
    }

    public static void sendClientMessage(final IChatComponent message) {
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
            }

            QuiclimeSession existing = session;
            if (existing != null && existing.ownsServer(lastOwnerServer)
                    && (existing.state == QuiclimeSession.State.STARTING
                    || existing.state == QuiclimeSession.State.STARTED)) {
                LOGGER.info("e4all: session already active for this world, keeping it");
                return;
            }
            if (existing != null && existing.state != QuiclimeSession.State.STOPPED) {
                existing.stop();
            }

            session = new QuiclimeSession(lastMcChildHandler, lastMcGroup, lastOwnerServer);
            session.startAsync();
        }
    }

    public static void stopHostSessionForServer(MinecraftServer server) {
        synchronized (SESSION_LOCK) {
            QuiclimeSession s = session;
            if (s != null) {
                if (s.ownerServer() == null || s.ownsServer(server)) {
                    if (s.state != QuiclimeSession.State.STOPPED) {
                        s.stop();
                    }
                }
            }
        }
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
