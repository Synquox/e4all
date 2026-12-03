package link.e4mc;

import link.e4all.voice.Mc112VoiceBridge;
import link.e4all.voice.VoicePlatform;
import net.minecraft.command.CommandBase;
import net.minecraftforge.client.ClientCommandHandler;
import net.minecraftforge.fml.common.Mod;
import net.minecraftforge.fml.common.event.FMLInitializationEvent;
import net.minecraftforge.fml.common.event.FMLServerStartingEvent;

@Mod(modid = E4mcClient.MOD_ID, useMetadata = true, acceptableRemoteVersions = "*")
public class E4mcClientForge {
    public E4mcClientForge() {
        E4mcClient.init();
        VoicePlatform.setBridge(new Mc112VoiceBridge());
    }

    @Mod.EventHandler
    public void init(FMLInitializationEvent event) {
        if (event.getSide().isClient()) {
            for (CommandBase command : E4mcClient.commands()) {
                ClientCommandHandler.instance.registerCommand(command);
            }
        }
    }

    @Mod.EventHandler
    public void serverStarting(FMLServerStartingEvent event) {
        if (event.getServer() != null) {
            E4mcClient.activeServer = event.getServer();
            if (event.getServer().isDedicatedServer()) {
                for (CommandBase command : E4mcClient.commands()) {
                    event.registerServerCommand(command);
                }
            }
        }
    }
}
