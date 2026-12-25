package link.e4all;

import link.e4all.auth.PendingPasswordAuth;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.screens.ConnectScreen;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.multiplayer.ServerData;
import net.minecraft.client.multiplayer.resolver.ServerAddress;

import java.lang.reflect.Method;
import java.lang.reflect.Modifier;

public final class E4allConnect {
    private E4allConnect() {}

    public static boolean launch(Screen parent, String ticket, String serverName, char[] passwordMemoryOnly) {
        if (ticket == null || ticket.isBlank()) {
            return false;
        }
        try {
            if (passwordMemoryOnly != null && passwordMemoryOnly.length > 0) {
                PendingPasswordAuth.put(ticket, passwordMemoryOnly);
            }
            ServerAddress address = ServerAddress.parseString("e4all.local");
            ((TicketSmuggler) (Object) address).e4mc$setSmuggledTicket(ticket);
            String displayName = serverName == null || serverName.isBlank()
                    ? Mirror.translatedString("text.e4all_minecraft.servers.password.defaultName") : serverName;
            ServerData data = createServerData(displayName, "e4all.local");
            invokeStartConnecting(parent, Minecraft.getInstance(), address, data);
            return true;
        } catch (Throwable t) {
            PendingPasswordAuth.remove(ticket);
            E4allClient.LOGGER.warn("e4all: failed to start direct connection", t);
            return false;
        }
    }

    private static ServerData createServerData(String name, String host) throws Exception {
        try {
            // Loom remaps the class and enum field references for Fabric.
            return new ServerData(name, host, ServerData.Type.OTHER);
        } catch (NoSuchMethodError | NoClassDefFoundError | NoSuchFieldError ignored) {
            return ServerData.class.getConstructor(String.class, String.class, boolean.class)
                    .newInstance(name, host, false);
        }
    }

    private static void invokeStartConnecting(Screen parent, Minecraft mc, ServerAddress address, ServerData data) throws Exception {
        // 1.20-1.20.4
        try {
            ConnectScreen.startConnecting(parent, mc, address, data, false);
            return;
        } catch (NoSuchMethodError ignored) {
        }
        // Newer versions add a nullable final argument. Match parameter types so
        // the lookup also works in Fabric's runtime namespace.
        Method withState = findConnectingMethod(true);
        if (withState != null) {
            withState.invoke(null, parent, mc, address, data, false, null);
            return;
        }
        // Older versions have no quick-play argument.
        Method legacy = findConnectingMethod(false);
        if (legacy == null) {
            throw new NoSuchMethodException("No compatible ConnectScreen connection method");
        }
        legacy.invoke(null, parent, mc, address, data);
    }

    private static Method findConnectingMethod(boolean withState) throws NoSuchMethodException {
        Method found = null;
        for (Method method : ConnectScreen.class.getMethods()) {
            if (!Modifier.isStatic(method.getModifiers()) || method.getReturnType() != void.class) continue;
            Class<?>[] params = method.getParameterTypes();
            if (params.length != (withState ? 6 : 4)
                    || params[0] != Screen.class || params[1] != Minecraft.class
                    || params[2] != ServerAddress.class || params[3] != ServerData.class) continue;
            if (withState && (params[4] != boolean.class || params[5].isPrimitive())) continue;
            if (found != null) throw new NoSuchMethodException("Ambiguous ConnectScreen connection method");
            found = method;
        }
        return found;
    }
}
