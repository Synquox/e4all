package link.e4mc.command;

import link.e4all.DialtoneConnectionExtensions;
import link.e4all.natives.DesktopNativeFamily;
import link.e4all.natives.DesktopNatives;
import link.e4all.natives.NativeDownloader;
import link.e4all.voice.ClientVoiceNegotiator;
import link.e4all.voice.HostVoiceNegotiator;
import link.e4all.voice.VoiceBridge;
import link.e4all.voice.VoiceConnectionManager;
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

    private static boolean canManage(MinecraftServer server, ICommandSender sender) {
        if (server == null || sender == null) {
            return false;
        }
        return server.isDedicatedServer()
                ? sender.canUseCommand(4, "e4all")
                : server.getServerOwner().equals(sender.getName());
    }

    private static boolean isLocalHostPlayer(MinecraftServer server, EntityPlayerMP player) {
        if (player == null) {
            return true;
        }
        if (server != null && server.getServerOwner().equals(player.getName())) {
            return true;
        }
        if (player.connection != null && player.connection.netManager != null
                && player.connection.netManager.isLocalChannel()) {
            return true;
        }
        return false;
    }

    @Override
    public boolean checkPermission(MinecraftServer server, ICommandSender sender) {
        MinecraftServer effectiveServer = server != null ? server : E4mcClient.activeServer;
        if (effectiveServer == null) {
            return Services.AGNOS.isClient();
        }
        return sender != null && (canManage(effectiveServer, sender) || sender instanceof EntityPlayerMP);
    }

    @Override
    public List<String> getTabCompletions(MinecraftServer server, ICommandSender sender, String[] args, BlockPos targetPos) {
        MinecraftServer effectiveServer = server != null ? server : E4mcClient.activeServer;
        if (args.length == 1) {
            return getListOfStringsMatchingLastWord(args, "offline", "uuidfixer", "stop", "restart", "conninfo", "doctor", "voice");
        }
        if (args.length == 2 && "offline".equals(args[0])) {
            return getListOfStringsMatchingLastWord(args, "online", "offline", "uuidfix");
        }
        if (args.length == 2 && "uuidfixer".equals(args[0])) {
            return getListOfStringsMatchingLastWord(args, "on", "off", "clear", "status");
        }
        if (args.length == 2 && "conninfo".equals(args[0]) && effectiveServer != null) {
            return getListOfStringsMatchingLastWord(args, effectiveServer.getOnlinePlayerNames());
        }
        if (args.length == 2 && "voice".equals(args[0])) {
            return getListOfStringsMatchingLastWord(args, "retry");
        }
        if (args.length == 3 && "voice".equals(args[0]) && "retry".equals(args[1]) && effectiveServer != null) {
            return getListOfStringsMatchingLastWord(args, effectiveServer.getOnlinePlayerNames());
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
        sender.sendMessage(new TextComponentString("e4all: " + desc));
    }

    @Override
    public void execute(MinecraftServer server, ICommandSender sender, String[] args) throws CommandException {
        if (args.length == 0) {
            throw new CommandException("commands.e4mc.usage");
        }

        MinecraftServer effectiveServer = server != null ? server : E4mcClient.activeServer;

        switch (args[0]) {
            case "offline": {
                if (!canManage(effectiveServer, sender)) {
                    throw new CommandException("commands.generic.permission");
                }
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
                if (!canManage(effectiveServer, sender)) {
                    throw new CommandException("commands.generic.permission");
                }
                if (args.length >= 2) {
                    if ("on".equalsIgnoreCase(args[1])) {
                        applyAuthMode(sender, true, true);
                    } else if ("off".equalsIgnoreCase(args[1])) {
                        applyAuthMode(sender, Config.INSTANCE.offlineMode.value(), false);
                    } else if ("clear".equalsIgnoreCase(args[1])) {
                        int cleared = link.e4all.UuidFixer.clearCache();
                        sender.sendMessage(new TextComponentString("e4all: Cleared " + cleared + " cached UUID entries."));
                    } else if ("status".equalsIgnoreCase(args[1])) {
                        boolean offline = Config.INSTANCE.offlineMode.value();
                        boolean uuidFix = Config.INSTANCE.uuidFixer.value();
                        sender.sendMessage(new TextComponentString(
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
                if (!canManage(effectiveServer, sender)) {
                    throw new CommandException("commands.generic.permission");
                }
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
                if (!canManage(effectiveServer, sender)) {
                    throw new CommandException("commands.generic.permission");
                }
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
                if (!canManage(effectiveServer, sender)) {
                    throw new CommandException("commands.generic.permission");
                }
                if (args.length < 2) {
                    throw new CommandException("commands.e4mc.usage");
                }
                EntityPlayerMP player = getPlayer(effectiveServer, sender, args[1]);
                NetworkManager conn = player.connection.netManager;
                String baseDiag = conn instanceof DialtoneConnectionExtensions
                        ? ((DialtoneConnectionExtensions) conn).e4mc$connInfo()
                        : "unknown";
                boolean hasVoice = VoiceConnectionManager.INSTANCE.hasStream(player.getUniqueID());
                String diag = baseDiag + " | voice=" + (hasVoice ? "P2P" : "none");
                E4mcClient.LOGGER.info("e4all conninfo for {}: {}", player.getGameProfile().getName(), diag);
                sender.sendMessage(new TextComponentString(diag));
                break;
            }
            case "doctor": {
                if (!canManage(effectiveServer, sender)) {
                    throw new CommandException("commands.generic.permission");
                }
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
                sb.append("  svc installed: ").append(VoiceBridge.hasSvc()).append("\n");
                sb.append("  active voice P2P streams: ").append(VoiceConnectionManager.INSTANCE.activeStreamCount()).append("\n");
                if (!DesktopNatives.usesUpstreamLoader()) {
                    sb.append("  native family: ").append(DesktopNativeFamily.INSTANCE.id()).append("\n");
                }
                sender.sendMessage(new TextComponentString(sb.toString()));
                break;
            }
            case "voice": {
                if (args.length < 2 || !"retry".equals(args[1])) {
                    sender.sendMessage(new TextComponentTranslation("text.e4all_minecraft.voice.usage"));
                    break;
                }
                if (args.length >= 3) {
                    if (!canManage(effectiveServer, sender)) {
                        throw new CommandException("commands.generic.permission");
                    }
                    EntityPlayerMP target = getPlayer(effectiveServer, sender, args[2]);
                    if (!isLocalHostPlayer(effectiveServer, target)
                            && HostVoiceNegotiator.INSTANCE.retryForPlayer(target.getUniqueID())) {
                        sender.sendMessage(new TextComponentTranslation("text.e4all_minecraft.voice.retryHost"));
                    } else {
                        sender.sendMessage(new TextComponentTranslation("text.e4all_minecraft.voice.retryLocalSkipped"));
                    }
                    break;
                }
                if (effectiveServer == null) {
                    if (Services.AGNOS.isClient() && Minecraft.getMinecraft().getConnection() != null) {
                        ClientVoiceNegotiator.INSTANCE.retry();
                    } else {
                        sender.sendMessage(new TextComponentTranslation("text.e4all_minecraft.voice.usage"));
                    }
                    break;
                }
                if (sender instanceof EntityPlayerMP) {
                    EntityPlayerMP player = (EntityPlayerMP) sender;
                    if (!effectiveServer.isDedicatedServer() && effectiveServer.getServerOwner().equals(player.getName())) {
                        int count = HostVoiceNegotiator.INSTANCE.retryForAll();
                        sender.sendMessage(new TextComponentTranslation(count > 0
                                ? "text.e4all_minecraft.voice.retryHost"
                                : "text.e4all_minecraft.voice.retryNoGuests"));
                    } else if (!isLocalHostPlayer(effectiveServer, player)
                            && HostVoiceNegotiator.INSTANCE.retryForPlayer(player.getUniqueID())) {
                        sender.sendMessage(new TextComponentTranslation("text.e4all_minecraft.voice.retrying"));
                    } else {
                        sender.sendMessage(new TextComponentTranslation("text.e4all_minecraft.voice.retryLocalSkipped"));
                    }
                } else {
                    int count = HostVoiceNegotiator.INSTANCE.retryForAll();
                    sender.sendMessage(new TextComponentTranslation(count > 0
                            ? "text.e4all_minecraft.voice.retryHost"
                            : "text.e4all_minecraft.voice.retryNoGuests"));
                }
                break;
            }
            default:
                throw new CommandException("commands.e4mc.unknown_command", args[0]);
        }
    }
}
