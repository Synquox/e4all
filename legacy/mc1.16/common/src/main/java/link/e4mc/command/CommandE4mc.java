package link.e4mc.command;

import com.mojang.brigadier.CommandDispatcher;
import com.mojang.brigadier.exceptions.CommandSyntaxException;
import com.mojang.brigadier.tree.LiteralCommandNode;
import link.e4all.DialtoneConnectionExtensions;
import link.e4all.natives.DesktopNativeFamily;
import link.e4all.natives.DesktopNatives;
import link.e4all.natives.NativeDownloader;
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
import net.minecraft.server.level.ServerPlayer;

public class CommandE4mc {
    public static void register(CommandDispatcher<CommandSourceStack> dispatcher) {
        LiteralCommandNode<CommandSourceStack> node = dispatcher.register(
                Commands.literal("e4all")
                        .requires(src -> {
                            if (src.getServer().isDedicatedServer()) {
                                return src.hasPermission(4);
                            } else {
                                try {
                                    return src.getServer().isSingleplayerOwner(src.getPlayerOrException().getGameProfile());
                                } catch (CommandSyntaxException e) {
                                    return false;
                                }
                            }
                        })
                        .then(Commands.literal("offline")
                                .executes(context -> {
                                    boolean offline = !Config.INSTANCE.offlineMode.value();
                                    Config.INSTANCE.offlineMode.setValue(offline);
                                    if (Minecraft.getInstance().getSingleplayerServer() != null) {
                                        Minecraft.getInstance().getSingleplayerServer().setUsesAuthentication(!offline);
                                    }
                                    context.getSource().sendSuccess(new TextComponent("e4all: Offline mode " + (offline ? "enabled" : "disabled") + "."), false);
                                    return 1;
                                }))
                        .then(Commands.literal("stop")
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
                        .then(Commands.literal("restart")
                                .executes(context -> {
                                    synchronized (E4mcClient.SESSION_LOCK) {
                                        if (E4mcClient.session != null) {
                                            io.netty.channel.ChannelHandler handler = E4mcClient.session.mcChildHandler();
                                            io.netty.channel.EventLoopGroup group = E4mcClient.session.mcGroup();
                                            net.minecraft.server.MinecraftServer owner = E4mcClient.session.ownerServer();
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
                        .then(Commands.literal("conninfo")
                                .then(Commands.argument("player", EntityArgument.player())
                                        .executes(context -> {
                                            ServerPlayer player = EntityArgument.getPlayer(context, "player");
                                            Connection conn = player.connection.connection;
                                            String diag = conn instanceof DialtoneConnectionExtensions
                                                    ? ((DialtoneConnectionExtensions) conn).e4mc$connInfo()
                                                    : "unknown";
                                            E4mcClient.LOGGER.info("e4all conninfo for {}: {}", player.getGameProfile().getName(), diag);
                                            context.getSource().sendSuccess(new TextComponent(diag), false);
                                            return 1;
                                        })))
                        .then(Commands.literal("doctor")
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
                        .executes(context -> {
                            throw new CommandRuntimeException(new TranslatableComponent("commands.e4mc.usage"));
                        })
        );
        dispatcher.register(Commands.literal("e4mc").redirect(node));
    }
}
