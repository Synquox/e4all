package link.e4mc.command;

import link.e4all.DialtoneConnectionExtensions;
import link.e4all.natives.DesktopNativeFamily;
import link.e4all.natives.DesktopNatives;
import link.e4all.natives.NativeDownloader;
import link.e4mc.Config;
import link.e4mc.E4mcClient;
import link.e4mc.platform.Services;
import link.e4mc.session.E4mcSession;
import link.e4mc.session.QuiclimeSession;
import net.minecraft.client.Minecraft;
import net.minecraft.command.CommandBase;
import net.minecraft.command.CommandException;
import net.minecraft.command.ICommandSender;
import net.minecraft.entity.player.EntityPlayerMP;
import net.minecraft.network.NetworkManager;
import net.minecraft.server.MinecraftServer;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.text.TextComponentString;
import net.minecraft.util.text.TextComponentTranslation;

import java.util.Collections;
import java.util.List;

public class CommandE4mc extends CommandBase {
    @Override
    public String getName() {
        return "e4all";
    }

    @Override
    public List<String> getAliases() {
        return Collections.singletonList("e4mc");
    }

    @Override
    public String getUsage(ICommandSender sender) {
        return "commands.e4mc.usage";
    }

    @Override
    public boolean checkPermission(MinecraftServer server, ICommandSender sender) {
        return server.isDedicatedServer()
                ? sender.canUseCommand(4, "e4all")
                : server.getServerOwner().equals(sender.getName());
    }

    @Override
    public List<String> getTabCompletions(MinecraftServer server, ICommandSender sender, String[] args, BlockPos targetPos) {
        if (args.length == 1) {
            return getListOfStringsMatchingLastWord(args, "offline", "stop", "restart", "conninfo", "doctor");
        }
        if (args.length == 2 && "conninfo".equals(args[0])) {
            return getListOfStringsMatchingLastWord(args, server.getOnlinePlayerNames());
        }
        return Collections.emptyList();
    }

    @Override
    public void execute(MinecraftServer server, ICommandSender sender, String[] args) throws CommandException {
        if (args.length == 0) {
            throw new CommandException("commands.e4mc.usage");
        }

        switch (args[0]) {
            case "offline": {
                boolean offline = !Config.INSTANCE.offlineMode.value();
                Config.INSTANCE.offlineMode.setValue(offline);
                if (Minecraft.getMinecraft().getIntegratedServer() != null) {
                    Minecraft.getMinecraft().getIntegratedServer().setOnlineMode(!offline);
                }
                sender.sendMessage(new TextComponentString("e4all: Offline mode " + (offline ? "enabled" : "disabled") + "."));
                break;
            }
            case "stop": {
                synchronized (E4mcClient.SESSION_LOCK) {
                    if (E4mcClient.session != null && E4mcClient.session.getState() != E4mcSession.State.STOPPED) {
                        E4mcClient.session.stop();
                        sender.sendMessage(new TextComponentTranslation("text.e4mc_minecraft.closeServer"));
                    } else {
                        sender.sendMessage(new TextComponentTranslation("text.e4mc_minecraft.serverAlreadyClosed"));
                    }
                }
                break;
            }
            case "restart": {
                synchronized (E4mcClient.SESSION_LOCK) {
                    if (E4mcClient.session != null) {
                        if (E4mcClient.session.getState() != E4mcSession.State.STOPPED) {
                            E4mcClient.session.stop();
                        }
                        E4mcClient.startHostSession();
                        sender.sendMessage(new TextComponentString("e4all: Restarting session..."));
                    } else {
                        sender.sendMessage(new TextComponentTranslation("text.e4mc_minecraft.serverAlreadyClosed"));
                    }
                }
                break;
            }
            case "conninfo": {
                if (args.length < 2) {
                    throw new CommandException("commands.e4mc.usage");
                }
                EntityPlayerMP player = getPlayer(server, sender, args[1]);
                NetworkManager conn = player.connection.netManager;
                String diag = conn instanceof DialtoneConnectionExtensions
                        ? ((DialtoneConnectionExtensions) conn).e4mc$connInfo()
                        : "unknown";
                E4mcClient.LOGGER.info("e4all conninfo for {}: {}", player.getGameProfile().getName(), diag);
                sender.sendMessage(new TextComponentString(diag));
                break;
            }
            case "doctor": {
                StringBuilder sb = new StringBuilder();
                sb.append("e4all-legacy diagnostics:\n");
                sb.append("  platform: ").append(DesktopNatives.platform()).append("\n");
                sb.append("  cache: ").append(DesktopNatives.cachePath(Services.AGNOS.configDir())).append("\n");
                sb.append("  iroh native loaded: ").append(DesktopNatives.ensureIrohLoaded()).append("\n");
                sb.append("  last native error: ").append(DesktopNatives.lastError()).append("\n");
                sb.append("  native hashes: ").append(NativeDownloader.lastHashResult()).append("\n");
                E4mcSession s = E4mcClient.session;
                sb.append("  session state: ").append(s == null ? "none" : s.getState()).append("\n");
                if (s instanceof QuiclimeSession) {
                    QuiclimeSession qs = (QuiclimeSession) s;
                    sb.append("  p2p active: ").append(qs.isDialtoneActive()).append("\n");
                    if (qs.assignedDomain != null) {
                        sb.append("  domain: ").append(qs.assignedDomain).append("\n");
                    }
                    if (qs.failureCause != null) {
                        sb.append("  session failure: ").append(qs.failureCause).append("\n");
                    }
                } else {
                    sb.append("  p2p active: false\n");
                }
                if (!DesktopNatives.usesUpstreamLoader()) {
                    sb.append("  native family: ").append(DesktopNativeFamily.INSTANCE.id()).append("\n");
                }
                sender.sendMessage(new TextComponentString(sb.toString()));
                break;
            }
            default:
                throw new CommandException("commands.e4mc.unknown_command", args[0]);
        }
    }
}
