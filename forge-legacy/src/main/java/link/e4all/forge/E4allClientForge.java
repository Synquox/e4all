package link.e4all.forge;

import link.e4all.E4allClient;
import net.minecraftforge.common.MinecraftForge;
import net.minecraftforge.event.RegisterCommandsEvent;
import net.minecraftforge.fml.common.Mod;

@Mod(E4allClient.MOD_ID)
public class E4allClientForge {
    public E4allClientForge() {
        E4allClient.init();
        if (hasChannelBuilder()) {
            try {
                link.e4all.voice.VoiceControlPayload.registerForge();
            } catch (Throwable t) {
                E4allClient.LOGGER.warn("[e4all] Failed to register Forge voice control channel", t);
            }
        } else {
            E4allClient.LOGGER.info("[e4all] Pre-1.20.2 Forge detected; using legacy packet bridge for voice control");
        }
        try {
            MinecraftForge.EVENT_BUS.addListener((RegisterCommandsEvent event) -> {
                E4allClient.registerCommands(event.getDispatcher());
            });
        } catch (Throwable t) {
            E4allClient.LOGGER.error("[e4all] Failed to register Forge event listener", t);
        }
    }

    private static boolean hasChannelBuilder() {
        try {
            Class.forName("net.minecraftforge.network.ChannelBuilder");
            return true;
        } catch (Throwable ignored) {
            return false;
        }
    }
}
