package link.e4all.voice;

import io.netty.buffer.Unpooled;
import link.e4mc.Config;
import link.e4mc.E4mcClient;
import link.e4mc.platform.Services;
import net.minecraft.client.Minecraft;
import net.minecraft.client.User;
import net.minecraft.client.multiplayer.ClientPacketListener;
import net.minecraft.network.FriendlyByteBuf;
import net.minecraft.network.chat.TranslatableComponent;
import net.minecraft.network.protocol.game.ClientboundCustomPayloadPacket;
import net.minecraft.network.protocol.game.ServerboundCustomPayloadPacket;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerPlayer;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.UUID;

public final class Mc116VoiceBridge implements VoicePlatform.Bridge {
    public static final ResourceLocation CHANNEL = new ResourceLocation("e4all", "voice");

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
        ClientPacketListener connection = Minecraft.getInstance().getConnection();
        if (connection == null) {
            return;
        }
        connection.send(new ServerboundCustomPayloadPacket(CHANNEL, new FriendlyByteBuf(Unpooled.wrappedBuffer(data))));
    }

    @Override
    public void sendControlToPlayer(UUID playerUuid, byte[] data) {
        MinecraftServer server = E4mcClient.activeServer;
        if (server == null || playerUuid == null || data == null) {
            return;
        }
        ServerPlayer player = server.getPlayerList().getPlayer(playerUuid);
        if (player != null && player.connection != null) {
            player.connection.send(new ClientboundCustomPayloadPacket(CHANNEL, new FriendlyByteBuf(Unpooled.wrappedBuffer(data))));
        }
    }

    @Override
    public void runOnServer(Runnable task) {
        MinecraftServer server = E4mcClient.activeServer;
        if (server != null) {
            server.execute(task);
        } else {
            task.run();
        }
    }

    @Override
    public void runOnClient(Runnable task) {
        if (!Services.AGNOS.isClient()) {
            return;
        }
        Minecraft.getInstance().execute(task);
    }

    @Override
    public boolean isClientSessionAlive() {
        return Services.AGNOS.isClient() && Minecraft.getInstance().getConnection() != null;
    }

    @Override
    public UUID getClientPlayerUuid() {
        if (!Services.AGNOS.isClient()) {
            return UUID.randomUUID();
        }
        Minecraft mc = Minecraft.getInstance();
        try {
            if (mc.player != null) {
                UUID uuid = mc.player.getUUID();
                if (uuid != null) {
                    return uuid;
                }
            }
        } catch (Throwable ignored) {}
        try {
            User user = mc.getUser();
            if (user != null) {
                if (user.getGameProfile() != null && user.getGameProfile().getId() != null) {
                    return user.getGameProfile().getId();
                }
                if (user.getName() != null) {
                    return UUID.nameUUIDFromBytes(("OfflinePlayer:" + user.getName()).getBytes(StandardCharsets.UTF_8));
                }
            }
        } catch (Throwable ignored) {}
        return UUID.randomUUID();
    }

    @Override
    public void showClientTranslatable(String langKey, Object... args) {
        E4mcClient.sendClientMessage(new TranslatableComponent(langKey, args));
    }

    @Override
    public List<VoicePlatform.RemotePlayerInfo> getRemotePlayers() {
        MinecraftServer server = E4mcClient.activeServer;
        if (server == null || server.getPlayerList() == null) {
            return Collections.emptyList();
        }
        List<VoicePlatform.RemotePlayerInfo> remote = new ArrayList<VoicePlatform.RemotePlayerInfo>();
        for (ServerPlayer player : server.getPlayerList().getPlayers()) {
            if (isLocalHostPlayer(server, player)) {
                continue;
            }
            remote.add(new VoicePlatform.RemotePlayerInfo(player.getUUID(), player.getScoreboardName()));
        }
        return remote;
    }

    public static boolean isLocalHostPlayer(MinecraftServer server, ServerPlayer player) {
        if (player == null) {
            return true;
        }
        if (server != null && server.isSingleplayerOwner(player.getGameProfile())) {
            return true;
        }
        if (player.connection != null && player.connection.connection != null
                && player.connection.connection.isMemoryConnection()) {
            return true;
        }
        return false;
    }

    public static void onClientDisconnect(Object connection) {
        if (!Services.AGNOS.isClient() || connection == null) {
            return;
        }
        ClientDisconnectHelper.handle(connection);
    }

    private static final class ClientDisconnectHelper {
        static void handle(Object connection) {
            Minecraft mc = Minecraft.getInstance();
            if (mc != null && mc.getConnection() != null
                    && connection == mc.getConnection().getConnection()) {
                VoiceBridge.setPendingDialtoneTicket(null);
                ClientVoiceNegotiator.INSTANCE.stop();
                VoiceEndpointStack.INSTANCE.stop();
            }
        }
    }
}
