package link.e4mc.session;

import dev.xhyrom.e4mc.cloudflared.CloudflaredWrapper;
import link.e4mc.Config;
import link.e4mc.E4mcClient;
import link.e4mc.platform.Services;
import net.minecraft.client.Minecraft;
import net.minecraft.util.text.*;
import net.minecraft.util.text.event.ClickEvent;
import net.minecraft.util.text.event.HoverEvent;

public class CloudflaredHostSession implements E4mcSession {
    private CloudflaredWrapper wrapper;
    private volatile State state = State.STARTING;

    @Override
    public void startAsync() {
        wrapper = new CloudflaredWrapper();
        wrapper.startHostTunnel(E4mcClient.localRelayPort).whenComplete((domain, error) -> {
            if (error != null) {
                E4mcClient.LOGGER.error(error, "Cloudflared tunnel failed");
                state = State.UNHEALTHY;
                return;
            }

            state = State.STARTED;
            String fullDomain = "cloudflared://" + domain;
            E4mcClient.LOGGER.info("Domain assigned: {}", fullDomain);

            if (Services.AGNOS.isClient()) {
                Minecraft.getMinecraft().addScheduledTask(() -> {
                    String copyTarget = fullDomain;
                    int port = E4mcClient.localRelayPort > 0 ? E4mcClient.localRelayPort : 25565;

                    ITextComponent domainComp = new TextComponentString(fullDomain);
                    domainComp.setStyle(new Style()
                            .setColor(TextFormatting.GREEN)
                            .setUnderlined(true)
                            .setClickEvent(new ClickEvent(ClickEvent.Action.SUGGEST_COMMAND, copyTarget))
                            .setHoverEvent(new HoverEvent(HoverEvent.Action.SHOW_TEXT, new TextComponentString("Click to copy domain"))));

                    ITextComponent copyBtn = new TextComponentString("[Copy]");
                    copyBtn.setStyle(new Style()
                            .setColor(TextFormatting.YELLOW)
                            .setClickEvent(new ClickEvent(ClickEvent.Action.SUGGEST_COMMAND, copyTarget))
                            .setHoverEvent(new HoverEvent(HoverEvent.Action.SHOW_TEXT, new TextComponentString("Copy domain to clipboard"))));

                    ITextComponent stopBtn = new TextComponentString("[Stop]");
                    stopBtn.setStyle(new Style()
                            .setColor(TextFormatting.RED)
                            .setClickEvent(new ClickEvent(ClickEvent.Action.RUN_COMMAND, "/e4all stop"))
                            .setHoverEvent(new HoverEvent(HoverEvent.Action.SHOW_TEXT, new TextComponentString("Stop hosting (/e4all stop)"))));

                    ITextComponent chatMsg = new TextComponentString("\u00A76[e4all]\u00A7r World hosted!");
                    chatMsg.appendSibling(new TextComponentString("\n\u00A77Domain: "));
                    chatMsg.appendSibling(domainComp);
                    chatMsg.appendSibling(new TextComponentString("\n\u00A77Port: \u00A7f" + port));
                    chatMsg.appendSibling(new TextComponentString("\n"));
                    chatMsg.appendSibling(copyBtn);
                    chatMsg.appendSibling(new TextComponentString(" "));
                    chatMsg.appendSibling(stopBtn);

                    if (Config.INSTANCE.offlineMode.value()) {
                        chatMsg.appendSibling(new TextComponentString(Config.INSTANCE.uuidFixer.value()
                                ? "\n\u00A7e\u26A0 Offline mode + UUID Fix: offline clients can join (Mojang UUIDs resolved)."
                                : "\n\u00A7e\u26A0 Offline mode: offline clients can join."));
                    }

                    Minecraft.getMinecraft().ingameGUI.getChatGUI().printChatMessage(chatMsg);

                    TextComponentTranslation warningMessage = new TextComponentTranslation("text.e4mc_minecraft.cloudflaredWarning");
                    warningMessage.setStyle(new Style()
                            .setColor(TextFormatting.YELLOW));

                    Minecraft.getMinecraft().ingameGUI.getChatGUI().printChatMessage(warningMessage);
                });
            }
        });
    }

    @Override
    public void stop() {
        state = State.STOPPING;
        if (wrapper != null) wrapper.stop();
        state = State.STOPPED;
    }

    @Override
    public State getState() {
        return state;
    }
}
