package link.e4all.forge;

import link.e4all.E4allClient;
import net.minecraftforge.event.RegisterCommandsEvent;
import net.minecraftforge.fml.common.Mod;

@Mod(E4allClient.MOD_ID)
public class E4allClientForge {
    public E4allClientForge() {
        E4allClient.init();
        try {
            link.e4all.voice.VoiceControlPayload.registerForge();
        } catch (Throwable t) {
            E4allClient.LOGGER.warn("[e4all] Failed to register Forge voice control channel", t);
        }
        try {
            RegisterCommandsEvent.BUS.addListener(event -> E4allClient.registerCommands(event.getDispatcher()));
        } catch (Throwable t) {
            E4allClient.LOGGER.error("[e4all] Failed to register Forge commands listener", t);
        }
    }
}
