package link.e4all;

import net.minecraft.ChatFormatting;
import net.minecraft.network.chat.Component;

public final class HostedWorldChatBox {
    private HostedWorldChatBox() {}

    public static Component create(String domain, int port, boolean offline, boolean hide) {
        return create(domain, port, offline, false, hide, false);
    }

    public static Component create(String domain, int port, boolean offline, boolean uuidFixer, boolean hide) {
        return create(domain, port, offline, uuidFixer, hide, false);
    }

    public static Component create(String domain, int port, boolean offline, boolean uuidFixer, boolean hide, boolean offerShortInvite) {
        String cleanDomain = domain != null ? domain : "localhost";
        boolean isLongInvite = cleanDomain.startsWith("v1_");
        Component displayDomain = hide
                ? Mirror.translatable("text.e4all_minecraft.chatbox.hidden")
                : (isLongInvite
                        ? Mirror.literal("v1... (click to copy)")
                        : Mirror.literal(cleanDomain));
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

        if (offerShortInvite) {
            Component shortInvitePrompt = Mirror.style(
                    Mirror.translatable("text.e4all_minecraft.shortInvite.prompt"),
                    ChatFormatting.AQUA,
                    Boolean.TRUE,
                    Mirror.runCommand("/e4all invite"),
                    Mirror.showText(Mirror.translatable("text.e4all_minecraft.shortInvite.promptHover"))
            );
            msg = Mirror.append(msg, Mirror.literal("\n"));
            msg = Mirror.append(msg, shortInvitePrompt);
        }

        return msg;
    }

    public static boolean isPublishStarted(Component component) {
        if (component == null) return false;
        try {
            if (PublishNoticeMatcher.isPublishNotice(DisconnectScreens.translationKeyOf(component), null)) {
                return true;
            }
            for (Component sibling : Mirror.getSiblings(component)) {
                if (PublishNoticeMatcher.isPublishNotice(DisconnectScreens.translationKeyOf(sibling), null)) {
                    return true;
                }
            }
            return PublishNoticeMatcher.isPublishNotice(null, Mirror.getString(component));
        } catch (Throwable t) {
            return false;
        }
    }
}
