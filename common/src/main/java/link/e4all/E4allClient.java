package link.e4all;

import com.mojang.brigadier.CommandDispatcher;
import io.netty.channel.Channel;
import io.netty.channel.local.LocalChannel;
import link.e4all.dialtone.DialtoneChannel;
import link.e4all.mixin.ServerCommonPacketListenerImplAccessor;
import link.e4all.natives.DesktopNatives;
import link.e4all.voice.VoiceControl;
import link.e4all.voice.VoiceControlPayload;
import link.e4all.voice.VoiceConnectionManager;
import net.minecraft.ChatFormatting;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.Commands;
import net.minecraft.commands.arguments.EntityArgument;
import net.minecraft.network.Connection;
import net.minecraft.network.chat.Component;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.commands.BanListCommands;
import net.minecraft.server.commands.BanPlayerCommands;
import net.minecraft.server.commands.PardonCommand;
import net.minecraft.server.commands.WhitelistCommand;
import net.minecraft.server.level.ServerPlayer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public class E4allClient {
    public static final String MOD_ID = "e4all";
    public static final Logger LOGGER = LoggerFactory.getLogger(E4allClient.MOD_ID);

    private static boolean requireManage(CommandSourceStack source) {
        if (canManage(source)) return true;
        Mirror.sendFailureToSource(source, Mirror.translatable("commands.help.failed"));
        return false;
    }

    private static boolean canManage(CommandSourceStack source) {
        if (source == null || source.getServer() == null) return false;
        MinecraftServer server = source.getServer();
        if (server.isDedicatedServer()) {
            return Mirror.hasPermission(source, 4);
        }
        try {
            if (Mirror.isSingleplayerOwner(server, source.getPlayerOrException())) {
                return true;
            }
        } catch (Throwable ignored) {}
        return Mirror.hasPermission(source, 2);
    }

    public static void init() {
        E4allTranslations.ensureInstalled();
        AndroidNatives.prepare();
        DesktopNatives.prepare();
        VoiceControlPayload.registerFabric();
        Config.INSTANCE.id();
        migrateRetiredInviteCodeUrl();
        migrateRetiredSignalingUrl();

        if (AndroidDetector.isAndroid()) {
            LOGGER.info("e4all: Android detected ({}); verifying native libraries in the background.", AndroidDetector.detect().reason());
        }
    }

    private static void migrateRetiredInviteCodeUrl() {
        String configured = Config.INSTANCE.inviteCodeServiceUrl.value();
        if (configured == null) return;
        String normalized = configured.trim().replaceAll("/+$", "");
        if (normalized.equalsIgnoreCase("https://invite.e4all.link")) {
            Config.INSTANCE.inviteCodeServiceUrl.setValue(Config.DEFAULT_INVITE_CODE_SERVICE_URL, true);
            LOGGER.info("e4all: updated the retired invite-code URL to the current service endpoint");
        }
    }

    private static void migrateRetiredSignalingUrl() {
        String configured = Config.INSTANCE.signalingServiceUrl.value();
        if (configured == null) return;
        String normalized = configured.trim().replaceAll("/+$", "");
        if (normalized.equalsIgnoreCase("https://e4all-p2p-signaling-worker.e4all.workers.dev")) {
            Config.INSTANCE.signalingServiceUrl.setValue(Config.DEFAULT_SIGNALING_SERVICE_URL, true);
            LOGGER.info("e4all: updated the retired signaling URL to the current service endpoint");
        }
    }

    private static void registerRestoredCommand(String name, Runnable register) {
        try {
            register.run();
        } catch (Throwable t) {
            LOGGER.warn("e4all: could not register restored dedicated-server command /{} on this MC version", name, t);
        }
    }

    public static void registerCommands(CommandDispatcher<CommandSourceStack> dispatcher) {
        if (dispatcher == null || dispatcher.getRoot().getChild("e4all") != null) {
            return;
        }
        if (Config.INSTANCE.restoreDedicatedCommands.value() && Agnos.isClient()) {
            registerRestoredCommand("banlist", () -> BanListCommands.register(dispatcher));
            registerRestoredCommand("ban", () -> BanPlayerCommands.register(dispatcher));
            registerRestoredCommand("pardon", () -> PardonCommand.register(dispatcher));
            registerRestoredCommand("whitelist", () -> WhitelistCommand.register(dispatcher));
        }

        var manageReq = Mirror.commandRequirement(E4allClient::canManage);

        dispatcher.register(
                Commands.literal("e4all")
                        .requires(Mirror.commandRequirement(src -> src.getServer() != null))
                        .then(Commands.literal("stop").requires(manageReq).executes(ctx -> {
                            if (!requireManage(ctx.getSource())) return 0;
                            if (SessionManager.stopCurrent()) {
                                Mirror.sendSuccessToSource(ctx.getSource(), Mirror.translatable("text.e4all_minecraft.closeServer"));
                            } else {
                                Mirror.sendFailureToSource(ctx.getSource(), Mirror.translatable("text.e4all_minecraft.serverAlreadyClosed"));
                            }
                            return 1;
                        }))
                        .then(Commands.literal("invite").requires(manageReq).executes(ctx -> {
                            if (!requireManage(ctx.getSource())) return 0;
                            QuiclimeSession session = SessionManager.current();
                            if (session == null) {
                                Mirror.sendFailureToSource(ctx.getSource(),
                                        Mirror.translatable("text.e4all_minecraft.shortInvite.noActiveSession"));
                                return 0;
                            }
                            QuiclimeSession.ShortInviteRequestResult result = session.requestShortInviteAsync();
                            switch (result) {
                                case STARTED:
                                    Mirror.sendSuccessToSource(ctx.getSource(),
                                            Mirror.translatable("text.e4all_minecraft.shortInvite.generating"));
                                    return 1;
                                case ALREADY_EXISTS:
                                    return 1;
                                case IN_PROGRESS:
                                    Mirror.sendFailureToSource(ctx.getSource(),
                                            Mirror.translatable("text.e4all_minecraft.shortInvite.inProgress"));
                                    return 0;
                                case NOT_READY:
                                    Mirror.sendFailureToSource(ctx.getSource(),
                                            Mirror.translatable("text.e4all_minecraft.shortInvite.notReady"));
                                    return 0;
                                case NOT_CONFIGURED:
                                    Mirror.sendFailureToSource(ctx.getSource(),
                                            Mirror.translatable("text.e4all_minecraft.shortInvite.unavailable"));
                                    return 0;
                                default:
                                    Mirror.sendFailureToSource(ctx.getSource(),
                                            Mirror.translatable("text.e4all_minecraft.shortInvite.noActiveSession"));
                                    return 0;
                            }
                        }))
                        .then(Commands.literal("doctor").requires(manageReq).executes(ctx -> {
                            if (!requireManage(ctx.getSource())) return 0;
                            var thread = new Thread(() -> {
                                LOGGER.info("generating e4all doctor report");
                                var server = ctx.getSource().getServer();
                                if (server != null) {
                                    server.execute(() -> Mirror.sendSuccessToSource(ctx.getSource(), Mirror.translatable("text.e4all_minecraft.doctor.start")));
                                    var diag = Doctor.doctor();
                                    LOGGER.info("e4all doctor report:\n{}", diag);
                                    server.execute(() -> {
                                        Mirror.sendSuccessToSource(ctx.getSource(), Mirror.literal(diag));
                                        try {
                                            LOGGER.info("{}", buildStatusReport(server));
                                        } catch (Throwable t) {
                                            LOGGER.warn("e4all: failed to collect status for doctor log", t);
                                        }
                                        try {
                                            LOGGER.info("{}", buildAllConnInfoReport(server));
                                        } catch (Throwable t) {
                                            LOGGER.warn("e4all: failed to collect conninfo for doctor log", t);
                                        }
                                    });
                                }
                            }, "e4all_minecraft-doctor");
                            thread.setDaemon(true);
                            thread.start();
                            return 1;
                        }))
                        .then(Commands.literal("info").executes(ctx -> {
                            Mirror.sendSuccessToSource(ctx.getSource(), infoMessage());
                            return 1;
                        }))
                        .then(Commands.literal("restart").requires(manageReq).executes(ctx -> {
                            if (!requireManage(ctx.getSource())) return 0;
                            if (SessionManager.restartCurrent()) {
                                Mirror.sendSuccessToSource(ctx.getSource(), Mirror.translatable("text.e4all_minecraft.restartingRelay"));
                            } else {
                                Mirror.sendFailureToSource(ctx.getSource(), Mirror.translatable("text.e4all_minecraft.error.noActiveSession"));
                            }
                            return 1;
                        }))
                        .then(Commands.literal("offlinemode").requires(manageReq)
                                .executes(ctx -> {
                                    if (!requireManage(ctx.getSource())) return 0;
                                    boolean current = Config.INSTANCE.offlineMode.value();
                                    boolean next = !current;
                                    return applyAuthMode(ctx.getSource(), next, Config.INSTANCE.uuidFixer.value());
                                })
                                .then(Commands.literal("online").executes(ctx -> {
                                    if (!requireManage(ctx.getSource())) return 0;
                                    return applyAuthMode(ctx.getSource(), false, false);
                                }))
                                .then(Commands.literal("offline").executes(ctx -> {
                                    if (!requireManage(ctx.getSource())) return 0;
                                    return applyAuthMode(ctx.getSource(), true, false);
                                }))
                                .then(Commands.literal("uuidfix").executes(ctx -> {
                                    if (!requireManage(ctx.getSource())) return 0;
                                    return applyAuthMode(ctx.getSource(), true, true);
                                })))
                        .then(Commands.literal("uuidfixer").requires(manageReq)
                                .executes(ctx -> {
                                    if (!requireManage(ctx.getSource())) return 0;
                                    boolean nextUuidFix = !Config.INSTANCE.uuidFixer.value();
                                    boolean nextOffline = nextUuidFix ? true : Config.INSTANCE.offlineMode.value();
                                    return applyAuthMode(ctx.getSource(), nextOffline, nextUuidFix);
                                })
                                .then(Commands.literal("on").executes(ctx -> {
                                    if (!requireManage(ctx.getSource())) return 0;
                                    return applyAuthMode(ctx.getSource(), true, true);
                                }))
                                .then(Commands.literal("off").executes(ctx -> {
                                    if (!requireManage(ctx.getSource())) return 0;
                                    return applyAuthMode(ctx.getSource(), Config.INSTANCE.offlineMode.value(), false);
                                }))
                                .then(Commands.literal("clear").executes(ctx -> {
                                    if (!requireManage(ctx.getSource())) return 0;
                                    int cleared = UuidFixer.clearCache();
                                    Mirror.sendSuccessToSource(ctx.getSource(),
                                            Mirror.translatable("text.e4all_minecraft.uuidFixerCleared", cleared));
                                    return 1;
                                }))
                                .then(Commands.literal("status").executes(ctx -> {
                                    if (!requireManage(ctx.getSource())) return 0;
                                    boolean offline = Config.INSTANCE.offlineMode.value();
                                    boolean uuidFix = Config.INSTANCE.uuidFixer.value();
                                    Mirror.sendSuccessToSource(ctx.getSource(),
                                            Mirror.translatable("text.e4all_minecraft.uuidFixerStatus",
                                                    offline ? "OFF" : "ON",
                                                    uuidFix ? "ON" : "OFF",
                                                    UuidFixer.cacheSize()));
                                    return 1;
                                })))
                        .then(Commands.literal("status").requires(manageReq).executes(ctx -> {
                            if (!requireManage(ctx.getSource())) return 0;
                            String report = buildStatusReport(ctx.getSource().getServer());
                            Mirror.sendSuccessToSource(ctx.getSource(), Mirror.literal(report));
                            return 1;
                        }))
                        .then(Commands.literal("conninfo").requires(manageReq).executes(ctx -> {
                                    if (!requireManage(ctx.getSource())) return 0;
                                    String report = buildAllConnInfoReport(ctx.getSource().getServer());
                                    Mirror.sendSuccessToSource(ctx.getSource(), Mirror.literal(report));
                                    return 1;
                                })
                                .then(Commands.argument("player", Mirror.playerArgument()).executes(ctx -> {
                                    if (!requireManage(ctx.getSource())) return 0;
                                    var player = EntityArgument.getPlayer(ctx, "player");
                                    var connection = resolveConnection(player);
                                    if (connection == null) {
                                        Mirror.sendFailureToSource(ctx.getSource(),
                                                Mirror.translatable("text.e4all_minecraft.conninfo.unavailable", Mirror.getString(player.getName())));
                                        return 0;
                                    }
                                    var diag = ((DialtoneConnectionExtensions) connection).e4mc$connInfo();
                                    LOGGER.info("e4all connection information report for {}:\n{}", Mirror.getString(player.getName()), diag);
                                    Mirror.sendSuccessToSource(ctx.getSource(), Mirror.literal(diag));
                                    return 1;
                                })))
                        .then(Commands.literal("voice").executes(ctx -> {
                                    Mirror.sendFailureToSource(ctx.getSource(),
                                            Mirror.translatable("text.e4all_minecraft.voice.usage"));
                                    return 0;
                                })
                                .then(Commands.literal("retry").executes(ctx -> {
                                    var source = ctx.getSource();
                                    if (source.getServer() == null) return 0;
                                    try {
                                        var player = source.getPlayerOrException();
                                        if (Mirror.isSingleplayerOwner(source.getServer(), player)) {
                                            int count = link.e4all.voice.HostVoiceNegotiator.INSTANCE.retryForAll(source.getServer());
                                            Mirror.sendSuccessToSource(source, Mirror.translatable(count > 0
                                                    ? "text.e4all_minecraft.voice.retryHost"
                                                    : "text.e4all_minecraft.voice.retryNoGuests"));
                                        } else {
                                            if (link.e4all.voice.HostVoiceNegotiator.INSTANCE.retryForPlayer(player)) {
                                                Mirror.sendSuccessToSource(source, Mirror.translatable("text.e4all_minecraft.voice.retrying"));
                                            } else {
                                                Mirror.sendFailureToSource(source, Mirror.translatable("text.e4all_minecraft.voice.retryLocalSkipped"));
                                                return 0;
                                            }
                                        }
                                    } catch (com.mojang.brigadier.exceptions.CommandSyntaxException notPlayer) {
                                        int count = link.e4all.voice.HostVoiceNegotiator.INSTANCE.retryForAll(source.getServer());
                                        Mirror.sendSuccessToSource(source, Mirror.translatable(count > 0
                                                ? "text.e4all_minecraft.voice.retryHost"
                                                : "text.e4all_minecraft.voice.retryNoGuests"));
                                    }
                                    return 1;
                                })
                                .then(Commands.argument("player", Mirror.playerArgument()).requires(manageReq).executes(ctx -> {
                                    if (!requireManage(ctx.getSource())) return 0;
                                    var target = EntityArgument.getPlayer(ctx, "player");
                                    if (link.e4all.voice.HostVoiceNegotiator.INSTANCE.retryForPlayer(target)) {
                                        Mirror.sendSuccessToSource(ctx.getSource(), Mirror.translatable("text.e4all_minecraft.voice.retryHost"));
                                        return 1;
                                    }
                                    Mirror.sendFailureToSource(ctx.getSource(), Mirror.translatable("text.e4all_minecraft.voice.retryLocalSkipped"));
                                    return 0;
                                }))))
        );

        // Register /e4mc as alias for backwards compatibility
        dispatcher.register(
                Commands.literal("e4mc")
                        .redirect(dispatcher.getRoot().getChild("e4all"))
        );
    }

    private static int applyAuthMode(CommandSourceStack source, boolean offline, boolean uuidFixer) {
        Config.INSTANCE.offlineMode.setValue(offline, true);
        Config.INSTANCE.uuidFixer.setValue(uuidFixer, true);
        String key = !offline
                ? "text.e4all_minecraft.offlineModeDisabled"
                : (uuidFixer ? "text.e4all_minecraft.offlineModeUuidFixEnabled" : "text.e4all_minecraft.offlineModeEnabled");
        Mirror.sendSuccessToSource(source, Mirror.translatable(key));
        Mirror.sendSuccessToSource(source,
                Mirror.style(Mirror.translatable("text.e4all_minecraft.offlineModeNote"),
                        ChatFormatting.GRAY, null, null, null));
        if (offline && !isWhitelistEnabled(source.getServer())) {
            Mirror.sendSuccessToSource(source,
                    Mirror.translatable("text.e4all_minecraft.offlineModeWhitelistHint"));
        }
        return 1;
    }

    static boolean isWhitelistEnabled(MinecraftServer server) {
        if (server != null) {
            try {
                if (server.getPlayerList() != null && server.getPlayerList().isUsingWhitelist()) {
                    return true;
                }
            } catch (Throwable ignored) {}
        }
        try {
            return Config.INSTANCE.useWhiteList.value();
        } catch (Throwable ignored) {
            return false;
        }
    }

    static Connection resolveConnection(ServerPlayer player) {
        if (player == null || player.connection == null) return null;
        if (player.connection instanceof ServerCommonPacketListenerImplAccessor accessor) {
            return accessor.getConnection();
        }
        return VoiceControl.getConnectionFromListener(player.connection);
    }

    static String classifyTransport(Connection connection) {
        if (connection == null) return "unknown";
        Channel ch = connection instanceof DialtoneConnectionExtensions ext ? ext.e4mc$channel() : null;
        if (ch instanceof DialtoneChannel) return "Dialtone P2P";
        if (ch != null && ch.getClass().getSimpleName().contains("QuicStream")) return "Relay";
        if (ch instanceof LocalChannel) return "Local";
        if (E4allTunnels.isTunnel(connection)) return "Tunnel";
        return "Direct LAN";
    }

    public static String buildAllConnInfoReport(MinecraftServer server) {
        if (server == null || server.getPlayerList() == null) {
            return "e4all conninfo: no active server";
        }
        var players = server.getPlayerList().getPlayers();
        if (players.isEmpty()) {
            return "e4all conninfo: no players connected";
        }
        StringBuilder sb = new StringBuilder("e4all conninfo:");
        for (ServerPlayer player : players) {
            Connection conn = resolveConnection(player);
            String info = conn instanceof DialtoneConnectionExtensions ext
                    ? ext.e4mc$connInfo()
                    : (conn == null ? "unavailable" : conn.getClass().getSimpleName());
            sb.append("\n  - ").append(player.getScoreboardName()).append(": ").append(info);
        }
        return sb.toString();
    }

    public static String buildStatusReport(MinecraftServer server) {
        StringBuilder sb = new StringBuilder();
        QuiclimeSession session = SessionManager.current();
        boolean ownsSession = session != null && (server == null || session.ownsServer(server));
        sb.append("e4all status:\n");
        if (!ownsSession || session == null) {
            sb.append("  session: none\n");
        } else {
            sb.append("  session: ").append(session.state).append('\n');
            if (session.state == QuiclimeSession.State.STARTING
                    || session.state == QuiclimeSession.State.STARTED) {
                boolean hideDomain = false;
                try { hideDomain = Config.INSTANCE.hideDomainInChat.value(); } catch (Throwable ignored) {}
                String domain = session.assignedDomain == null ? "(pending)" : (hideDomain ? "(hidden)" : session.assignedDomain);
                sb.append("  domain: ").append(domain).append('\n');
                int port = session.localPort();
                if (port > 0) {
                    sb.append("  local port: ").append(port).append('\n');
                }
            }
        }
        boolean offline = false;
        boolean uuidFix = false;
        try {
            offline = Config.INSTANCE.offlineMode.value();
            uuidFix = Config.INSTANCE.uuidFixer.value();
        } catch (Throwable ignored) {}
        String authDesc = !offline ? "Online Mode (Microsoft)" : (uuidFix ? "Offline Mode (UUID Fix)" : "Offline Mode");
        sb.append("  auth: ").append(authDesc)
                .append(" | whitelist: ").append(isWhitelistEnabled(server) ? "ON" : "OFF").append('\n');
        boolean nativeOk = link.e4all.natives.BundledNatives.isLoaded();
        sb.append("  natives: ").append(nativeOk ? "ready" : "unavailable")
                .append(" | active voice P2P streams: ").append(VoiceConnectionManager.INSTANCE.activeStreamCount());

        if (server != null && server.getPlayerList() != null) {
            var players = server.getPlayerList().getPlayers();
            sb.append("\n  players (").append(players.size()).append("):");
            for (ServerPlayer player : players) {
                Connection conn = resolveConnection(player);
                String transport = classifyTransport(conn);
                boolean hasVoice = VoiceConnectionManager.INSTANCE.hasStream(Mirror.getEntityUuid(player));
                sb.append("\n    - ").append(player.getScoreboardName())
                        .append(": ").append(transport)
                        .append(" | voice=").append(hasVoice ? "P2P" : "none");
            }
        }
        return sb.toString();
    }

    public static final String DISCORD_URL = "https://discord.gg/mUYW9Rw2ae";
    private static final String GITHUB_URL = "https://github.com/Synquox/e4all";

    public static Component infoMessage() {
        Component githubLink = Mirror.style(
                Mirror.literal(GITHUB_URL),
                ChatFormatting.AQUA,
                null,
                Mirror.openUrlEvent(GITHUB_URL),
                null
        );
        Component discordLink = Mirror.style(
                Mirror.literal(DISCORD_URL),
                ChatFormatting.AQUA,
                null,
                Mirror.openUrlEvent(DISCORD_URL),
                null
        );
        Component line1 = Mirror.append(
                Mirror.translatable("text.e4all_minecraft.info.tagline"),
                Mirror.append(Mirror.literal(" "),
                        Mirror.translatable("text.e4all_minecraft.info.github")));
        Component githubLine = Mirror.append(line1, githubLink);
        Component discordLine = Mirror.append(
                Mirror.translatable("text.e4all_minecraft.info.discord"),
                discordLink);
        return Mirror.append(githubLine, Mirror.append(Mirror.literal("\n"), discordLine));
    }

    public static Component welcomeHeader() {
        Component discordLink = Mirror.style(
                Mirror.literal(DISCORD_URL),
                ChatFormatting.AQUA,
                null,
                Mirror.openUrlEvent(DISCORD_URL),
                null
        );
        return Mirror.append(
                Mirror.translatable("text.e4all_minecraft.welcome.header"),
                discordLink);
    }
}
