package link.e4mc.command;

import com.mojang.brigadier.CommandDispatcher;
import com.mojang.brigadier.exceptions.CommandSyntaxException;
import com.mojang.brigadier.tree.LiteralCommandNode;
import link.e4all.DialtoneConnectionExtensions;
import link.e4all.natives.DesktopNativeFamily;
import link.e4all.natives.DesktopNatives;
import link.e4all.natives.NativeDownloader;
import link.e4all.voice.HostVoiceNegotiator;
import link.e4all.voice.Mc116VoiceBridge;
import link.e4all.voice.VoiceBridge;
import link.e4all.voice.VoiceConnectionManager;
import link.e4mc.Config;
import link.e4mc.E4mcClient;
import link.e4mc.QuiclimeSession;
import link.e4mc.platform.Services;
import net.minecraft.client.Minecraft;
import net.minecraft.commands.CommandRuntimeException;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.Commands;
import net.minecraft.commands.arguments.EntityArgument;
import net.minecraft.network.Connection;
import net.minecraft.network.chat.TextComponent;
import net.minecraft.network.chat.TranslatableComponent;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerPlayer;

import java.util.function.Predicate;

public class CommandE4mc {
    private static boolean canManage(CommandSourceStack src) {
        if (src == null || src.getServer() == null) {
            return false;
        }
        if (src.getServer().isDedicatedServer()) {
            return src.hasPermission(4);
        }
        try {
            return src.getServer().isSingleplayerOwner(src.getPlayerOrException().getGameProfile());
        } catch (CommandSyntaxException e) {
            return src.hasPermission(4);
        }
    }

    private static int applyAuthMode(CommandSourceStack source, boolean offline, boolean uuidFix) {
        Config.INSTANCE.offlineMode.setValue(offline);
        Config.INSTANCE.uuidFixer.setValue(uuidFix);
        if (Services.AGNOS.isClient() && Minecraft.getInstance().getSingleplayerServer() != null) {
            Minecraft.getInstance().getSingleplayerServer().setUsesAuthentication(!offline);
        }
        String desc = !offline
                ? "Offline mode disabled (Online Mode)."
                : (uuidFix ? "Offline mode + UUID Fix enabled." : "Offline mode enabled.");
        source.sendSuccess(new TextComponent("e4all: " + desc), false);
        return 1;
    }

