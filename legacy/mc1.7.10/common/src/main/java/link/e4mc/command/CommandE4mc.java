package link.e4mc.command;

import link.e4all.DialtoneConnectionExtensions;
import link.e4all.natives.DesktopNativeFamily;
import link.e4all.natives.DesktopNatives;
import link.e4all.natives.NativeDownloader;
import link.e4mc.Config;
import link.e4mc.E4mcClient;
import link.e4mc.QuiclimeSession;
import link.e4mc.platform.Services;
import net.minecraft.client.Minecraft;
import net.minecraft.command.CommandBase;
import net.minecraft.command.CommandException;
import net.minecraft.command.ICommandSender;
import net.minecraft.entity.player.EntityPlayerMP;
import net.minecraft.network.NetworkManager;
import net.minecraft.server.MinecraftServer;
import net.minecraft.util.ChatComponentText;
import net.minecraft.util.ChatComponentTranslation;

import java.util.Collections;
import java.util.List;

public class CommandE4mc extends CommandBase {
    @Override
    public int compareTo(Object o) {
        return 0;
    }

    @Override
    public String getCommandName() {
        return "e4all";
    }

    @Override
    public List<String> getCommandAliases() {
        return Collections.singletonList("e4mc");
    }

    @Override
    public String getCommandUsage(ICommandSender sender) {
        return "commands.e4mc.usage";
    }

    @Override
    public boolean canCommandSenderUseCommand(ICommandSender sender) {
        MinecraftServer server = MinecraftServer.getServer();
        if (server == null) {
            return false;
        }
        return server.isDedicatedServer()
                ? sender.canCommandSenderUseCommand(4, "e4all")
                : server.getServerOwner() != null && server.getServerOwner().equals(sender.getCommandSenderName());
    }

    @Override
    public List<String> addTabCompletionOptions(ICommandSender sender, String[] args) {
        if (args.length == 1) {
            return getListOfStringsMatchingLastWord(args, "offline", "uuidfixer", "stop", "restart", "conninfo", "doctor");
        }
        if (args.length == 2 && "offline".equals(args[0])) {
            return getListOfStringsMatchingLastWord(args, "online", "offline", "uuidfix");
        }
        if (args.length == 2 && "uuidfixer".equals(args[0])) {
            return getListOfStringsMatchingLastWord(args, "on", "off", "clear", "status");
        }
        if (args.length == 2 && "conninfo".equals(args[0])) {
            MinecraftServer server = MinecraftServer.getServer();
            if (server != null) {
                return getListOfStringsMatchingLastWord(args, server.getAllUsernames());
            }
        }
        return Collections.emptyList();
    }

    private static void applyAuthMode(ICommandSender sender, boolean offline, boolean uuidFix) {
        Config.INSTANCE.offlineMode.setValue(offline);
        Config.INSTANCE.uuidFixer.setValue(uuidFix);
        if (Services.AGNOS.isClient() && Minecraft.getMinecraft().getIntegratedServer() != null) {
            Minecraft.getMinecraft().getIntegratedServer().setOnlineMode(!offline);
        }
        String desc = !offline
                ? "Offline mode disabled (Online Mode)."
                : (uuidFix ? "Offline mode + UUID Fix enabled." : "Offline mode enabled.");
        sender.addChatMessage(new ChatComponentText("e4all: " + desc));
    }

