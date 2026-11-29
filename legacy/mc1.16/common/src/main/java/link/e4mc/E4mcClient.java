package link.e4mc;

import com.mojang.brigadier.CommandDispatcher;
import link.e4all.dialtone.DialtoneAmbientSession;
import link.e4all.dialtone.DialtoneRelayMap;
import link.e4all.natives.DesktopNatives;
import link.e4mc.command.CommandE4mc;
import link.e4mc.platform.Services;
import net.minecraft.client.Minecraft;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.TextComponent;
import net.minecraft.server.commands.BanListCommands;
import net.minecraft.server.commands.BanPlayerCommands;
import net.minecraft.server.commands.PardonCommand;
import net.minecraft.server.commands.WhitelistCommand;
import org.tinylog.Logger;
import org.tinylog.TaggedLogger;

public class E4mcClient {
    public static final String MOD_ID = "e4all_legacy";

    public static volatile QuiclimeSession session;
    public static final Object SESSION_LOCK = new Object();
    public static volatile int localRelayPort;
    public static final TaggedLogger LOGGER = Logger.tag(MOD_ID);

    public static void init() {
        Config.INSTANCE.id();
        DialtoneRelayMap.setUrl(Config.INSTANCE.dialtoneRelayMap.value());
        DesktopNatives.prepare(Services.AGNOS.configDir(), msg -> {
            if (Services.AGNOS.isClient()) {
                sendClientMessage(new TextComponent(msg));
            }
        });
        Runtime.getRuntime().addShutdownHook(new Thread(() -> {
            synchronized (SESSION_LOCK) {
                if (session != null) {
                    session.stop();
                    session = null;
                }
            }
            DialtoneAmbientSession.INSTANCE.stop();
        }, "e4all-legacy-shutdown"));
    }

    public static void sendClientMessage(final Component message) {
        if (message == null || !Services.AGNOS.isClient()) {
            return;
        }
        try {
            final Minecraft mc = Minecraft.getInstance();
            if (mc != null) {
                mc.execute(() -> {
                    if (mc.gui != null && mc.gui.getChat() != null) {
                        mc.gui.getChat().addMessage(message);
                    }
                });
            }
        } catch (Throwable t) {
            LOGGER.warn(t, "Failed to dispatch client chat message");
        }
    }

    public static void registerCommands(CommandDispatcher<CommandSourceStack> dispatcher) {
        if (Services.AGNOS.isClient() && Config.INSTANCE.restoreDedicatedCommands.value()) {
            BanPlayerCommands.register(dispatcher);
            BanListCommands.register(dispatcher);
            PardonCommand.register(dispatcher);
            WhitelistCommand.register(dispatcher);
        }

        CommandE4mc.register(dispatcher);
    }
}
