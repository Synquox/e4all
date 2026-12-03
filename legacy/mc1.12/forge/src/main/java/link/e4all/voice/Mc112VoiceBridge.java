package link.e4all.voice;

import io.netty.buffer.Unpooled;
import link.e4mc.Config;
import link.e4mc.E4mcClient;
import link.e4mc.platform.Services;
import net.minecraft.client.Minecraft;
import net.minecraft.client.network.NetHandlerPlayClient;
import net.minecraft.entity.player.EntityPlayerMP;
import net.minecraft.network.PacketBuffer;
import net.minecraft.network.play.client.CPacketCustomPayload;
import net.minecraft.network.play.server.SPacketCustomPayload;
import net.minecraft.server.MinecraftServer;
import net.minecraft.util.Session;
import net.minecraft.util.text.TextComponentTranslation;
import net.minecraftforge.fml.common.FMLCommonHandler;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.UUID;

public final class Mc112VoiceBridge implements VoicePlatform.Bridge {
    public static final String CHANNEL = VoiceControl.CHANNEL_ID;

    private static MinecraftServer getServer() {
        MinecraftServer server = E4mcClient.activeServer;
        if (server != null) {
            return server;
        }
        try {
            return FMLCommonHandler.instance().getMinecraftServerInstance();
        } catch (Throwable t) {
            return null;
        }
    }

    @Override
    public boolean isVoiceP2PEnabled() {
        return Config.INSTANCE.voiceP2PEnabled.value();
    }

    @Override
    public boolean isDialtoneHostEnabled() {
        return Config.INSTANCE.dialtoneHostEnabled.value();
    }

    @Override
    public void sendControlToServer(byte[] data) {
        if (!Services.AGNOS.isClient() || data == null) {
            return;
        }
        NetHandlerPlayClient connection = Minecraft.getMinecraft().getConnection();
        if (connection == null) {
            return;
        }
        connection.sendPacket(new CPacketCustomPayload(CHANNEL, new PacketBuffer(Unpooled.wrappedBuffer(data))));
    }

    @Override
    public void sendControlToPlayer(UUID playerUuid, byte[] data) {
        MinecraftServer server = getServer();
        if (server == null || server.getPlayerList() == null || playerUuid == null || data == null) {
            return;
        }
        EntityPlayerMP player = server.getPlayerList().getPlayerByUUID(playerUuid);
        if (player != null && player.connection != null) {
            player.connection.sendPacket(new SPacketCustomPayload(CHANNEL, new PacketBuffer(Unpooled.wrappedBuffer(data))));
        }
    }

    @Override
    public void runOnServer(Runnable task) {
        MinecraftServer server = getServer();
        if (server != null) {
            server.addScheduledTask(task);
        } else {
            task.run();
        }
    }

    @Override
    public void runOnClient(Runnable task) {
        if (!Services.AGNOS.isClient()) {
            return;
        }
        Minecraft.getMinecraft().addScheduledTask(task);
    }

    @Override
    public boolean isClientSessionAlive() {
        return Services.AGNOS.isClient() && Minecraft.getMinecraft().getConnection() != null;
    }

    @Override
    public UUID getClientPlayerUuid() {
        if (!Services.AGNOS.isClient()) {
            return UUID.randomUUID();
        }
        Minecraft mc = Minecraft.getMinecraft();
        try {
            if (mc.player != null) {
                UUID uuid = mc.player.getUniqueID();
                if (uuid != null) {
                    return uuid;
                }
            }
        } catch (Throwable ignored) {}
        try {
            Session session = mc.getSession();
            if (session != null) {
                if (session.getProfile() != null && session.getProfile().getId() != null) {
                    return session.getProfile().getId();
                }
                if (session.getUsername() != null) {
                    return UUID.nameUUIDFromBytes(("OfflinePlayer:" + session.getUsername()).getBytes(StandardCharsets.UTF_8));
                }
            }
        } catch (Throwable ignored) {}
        return UUID.randomUUID();
    }

    @Override
    public void showClientTranslatable(String langKey, Object... args) {
        E4mcClient.sendClientMessage(new TextComponentTranslation(langKey, args));
    }

    @Override
    public List<VoicePlatform.RemotePlayerInfo> getRemotePlayers() {
        MinecraftServer server = getServer();
        if (server == null || server.getPlayerList() == null) {
            return Collections.emptyList();
        }
        List<VoicePlatform.RemotePlayerInfo> remote = new ArrayList<VoicePlatform.RemotePlayerInfo>();
        for (EntityPlayerMP player : server.getPlayerList().getPlayers()) {
            if (isLocalHostPlayer(server, player)) {
                continue;
            }
            remote.add(new VoicePlatform.RemotePlayerInfo(player.getUniqueID(), player.getName()));
        }
        return remote;
    }

    public static boolean isLocalHostPlayer(MinecraftServer server, EntityPlayerMP player) {
        if (player == null) {
            return true;
        }
        if (server != null && !server.isDedicatedServer()
                && server.getServerOwner() != null
                && server.getServerOwner().equals(player.getName())) {
            return true;
        }
        if (player.connection != null && player.connection.netManager != null
                && player.connection.netManager.isLocalChannel()) {
            return true;
        }
        return false;
    }

    public static void onClientDisconnect(Object networkManager) {
        if (!Services.AGNOS.isClient() || networkManager == null) {
            return;
        }
        ClientDisconnectHelper.handle(networkManager);
    }

    private static final class ClientDisconnectHelper {
        static void handle(Object networkManager) {
            Minecraft mc = Minecraft.getMinecraft();
            if (mc != null && mc.getConnection() != null
                    && networkManager == mc.getConnection().getNetworkManager()) {
                VoiceBridge.setPendingDialtoneTicket(null);
                ClientVoiceNegotiator.INSTANCE.stop();
                VoiceEndpointStack.INSTANCE.stop();
            }
        }
    }
}