    public static void register(CommandDispatcher<CommandSourceStack> dispatcher) {
        Predicate<CommandSourceStack> manageReq = CommandE4mc::canManage;
        LiteralCommandNode<CommandSourceStack> node = dispatcher.register(
                Commands.literal("e4all")
                        .requires(src -> src.getServer() != null)
                        .then(Commands.literal("offline").requires(manageReq)
                                .executes(context -> applyAuthMode(context.getSource(), !Config.INSTANCE.offlineMode.value(), Config.INSTANCE.uuidFixer.value()))
                                .then(Commands.literal("online").executes(context -> applyAuthMode(context.getSource(), false, false)))
                                .then(Commands.literal("offline").executes(context -> applyAuthMode(context.getSource(), true, false)))
                                .then(Commands.literal("uuidfix").executes(context -> applyAuthMode(context.getSource(), true, true))))
                        .then(Commands.literal("uuidfixer").requires(manageReq)
                                .executes(context -> {
                                    boolean nextUuidFix = !Config.INSTANCE.uuidFixer.value();
                                    boolean nextOffline = nextUuidFix ? true : Config.INSTANCE.offlineMode.value();
                                    return applyAuthMode(context.getSource(), nextOffline, nextUuidFix);
                                })
                                .then(Commands.literal("on").executes(context -> applyAuthMode(context.getSource(), true, true)))
                                .then(Commands.literal("off").executes(context -> applyAuthMode(context.getSource(), Config.INSTANCE.offlineMode.value(), false)))
                                .then(Commands.literal("clear").executes(context -> {
                                    int cleared = link.e4all.UuidFixer.clearCache();
                                    context.getSource().sendSuccess(new TextComponent("e4all: Cleared " + cleared + " cached UUID entries."), false);
                                    return 1;
                                }))
                                .then(Commands.literal("status").executes(context -> {
                                    boolean offline = Config.INSTANCE.offlineMode.value();
                                    boolean uuidFix = Config.INSTANCE.uuidFixer.value();
                                    context.getSource().sendSuccess(new TextComponent(
                                            "e4all: Online Mode: " + (offline ? "OFF" : "ON")
                                                    + " | UUID Fixer: " + (uuidFix ? "ON" : "OFF")
                                                    + " | Cached UUIDs: " + link.e4all.UuidFixer.cacheSize()), false);
                                    return 1;
                                })))
                        .then(Commands.literal("stop").requires(manageReq)
                                .executes(context -> {
                                    synchronized (E4mcClient.SESSION_LOCK) {
                                        if (E4mcClient.session != null && E4mcClient.session.state != QuiclimeSession.State.STOPPED) {
                                            E4mcClient.session.stop();
                                            context.getSource().sendSuccess(new TranslatableComponent("text.e4mc_minecraft.closeServer"), true);
                                        } else {
                                            context.getSource().sendSuccess(new TranslatableComponent("text.e4mc_minecraft.serverAlreadyClosed"), true);
                                        }
                                    }
                                    return 1;
                                }))
                        .then(Commands.literal("restart").requires(manageReq)
                                .executes(context -> {
                                    synchronized (E4mcClient.SESSION_LOCK) {
                                        if (E4mcClient.session != null) {
                                            io.netty.channel.ChannelHandler handler = E4mcClient.session.mcChildHandler();
                                            io.netty.channel.EventLoopGroup group = E4mcClient.session.mcGroup();
                                            MinecraftServer owner = E4mcClient.session.ownerServer();
                                            if (E4mcClient.session.state != QuiclimeSession.State.STOPPED) {
                                                E4mcClient.session.stop();
                                            }
                                            E4mcClient.session = new QuiclimeSession(handler, group, owner);
                                            E4mcClient.session.startAsync();
                                            context.getSource().sendSuccess(new TextComponent("e4all: Restarting session..."), false);
                                        } else {
                                            context.getSource().sendSuccess(new TranslatableComponent("text.e4mc_minecraft.serverAlreadyClosed"), true);
                                        }
                                    }
                                    return 1;
                                }))
                        .then(Commands.literal("conninfo").requires(manageReq)
                                .then(Commands.argument("player", EntityArgument.player())
                                        .executes(context -> {
                                            ServerPlayer player = EntityArgument.getPlayer(context, "player");
                                            Connection conn = player.connection.connection;
                                            String baseDiag = conn instanceof DialtoneConnectionExtensions
                                                    ? ((DialtoneConnectionExtensions) conn).e4mc$connInfo()
                                                    : "unknown";
                                            boolean hasVoice = VoiceConnectionManager.INSTANCE.hasStream(player.getUUID());
                                            String diag = baseDiag + " | voice=" + (hasVoice ? "P2P" : "none");
                                            E4mcClient.LOGGER.info("e4all conninfo for {}: {}", player.getGameProfile().getName(), diag);
                                            context.getSource().sendSuccess(new TextComponent(diag), false);
                                            return 1;
                                        })))
                        .then(Commands.literal("doctor").requires(manageReq)
                                .executes(context -> {
                                    StringBuilder sb = new StringBuilder();
                                    sb.append("e4all-legacy diagnostics:\n");
                                    sb.append("  platform: ").append(DesktopNatives.platform()).append("\n");
                                    sb.append("  cache: ").append(DesktopNatives.cachePath(Services.AGNOS.configDir())).append("\n");
                                    sb.append("  iroh native loaded: ").append(DesktopNatives.ensureIrohLoaded()).append("\n");
                                    sb.append("  last native error: ").append(DesktopNatives.lastError()).append("\n");
                                    sb.append("  native hashes: ").append(NativeDownloader.lastHashResult()).append("\n");
                                    QuiclimeSession s = E4mcClient.session;
                                    sb.append("  session state: ").append(s == null ? "none" : s.state).append("\n");
                                    sb.append("  p2p active: ").append(s != null && s.isDialtoneActive()).append("\n");
                                    sb.append("  svc installed: ").append(VoiceBridge.hasSvc()).append("\n");
                                    sb.append("  active voice P2P streams: ").append(VoiceConnectionManager.INSTANCE.activeStreamCount()).append("\n");
                                    if (s != null && s.assignedDomain != null) {
                                        sb.append("  domain: ").append(s.assignedDomain).append("\n");
                                    }
                                    if (s != null && s.failureCause != null) {
                                        sb.append("  session failure: ").append(s.failureCause).append("\n");
                                    }
                                    if (!DesktopNatives.usesUpstreamLoader()) {
                                        sb.append("  native family: ").append(DesktopNativeFamily.INSTANCE.id()).append("\n");
                                    }
                                    context.getSource().sendSuccess(new TextComponent(sb.toString()), false);
                                    return 1;
                                }))
                        .then(Commands.literal("voice")
                                .executes(context -> {
                                    context.getSource().sendFailure(new TranslatableComponent("text.e4all_minecraft.voice.usage"));
                                    return 0;
                                })
                                .then(Commands.literal("retry")
                                        .executes(context -> {
                                            CommandSourceStack source = context.getSource();
                                            MinecraftServer server = source.getServer();
                                            if (server == null) {
                                                return 0;
                                            }
                                            try {
                                                ServerPlayer player = source.getPlayerOrException();
                                                if (!server.isDedicatedServer() && server.isSingleplayerOwner(player.getGameProfile())) {
                                                    int count = HostVoiceNegotiator.INSTANCE.retryForAll();
                                                    source.sendSuccess(new TranslatableComponent(count > 0
                                                            ? "text.e4all_minecraft.voice.retryHost"
                                                            : "text.e4all_minecraft.voice.retryNoGuests"), false);
                                                } else {
                                                    if (!Mc116VoiceBridge.isLocalHostPlayer(server, player)
                                                            && HostVoiceNegotiator.INSTANCE.retryForPlayer(player.getUUID())) {
                                                        source.sendSuccess(new TranslatableComponent("text.e4all_minecraft.voice.retrying"), false);
                                                    } else {
                                                        source.sendFailure(new TranslatableComponent("text.e4all_minecraft.voice.retryLocalSkipped"));
                                                        return 0;
                                                    }
                                                }
                                            } catch (CommandSyntaxException notPlayer) {
                                                int count = HostVoiceNegotiator.INSTANCE.retryForAll();
                                                source.sendSuccess(new TranslatableComponent(count > 0
                                                        ? "text.e4all_minecraft.voice.retryHost"
                                                        : "text.e4all_minecraft.voice.retryNoGuests"), false);
                                            }
                                            return 1;
                                        })
                                        .then(Commands.argument("player", EntityArgument.player()).requires(manageReq)
                                                .executes(context -> {
                                                    ServerPlayer target = EntityArgument.getPlayer(context, "player");
                                                    MinecraftServer server = context.getSource().getServer();
                                                    if (!Mc116VoiceBridge.isLocalHostPlayer(server, target)
                                                            && HostVoiceNegotiator.INSTANCE.retryForPlayer(target.getUUID())) {
                                                        context.getSource().sendSuccess(
                                                                new TranslatableComponent("text.e4all_minecraft.voice.retryHost"), false);
                                                        return 1;
                                                    }
                                                    context.getSource().sendFailure(
                                                            new TranslatableComponent("text.e4all_minecraft.voice.retryLocalSkipped"));
                                                    return 0;
                                                }))))
                        .executes(context -> {
                            throw new CommandRuntimeException(new TranslatableComponent("commands.e4mc.usage"));
                        })
        );
        dispatcher.register(Commands.literal("e4mc").redirect(node));
    }
}
