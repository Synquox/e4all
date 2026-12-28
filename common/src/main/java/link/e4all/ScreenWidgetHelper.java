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

    private static final String[] LEGACY_RENDER_BACKGROUND_NAMES = {
            "renderBackground",
            "method_25420",
            "m_7333_",
            "m_280273_"
    };

    private static final ClassValue<Method> LEGACY_RENDER_BACKGROUND_METHOD = new ClassValue<>() {
        @Override
        protected Method computeValue(Class<?> screenClass) {
            Class<?> current = screenClass;
            while (current != null && current != Object.class) {
                for (Method method : current.getDeclaredMethods()) {
                    if (method.getParameterCount() == 1 && isLegacyRenderBackgroundName(method.getName())) {
                        method.setAccessible(true);
                        return method;
                    }
                }
                current = current.getSuperclass();
            }
            return null;
        }
    };

    private static boolean isLegacyRenderBackgroundName(String name) {
        for (String candidate : LEGACY_RENDER_BACKGROUND_NAMES) {
            if (candidate.equals(name)) {
                return true;
            }
        }
        return false;
    }

    public static void renderLegacyBackground(Object screen, Object graphics) {
        if (!(screen instanceof E4allBackgroundScreen) || graphics == null) {
            return;
        }
        try {
            Method method = LEGACY_RENDER_BACKGROUND_METHOD.get(screen.getClass());
            if (method != null && method.getParameterTypes()[0].isInstance(graphics)) {
                method.invoke(screen, graphics);
            }
        } catch (Throwable ignored) {
        }
    }

    public static Component getOnlineModeButtonText() {
        boolean offlineMode = Config.INSTANCE.offlineMode.value();
        boolean uuidFixer = Config.INSTANCE.uuidFixer.value();
        return getOnlineModeButtonText(offlineMode, uuidFixer);
    }

    public static Component getOnlineModeButtonText(boolean offlineMode) {
        return getOnlineModeButtonText(offlineMode, Config.INSTANCE.uuidFixer.value());
    }

    public static Component getOnlineModeButtonText(boolean offlineMode, boolean uuidFixer) {
        String stateKey = !offlineMode
                ? "text.e4all_minecraft.onlineModeTrue"
                : (uuidFixer ? "text.e4all_minecraft.onlineModeFalseUuidFix" : "text.e4all_minecraft.onlineModeFalse");
        return Mirror.translatable("text.e4all_minecraft.onlineMode")
                .copy()
                .append(Mirror.translatable(stateKey));
    }

    public static void cycleOnlineModeState() {
        boolean offline = Config.INSTANCE.offlineMode.value();
        boolean uuidFixer = Config.INSTANCE.uuidFixer.value();
        if (!offline) {
            Config.INSTANCE.offlineMode.setValue(true, true);
            Config.INSTANCE.uuidFixer.setValue(false, true);
        } else if (!uuidFixer) {
            Config.INSTANCE.offlineMode.setValue(true, true);
            Config.INSTANCE.uuidFixer.setValue(true, true);
        } else {
            Config.INSTANCE.offlineMode.setValue(false, true);
            Config.INSTANCE.uuidFixer.setValue(false, true);
        }
    }

    public static Object updateOrCreateOnlineModeButton(Screen screen, Object currentButton, String screenName) {
        try {
            int buttonW = 200, buttonH = 20;
            int centerX = screen.width / 2 - buttonW / 2;
            int y = screen.height - 75;
            for (var child : screen.children()) {
                if (child instanceof EditBox portField) {
                    y = portField.getY() + portField.getHeight() + 6;
                    // ShareToLanScreen has room for both e4all controls below the port field.
                    // Reserve the first row for Server Settings and put Online Mode underneath.
                    y += 24;
                    break;
                }
            }
            y = Math.max(0, Math.min(y, screen.height - buttonH - 28));

            if (currentButton instanceof Button b && screen.children().contains(b)) {
                b.setX(centerX);
                b.setY(y);
                b.setWidth(buttonW);
                b.setMessage(getOnlineModeButtonText());
                applyOnlineModeTooltip(b);
                return b;
            }

            Button button = Button.builder(getOnlineModeButtonText(), b -> {
                cycleOnlineModeState();
                b.setMessage(getOnlineModeButtonText());
                applyOnlineModeTooltip(b);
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
            boolean offline = Config.INSTANCE.offlineMode.value();
            boolean uuidFixer = Config.INSTANCE.uuidFixer.value();
            String key = !offline
                    ? "text.e4all_minecraft.onlineMode.tooltip.online"
                    : (uuidFixer ? "text.e4all_minecraft.onlineMode.tooltip.uuidFix" : "text.e4all_minecraft.onlineMode.tooltip");
            Object tooltip = TooltipSupport.CREATE_METHOD.invoke(null, Mirror.translatable(key));
            TooltipSupport.SET_TOOLTIP_METHOD.invoke(button, tooltip);
        } catch (Throwable ignored) {
        }
    }

    public static Object updateOrCreateJoinButton(Screen screen, Object currentButton) {
        try {
            int buttonW = 104, buttonH = 20;
            int x = screen.width - buttonW - 8;
            int y = 8;

            if (currentButton instanceof Button b && screen.children().contains(b)) {
                b.setX(x);
                b.setY(y);
                b.setWidth(buttonW);
                return b;
            }

            Button button = Button.builder(Mirror.translatable("text.e4all_minecraft.servers.button.open"), b -> {
                setScreen(new link.e4all.servers.E4AllServersScreen(screen));
            }).bounds(x, y, buttonW, buttonH).build();

            addWidget(screen, button);
            return button;
        } catch (Throwable e) {
            E4allClient.LOGGER.warn("Failed to add E4All Servers button to Multiplayer screen", e);
        }
        return currentButton;
    }

    public static Object updateOrCreateServerSettingsButton(Screen screen, Object currentButton, String screenName) {
        try {
            int buttonW = 200, buttonH = 20;
            int centerX = screen.width / 2 - buttonW / 2;
            int onlineY = screen.height - 75;
            for (var child : screen.children()) {
                if (child instanceof EditBox portField) {
                    onlineY = portField.getY() + portField.getHeight() + 6;
                    break;
                }
            }
            // The first row starts below the port field; Online Mode is placed on the next row.
            int maxY = screen.height - buttonH - 28 - 24;
            int y = Math.max(4, Math.min(onlineY, maxY));
            int x = centerX;

            if (currentButton instanceof Button b && screen.children().contains(b)) {
                b.setX(x);
                b.setY(y);
                b.setWidth(buttonW);
                return b;
            }

            Button button = Button.builder(Mirror.translatable("text.e4all_minecraft.servers.button.settings"), b -> {
                setScreen(new link.e4all.servers.HostSettingsScreen(screen));
            }).bounds(x, y, buttonW, buttonH).build();

            addWidget(screen, button);
            return button;
        } catch (Throwable e) {
            E4allClient.LOGGER.warn("Failed to add E4All Server Settings button to " + screenName, e);
        }
        return currentButton;
    }

    public static void setScreen(Screen screen) {
        try {
            net.minecraft.client.Minecraft mc = net.minecraft.client.Minecraft.getInstance();
            if (mc == null) {
                return;
            }
            for (String methodName : new String[]{"setScreen", "method_1507", "m_91152_"}) {
                try {
                    Method m = mc.getClass().getMethod(methodName, Screen.class);
                    m.invoke(mc, screen);
                    return;
                } catch (NoSuchMethodException ignored) {
                }
            }
            try {
                java.lang.reflect.Field guiField = mc.getClass().getField("gui");
                Object gui = guiField.get(mc);
                if (gui != null) {
                    Method m = gui.getClass().getMethod("setScreen", Screen.class);
                    m.invoke(gui, screen);
                    return;
                }
            } catch (NoSuchFieldException | NoSuchMethodException ignored) {
            }
            try {
                Method m = mc.getClass().getMethod("setScreenAndShow", Screen.class);
                m.invoke(mc, screen);
            } catch (NoSuchMethodException ignored) {
                E4allClient.LOGGER.warn("e4all: could not find a compatible setScreen method on Minecraft");
            }
        } catch (Throwable t) {
            E4allClient.LOGGER.warn("e4all: failed to open screen {}", screen, t);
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
