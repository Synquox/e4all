package link.e4all.fabric;

import link.e4all.E4allClient;
import net.fabricmc.api.ModInitializer;

public class E4allClientFabric implements ModInitializer {
    @Override
    public void onInitialize() {
        E4allClient.init();
        if (hasClass("net.fabricmc.fabric.api.command.v2.CommandRegistrationCallback")) {
            net.fabricmc.fabric.api.command.v2.CommandRegistrationCallback.EVENT.register((dispatcher, ignored, ignored2) -> E4allClient.registerCommands(dispatcher));
        } else if (hasClass("net.fabricmc.fabric.api.command.v1.CommandRegistrationCallback")) {
            net.fabricmc.fabric.api.command.v1.CommandRegistrationCallback.EVENT.register((dispatcher, ignored) -> E4allClient.registerCommands(dispatcher));
        }
    }

    private static boolean hasClass(String name) {
        try {
            Class.forName(name, false, E4allClientFabric.class.getClassLoader());
            return true;
        } catch (ClassNotFoundException | LinkageError ignored) {
            return false;
        }
    }
}



