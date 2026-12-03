package link.e4all.voice;

import de.maxhenkel.voicechat.api.ForgeVoicechatPlugin;
import de.maxhenkel.voicechat.api.VoicechatApi;
import de.maxhenkel.voicechat.api.VoicechatPlugin;
import de.maxhenkel.voicechat.api.events.ClientVoicechatInitializationEvent;
import de.maxhenkel.voicechat.api.events.EventRegistration;
import de.maxhenkel.voicechat.api.events.PlayerConnectedEvent;
import de.maxhenkel.voicechat.api.events.VoicechatServerStartingEvent;
import de.maxhenkel.voicechat.api.events.VoicechatServerStoppedEvent;
import link.e4all.dialtone.DialtoneAddress;
import link.e4mc.Config;
import link.e4mc.E4mcClient;
import net.minecraft.client.Minecraft;

@ForgeVoicechatPlugin
public final class E4allVoicechatPlugin implements VoicechatPlugin {
    @Override
    public String getPluginId() {
        return E4mcClient.MOD_ID;
    }

    @Override
    public void initialize(VoicechatApi api) {
        E4mcClient.LOGGER.info("SVC Plugin initialized for e4all Voice Chat.");
    }

    @Override
    public void registerEvents(EventRegistration registration) {
        registration.registerEvent(VoicechatServerStartingEvent.class, this::onServerStart);
        registration.registerEvent(ClientVoicechatInitializationEvent.class, this::onClientInit);
        try {
            registration.registerEvent(PlayerConnectedEvent.class, this::onPlayerConnected);
        } catch (Throwable t) {
            E4mcClient.LOGGER.debug(t, "e4all voice: PlayerConnectedEvent registration failed (SVC version mismatch?)");
        }
        try {
            registration.registerEvent(VoicechatServerStoppedEvent.class, this::onServerStopped);
        } catch (Throwable t) {
            E4mcClient.LOGGER.debug(t, "e4all voice: VoicechatServerStoppedEvent registration failed");
        }
        E4mcClient.LOGGER.info("e4all voice events registered (server + client).");
    }

    private void onServerStart(VoicechatServerStartingEvent event) {
        if (!Config.INSTANCE.voiceP2PEnabled.value()) {
            E4mcClient.LOGGER.info("e4all voice: P2P voice disabled in config - using default SVC server socket.");
            return;
        }
        // Hybrid socket: plain UDP for local/non-P2P clients + P2P stream routing (SyntheticAddress)
        event.setSocketImplementation(new P2PHostVoicechatSocket(VoiceConnectionManager.INSTANCE));
    }

    private void onServerStopped(VoicechatServerStoppedEvent event) {
        HostVoiceNegotiator.INSTANCE.stop();
        VoiceConnectionManager.INSTANCE.closeAll();
    }

    private void onPlayerConnected(PlayerConnectedEvent event) {
        E4mcClient.LOGGER.info("e4all voice: player connected to SVC voice: {}",
                event.getConnection().getPlayer().getUuid());
    }

    private void onClientInit(ClientVoicechatInitializationEvent event) {
        if (!shouldNegotiateVoice()) {
            E4mcClient.LOGGER.debug("Not connecting to an e4all host. Using default SVC socket.");
            return;
        }
        ClientVoiceNegotiator.INSTANCE.sendHello();
        event.setSocketImplementation(new DialtoneClientVoicechatSocket());
        E4mcClient.LOGGER.info("e4all voice: e4all host detected, negotiating voice via control channel");
    }

    private static boolean shouldNegotiateVoice() {
        try {
            if (!Config.INSTANCE.voiceP2PEnabled.value()) {
                return false;
            }
            Minecraft mc = Minecraft.getMinecraft();
            if (mc.isSingleplayer() || mc.getIntegratedServer() != null) {
                return false;
            }
            if (VoiceBridge.hasPendingDialtoneTicket()) {
                return true;
            }
            return mc.getConnection() != null
                    && mc.getConnection().getNetworkManager() != null
                    && mc.getConnection().getNetworkManager().getRemoteAddress() instanceof DialtoneAddress;
        } catch (Throwable t) {
            E4mcClient.LOGGER.debug(t, "e4all voice: could not evaluate voice negotiation conditions");
            return false;
        }
    }
}