    @Override
    public void processCommand(ICommandSender sender, String[] args) throws CommandException {
        if (args.length == 0) {
            throw new CommandException("commands.e4mc.usage");
        }

        switch (args[0]) {
            case "offline": {
                boolean offline;
                boolean uuidFix;
                if (args.length >= 2) {
                    if ("online".equalsIgnoreCase(args[1])) {
                        offline = false;
                        uuidFix = false;
                    } else if ("offline".equalsIgnoreCase(args[1])) {
                        offline = true;
                        uuidFix = false;
                    } else if ("uuidfix".equalsIgnoreCase(args[1])) {
                        offline = true;
                        uuidFix = true;
                    } else {
                        throw new CommandException("commands.e4mc.usage");
                    }
                } else {
                    offline = !Config.INSTANCE.offlineMode.value();
                    uuidFix = Config.INSTANCE.uuidFixer.value();
                }
                applyAuthMode(sender, offline, uuidFix);
                break;
            }
            case "uuidfixer": {
                if (args.length >= 2) {
                    if ("on".equalsIgnoreCase(args[1])) {
                        applyAuthMode(sender, true, true);
                    } else if ("off".equalsIgnoreCase(args[1])) {
                        applyAuthMode(sender, Config.INSTANCE.offlineMode.value(), false);
                    } else if ("clear".equalsIgnoreCase(args[1])) {
                        int cleared = link.e4all.UuidFixer.clearCache();
                        sender.addChatMessage(new ChatComponentText("e4all: Cleared " + cleared + " cached UUID entries."));
                    } else if ("status".equalsIgnoreCase(args[1])) {
                        boolean offline = Config.INSTANCE.offlineMode.value();
                        boolean uuidFix = Config.INSTANCE.uuidFixer.value();
                        sender.addChatMessage(new ChatComponentText(
                                "e4all: Online Mode: " + (offline ? "OFF" : "ON")
                                        + " | UUID Fixer: " + (uuidFix ? "ON" : "OFF")
                                        + " | Cached UUIDs: " + link.e4all.UuidFixer.cacheSize()));
                    } else {
                        throw new CommandException("commands.e4mc.usage");
                    }
                } else {
                    boolean nextUuidFix = !Config.INSTANCE.uuidFixer.value();
                    boolean nextOffline = nextUuidFix ? true : Config.INSTANCE.offlineMode.value();
                    applyAuthMode(sender, nextOffline, nextUuidFix);
                }
                break;
            }
            case "stop": {
                synchronized (E4mcClient.SESSION_LOCK) {
                    if (E4mcClient.session != null && E4mcClient.session.state != QuiclimeSession.State.STOPPED) {
                        E4mcClient.session.stop();
                        sender.addChatMessage(new ChatComponentTranslation("text.e4mc_minecraft.closeServer"));
                    } else {
                        sender.addChatMessage(new ChatComponentTranslation("text.e4mc_minecraft.serverAlreadyClosed"));
                    }
                }
                break;
            }
            case "restart": {
                synchronized (E4mcClient.SESSION_LOCK) {
                    if (E4mcClient.session != null) {
                        if (E4mcClient.session.state != QuiclimeSession.State.STOPPED) {
                            E4mcClient.session.stop();
                        }
                        E4mcClient.startHostSession();
                        sender.addChatMessage(new ChatComponentText("e4all: Restarting session..."));
                    } else {
                        sender.addChatMessage(new ChatComponentTranslation("text.e4mc_minecraft.serverAlreadyClosed"));
                    }
                }
                break;
            }
            case "conninfo": {
                if (args.length < 2) {
                    throw new CommandException("commands.e4mc.usage");
                }
                EntityPlayerMP player = getPlayer(sender, args[1]);
                NetworkManager conn = player.playerNetServerHandler.netManager;
                String diag = conn instanceof DialtoneConnectionExtensions
                        ? ((DialtoneConnectionExtensions) conn).e4mc$connInfo()
                        : "unknown";
                E4mcClient.LOGGER.info("e4all conninfo for {}: {}", player.getGameProfile().getName(), diag);
                sender.addChatMessage(new ChatComponentText(diag));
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
                QuiclimeSession qs = E4mcClient.session;
                sb.append("  session state: ").append(qs == null ? "none" : qs.state).append("\n");
                if (qs != null) {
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
                sender.addChatMessage(new ChatComponentText(sb.toString()));
                break;
            }
            default:
                throw new CommandException("commands.e4mc.unknown_command", args[0]);
        }
    }
}
