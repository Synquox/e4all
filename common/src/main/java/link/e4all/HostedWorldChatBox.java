package link.e4all;

import net.minecraft.ChatFormatting;
import net.minecraft.network.chat.Component;

import java.util.Locale;

public final class HostedWorldChatBox {
    private HostedWorldChatBox() {}

    public static Component create(String domain, int port, boolean offline, boolean hide) {
        return create(domain, port, offline, false, hide);
    }

    public static Component create(String domain, int port, boolean offline, boolean uuidFixer, boolean hide) {
        String cleanDomain = domain != null ? domain : "localhost";
        Component displayDomain = hide
                ? Mirror.translatable("text.e4all_minecraft.chatbox.hidden")
                : Mirror.literal(cleanDomain);
        int displayPort = port > 0 ? port : 25565;

        Component domainComp = Mirror.style(
                displayDomain,
                ChatFormatting.GREEN,
                Boolean.TRUE,
                Mirror.copyToClipboard(cleanDomain),
                Mirror.showText(Mirror.translatable("text.e4all_minecraft.chatbox.copyHover"))
        );

        Component copyBtn = Mirror.style(
                Mirror.translatable("text.e4all_minecraft.chatbox.copyButton"),
                ChatFormatting.YELLOW,
                null,
                Mirror.copyToClipboard(cleanDomain),
                Mirror.showText(Mirror.translatable("text.e4all_minecraft.chatbox.copyBtnHover"))
        );

        Component stopBtn = Mirror.style(
                Mirror.translatable("text.e4all_minecraft.chatbox.stopButton"),
                ChatFormatting.RED,
                null,
                Mirror.runCommand("/e4all stop"),
                Mirror.showText(Mirror.translatable("text.e4all_minecraft.chatbox.stopBtnHover"))
        );

        Component msg = Mirror.append(
                Mirror.style(Mirror.literal("[e4all]"), ChatFormatting.GOLD, null, null, null),
                Mirror.translatable("text.e4all_minecraft.chatbox.hosted")
        );
        msg = Mirror.append(msg, Mirror.style(Mirror.translatable("text.e4all_minecraft.chatbox.domain"), ChatFormatting.GRAY, null, null, null));
        msg = Mirror.append(msg, domainComp);
        msg = Mirror.append(msg, Mirror.style(Mirror.translatable("text.e4all_minecraft.chatbox.port"), ChatFormatting.GRAY, null, null, null));
        msg = Mirror.append(msg, Mirror.style(Mirror.literal(String.valueOf(displayPort)), ChatFormatting.WHITE, null, null, null));
        msg = Mirror.append(msg, Mirror.literal("\n"));
        msg = Mirror.append(msg, copyBtn);
        msg = Mirror.append(msg, Mirror.literal(" "));
        msg = Mirror.append(msg, stopBtn);

        if (offline) {
            msg = Mirror.append(msg, Mirror.style(
                    Mirror.translatable(uuidFixer
                            ? "text.e4all_minecraft.chatbox.offlineNoticeUuidFix"
                            : "text.e4all_minecraft.chatbox.offlineNotice"),
                    ChatFormatting.YELLOW, null, null, null));
        }

        return msg;
    }

    public static boolean isPublishStarted(Component component) {
        if (component == null) return false;
        try {
            String key = DisconnectScreens.translationKeyOf(component);
            if (key != null && (key.equals("commands.publish.started") || key.equals("commands.publish.success") || key.startsWith("commands.publish."))) {
                return true;
            }
            for (Component sibling : Mirror.getSiblings(component)) {
                String sibKey = DisconnectScreens.translationKeyOf(sibling);
                if (sibKey != null && (sibKey.equals("commands.publish.started") || sibKey.equals("commands.publish.success") || sibKey.startsWith("commands.publish."))) {
                    return true;
                }
            }
            String text = Mirror.getString(component);
            if (text == null) return false;
            String lower = text.toLowerCase(Locale.ROOT);
            if (lower.startsWith("local game hosted on port") || lower.contains("hosted on port") || lower.startsWith("this world is now open to lan")) {
                return true;
            }
            if (lower.contains("world successfully hosted") || lower.contains("world hosted successfully")) {
                return true;
            }
            if (lower.startsWith("lokales spiel auf port") || lower.contains("gehostet auf port") || lower.contains("erfolgreich im lan freigegeben")) {
                return true;
            }
            if (lower.startsWith("partie locale") || lower.startsWith("partida local")) {
                return true;
            }
            return false;
        } catch (Throwable t) {
            return false;
        }
    }
}
