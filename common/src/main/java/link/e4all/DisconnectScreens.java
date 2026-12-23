package link.e4all;

import net.minecraft.client.gui.screens.DisconnectedScreen;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.network.chat.Component;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;

public final class DisconnectScreens {

    private DisconnectScreens() {}

    public static boolean isTunnelConnection(net.minecraft.network.Connection connection) {
        return E4allTunnels.isTunnel(connection);
    }

    private static final class DisconnectedScreenReflection {
        // Mojang name first, then the Fabric intermediary name (Loom doesn't remap reflection strings)
        static final Field REASON_FIELD = findField("reason", "field_2457");
        static final Field DETAILS_FIELD = findField("details", "field_52131");
        static final Field PARENT_FIELD = findField("parent", "field_2456");
        static final Method DETAILS_REASON_METHOD = findDetailsReasonMethod(DETAILS_FIELD);

        private static Field findField(String... names) {
            for (String name : names) {
                try {
                    Field f = DisconnectedScreen.class.getDeclaredField(name);
                    f.setAccessible(true);
                    return f;
                } catch (Throwable ignored) {
                }
            }
            return null;
        }

        private static Method findDetailsReasonMethod(Field detailsField) {
            if (detailsField == null) return null;
            for (String name : new String[]{"reason", "comp_2853"}) {
                try {
                    Method m = detailsField.getType().getMethod(name);
                    m.setAccessible(true);
                    return m;
                } catch (Throwable ignored) {
                }
            }
            return null;
        }
    }

    private static final class GenericDisconnectHolder {
        static final Component MESSAGE = resolveGenericDisconnectMessage();

        private static Component resolveGenericDisconnectMessage() {
            Component generic = firstStaticComponent("net.minecraft.client.multiplayer.ClientCommonPacketListenerImpl");
            if (generic == null) generic = firstStaticComponent("net.minecraft.class_8673");
            if (generic == null) generic = firstStaticComponent("net.minecraft.client.multiplayer.ClientPacketListener");
            return generic != null ? generic : firstStaticComponent("net.minecraft.class_634");
        }
    }

    private static final ClassValue<Method> COMPONENT_KEY_METHOD = new ClassValue<>() {
        @Override
        protected Method computeValue(Class<?> cls) {
            for (String name : new String[]{"getKey", "method_11022"}) {
                try {
                    Method m = cls.getMethod(name);
                    m.setAccessible(true);
                    return m;
                } catch (Throwable ignored) {
                }
            }
            return null;
        }
    };

    public static Component reasonOf(DisconnectedScreen screen) {
        if (screen == null) return null;
        try {
            if (DisconnectedScreenReflection.REASON_FIELD != null) {
                Object value = DisconnectedScreenReflection.REASON_FIELD.get(screen);
                if (value instanceof Component c) return c;
            }
            if (DisconnectedScreenReflection.DETAILS_FIELD != null && DisconnectedScreenReflection.DETAILS_REASON_METHOD != null) {
                Object record = DisconnectedScreenReflection.DETAILS_FIELD.get(screen);
                if (record != null) {
                    Object value = DisconnectedScreenReflection.DETAILS_REASON_METHOD.invoke(record);
                    if (value instanceof Component c) return c;
                }
            }
        } catch (Throwable ignored) {
        }
        return null;
    }

    public static Screen parentOf(DisconnectedScreen screen) {
        if (screen == null || DisconnectedScreenReflection.PARENT_FIELD == null) return null;
        try {
            Object value = DisconnectedScreenReflection.PARENT_FIELD.get(screen);
            if (value instanceof Screen s) return s;
        } catch (Throwable ignored) {
        }
        return null;
    }

    public static Component genericDisconnectMessage() {
        return GenericDisconnectHolder.MESSAGE;
    }

    public static boolean isUnexplainedTunnelDrop(Component reason) {
        if (reason == null) return true;
        String text = reason.getString();
        if (text == null || text.isEmpty()) return true;
        if (text.startsWith("e4all: Connection lost")) return true;
        String key = translationKeyOf(reason);
        if (key != null) {
            return key.equals("multiplayer.disconnect.generic")
                    || key.equals("disconnect.endOfStream")
                    || key.equals("disconnect.disconnected")
                    || key.equals("text.e4all_minecraft.connectionLost");
        }
        Component generic = genericDisconnectMessage();
        return generic != null && text.equals(generic.getString());
    }

    public static DisconnectedScreen withHint(DisconnectedScreen original, Component hint) {
        try {
            Component reason = reasonOf(original);
            if (reason == null) return null;
            Component combined = Mirror.append(reason, Mirror.append(Mirror.literal("\n"), hint));
            return new DisconnectedScreen(parentOf(original), original.getTitle(), combined);
        } catch (Throwable t) {
            return null;
        }
    }

    private static Component firstStaticComponent(String ownerClassName) {
        try {
            Class<?> owner = Class.forName(ownerClassName);
            Component fallback = null;
            for (Field field : owner.getDeclaredFields()) {
                if (!Modifier.isStatic(field.getModifiers())) continue;
                if (!Component.class.isAssignableFrom(field.getType())) continue;
                field.setAccessible(true);
                Object value = field.get(null);
                if (value instanceof Component c) {
                    String fieldName = field.getName();
                    if ("GENERIC_DISCONNECT_MESSAGE".equals(fieldName)
                            || "field_45594".equals(fieldName)
                            || "field_26620".equals(fieldName)) return c;
                    if (fallback == null) fallback = c;
                }
            }
            return fallback;
        } catch (Throwable ignored) {
            return null;
        }
    }

    public static String translationKeyOf(Component component) {
        if (component == null) return null;
        if (component.getContents() instanceof net.minecraft.network.chat.contents.TranslatableContents tc) {
            return tc.getKey();
        }
        Method m = COMPONENT_KEY_METHOD.get(component.getClass());
        if (m == null) return null;
        try {
            Object key = m.invoke(component);
            if (key instanceof String s) return s;
        } catch (Throwable ignored) {}
        return null;
    }
}
