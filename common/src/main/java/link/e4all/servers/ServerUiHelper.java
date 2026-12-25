package link.e4all.servers;

import link.e4all.E4allClient;
import net.minecraft.client.gui.Font;
import net.minecraft.client.gui.components.EditBox;
import net.minecraft.client.gui.components.StringWidget;
import net.minecraft.network.chat.Component;
import net.minecraft.util.FormattedCharSequence;

import java.lang.reflect.Method;
import java.util.function.BiFunction;

public final class ServerUiHelper {
    private ServerUiHelper() {}

    public static StringWidget centeredString(Font font, int centerX, int y, int maxWidth, Component text) {
        int rawW = font.width(text);
        int w = Math.max(1, maxWidth > 0 ? Math.min(rawW, maxWidth) : rawW);
        int x = Math.max(0, centerX - w / 2);
        StringWidget widget = new StringWidget(x, y, w, 10, text, font);
        invokeNoArg(widget, "alignCenter", "method_48963", "m_269116_");
        return widget;
    }

    public static StringWidget leftString(Font font, int x, int y, int maxWidth, Component text) {
        int w = Math.max(1, maxWidth > 0 ? Math.min(font.width(text), maxWidth) : font.width(text));
        StringWidget widget = new StringWidget(x, y, w, 10, text, font);
        invokeNoArg(widget, "alignLeft", "method_48962", "m_269447_");
        return widget;
    }

    public static StringWidget rightString(Font font, int rightX, int y, int maxWidth, Component text) {
        int w = Math.max(1, maxWidth > 0 ? Math.min(font.width(text), maxWidth) : font.width(text));
        int x = Math.max(0, rightX - w);
        StringWidget widget = new StringWidget(x, y, w, 10, text, font);
        invokeNoArg(widget, "alignRight", "method_48964", "m_269258_");
        return widget;
    }

    public static String fitText(Font font, String text, int maxPx) {
        if (text == null || text.isEmpty()) return "";
        String clean = text.replace('\r', ' ').replace('\n', ' ').trim();
        if (maxPx <= 0 || font.width(clean) <= maxPx) {
            return clean;
        }
        String ellipsis = "...";
        int ellipsisW = font.width(ellipsis);
        if (maxPx <= ellipsisW) {
            return ellipsis;
        }
        String fitted = font.plainSubstrByWidth(clean, maxPx - ellipsisW);
        if (fitted == null || fitted.isEmpty()) {
            return ellipsis;
        }
        return fitted + ellipsis;
    }

    public static void maskPasswordBox(EditBox box) {
        if (box == null) return;
        try {
            BiFunction<String, Integer, FormattedCharSequence> formatter = (shown, pos) -> {
                if (shown == null || shown.isEmpty()) {
                    return FormattedCharSequence.EMPTY;
                }
                String masked = "*".repeat(shown.length());
                return FormattedCharSequence.forward(masked, net.minecraft.network.chat.Style.EMPTY);
            };
            box.setFormatter(formatter);
        } catch (Throwable t) {
            E4allClient.LOGGER.debug("e4all: password EditBox masking unavailable: {}", t.getMessage());
        }
    }

    private static void invokeNoArg(Object target, String... names) {
        for (String name : names) {
            try {
                Method m = target.getClass().getMethod(name);
                m.invoke(target);
                return;
            } catch (Throwable ignored) {
            }
        }
    }
}
