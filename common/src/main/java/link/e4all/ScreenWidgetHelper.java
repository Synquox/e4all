package link.e4all;

import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.components.EditBox;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.network.chat.Component;

import java.lang.reflect.Method;

public final class ScreenWidgetHelper {
    private ScreenWidgetHelper() {}

    private static final String[] ADD_WIDGET_NAMES = {
            "addRenderableWidget",
            "addDrawableChild",
            "method_37063",
            "m_142416_",
            "addButton",
            "method_25411",
            "m_96587_"
    };

    public static Component getOnlineModeButtonText(boolean offlineMode) {
        return Mirror.translatable("text.e4all_minecraft.onlineMode")
                .copy()
                .append(Mirror.translatable(offlineMode ? "text.e4all_minecraft.onlineModeFalse" : "text.e4all_minecraft.onlineModeTrue"));
    }

    public static Object updateOrCreateOnlineModeButton(Screen screen, Object currentButton, String screenName) {
        try {
            int buttonW = 150, buttonH = 20;
            int centerX = screen.width / 2 - buttonW / 2;
            int y = screen.height - 75;
            for (var child : screen.children()) {
                if (child instanceof EditBox portField) {
                    y = portField.getY() + portField.getHeight() + 6;
                    break;
                }
            }
            y = Math.max(0, Math.min(y, screen.height - buttonH - 28));

            if (currentButton instanceof Button b && screen.children().contains(b)) {
                b.setX(centerX);
                b.setY(y);
                return b;
            }

            Button button = Button.builder(getOnlineModeButtonText(Config.INSTANCE.offlineMode.value()), b -> {
                boolean newValue = !Config.INSTANCE.offlineMode.value();
                Config.INSTANCE.offlineMode.setValue(newValue, true);
                b.setMessage(getOnlineModeButtonText(newValue));
            }).bounds(centerX, y, buttonW, buttonH).build();
            applyOnlineModeTooltip(button);

            addWidget(screen, button);
            return button;
        } catch (Throwable e) {
            E4allClient.LOGGER.warn("Failed to add Online Mode button to " + screenName, e);
        }
        return currentButton;
    }

    private static final ClassValue<Method> ADD_WIDGET_METHOD = new ClassValue<>() {
        @Override
        protected Method computeValue(Class<?> screenClass) {
            Class<?> current = screenClass;
            while (current != null && current != Object.class) {
                for (String name : ADD_WIDGET_NAMES) {
                    for (Method method : current.getDeclaredMethods()) {
                        if (method.getName().equals(name)
                                && method.getParameterCount() == 1
                                && method.getParameterTypes()[0].isAssignableFrom(Button.class)) {
                            method.setAccessible(true);
                            return method;
                        }
                    }
                }
                current = current.getSuperclass();
            }
            return null;
        }
    };

    private static final class TooltipSupport {
        static final Method CREATE_METHOD;
        static final Method SET_TOOLTIP_METHOD;

        static {
            Method create = null;
            Method set = null;
            try {
                Class<?> tooltipCls = Class.forName("net.minecraft.client.gui.components.Tooltip");
                create = tooltipCls.getMethod("create", Component.class);
                set = Button.class.getMethod("setTooltip", tooltipCls);
            } catch (Throwable ignored) {
                // Tooltip was introduced in MC 1.19.3; older versions safely skip it
            }
            CREATE_METHOD = create;
            SET_TOOLTIP_METHOD = set;
        }
    }

    public static void applyOnlineModeTooltip(Button button) {
        if (button == null || TooltipSupport.CREATE_METHOD == null || TooltipSupport.SET_TOOLTIP_METHOD == null) {
            return;
        }
        try {
            Object tooltip = TooltipSupport.CREATE_METHOD.invoke(null, Mirror.translatable("text.e4all_minecraft.onlineMode.tooltip"));
            TooltipSupport.SET_TOOLTIP_METHOD.invoke(button, tooltip);
        } catch (Throwable ignored) {
        }
    }

    private static void addWidget(Screen screen, Button widget) {
        if (screen == null || widget == null) return;
        Method method = ADD_WIDGET_METHOD.get(screen.getClass());
        if (method == null) return;
        try {
            method.invoke(screen, widget);
        } catch (ReflectiveOperationException | RuntimeException ignored) {
        }
    }
}
