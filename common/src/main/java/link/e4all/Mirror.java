package link.e4all;

import com.mojang.authlib.GameProfile;
import com.mojang.brigadier.arguments.ArgumentType;
import com.mojang.brigadier.builder.ArgumentBuilder;
import com.mojang.brigadier.builder.LiteralArgumentBuilder;
import com.mojang.brigadier.exceptions.CommandSyntaxException;
import net.minecraft.ChatFormatting;
import net.minecraft.client.Minecraft;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.arguments.EntityArgument;
import net.minecraft.network.Connection;
import net.minecraft.network.chat.*;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.players.PlayerList;

import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.net.URI;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.function.Consumer;
import java.util.function.Predicate;
import java.util.function.UnaryOperator;

public final class Mirror {
    private static final Class<?> PERMISSION_PROVIDER_CHECK_CLASS;
    private static final Predicate<?> ALWAYS_PASS_PERMISSION_CHECK;

    static {
        Class<?> ppc = null;
        Predicate<?> alwaysPass = null;
        for (String name : new String[]{
                "net.minecraft.server.permissions.PermissionProviderCheck",
                "net.minecraft.class_12095"
        }) {
            try {
                ppc = Class.forName(name);
                break;
            } catch (Throwable ignored) {}
        }
        if (ppc != null) {
            try {
                Object val = ppc.getField("ALWAYS_PASS").get(null);
                if (val instanceof Predicate<?> pred) {
                    alwaysPass = pred;
                }
            } catch (Throwable ignored) {}
        }
        PERMISSION_PROVIDER_CHECK_CLASS = ppc;
        ALWAYS_PASS_PERMISSION_CHECK = alwaysPass;
    }

    private static volatile OwnerPermissionBridge ownerPermissionBridge;
    private static volatile boolean ownerPermissionBridgeFailed;

    private Mirror() {}

    // Fabric runs on intermediary names and Loom doesn't remap reflection strings,
    // so lookups list the Mojang name and the intermediary one
    private static Class<?> findClass(String... names) {
        for (String name : names) {
            try {
                return Class.forName(name);
            } catch (ClassNotFoundException ignored) {
            }
        }
        return null;
    }

    private static Method findMethod(Class<?> owner, Class<?>[] params, String... names) {
        for (String name : names) {
            try {
                return owner.getMethod(name, params);
            } catch (NoSuchMethodException ignored) {
            }
        }
        return null;
    }

    private static Field findField(Class<?> owner, String... names) throws NoSuchFieldException {
        for (String name : names) {
            try {
                return owner.getField(name);
            } catch (NoSuchFieldException ignored) {
            }
        }
        throw new NoSuchFieldException(String.join("/", names) + " on " + owner.getName());
    }

    private static boolean matchesSimpleName(Class<?> cls, String... names) {
        for (String name : names) {
            if (cls.getSimpleName().equalsIgnoreCase(name)) return true;
        }
        return false;
    }


    public static Component literal(String text) {
        if (text == null) text = "";
        try {
            return Component.literal(text);
        } catch (NoSuchMethodError | Exception e) {
            try {
                Class<?> tc = findClass("net.minecraft.network.chat.TextComponent", "net.minecraft.class_2585");
                return (Component) tc.getConstructor(String.class).newInstance(text);
            } catch (Throwable t) {
                return Component.nullToEmpty(text);
            }
        }
    }

    public static Component translatable(String text, Object... args) {
        if (text == null) text = "";
        try {
            return Component.translatable(text, args);
        } catch (NoSuchMethodError | Exception e) {
            try {
                Class<?> tc = findClass("net.minecraft.network.chat.TranslatableComponent", "net.minecraft.class_2588");
                return (Component) tc.getConstructor(String.class, Object[].class).newInstance(text, args);
            } catch (Throwable t) {
                return literal(text);
            }
        }
    }

    public static Component append(Component component, Component other) {
        if (component == null) return other;
        if (other == null) return component;
        if (component instanceof MutableComponent mc) return mc.append(other);
        return component.copy().append(other);
    }

    public static List<Component> getSiblings(Component component) {
        return component == null ? Collections.emptyList() : component.getSiblings();
    }

    public static String getString(Component component) {
        return component == null ? "" : component.getString();
    }


    public static ClickEvent runCommand(String command) {
        if (command == null) return null;
        try {
            return new ClickEvent(ClickEvent.Action.RUN_COMMAND, command);
        } catch (Throwable t) {
            return createModernClickEvent(command, "RunCommand", "class_10609");
        }
    }

    public static ClickEvent copyToClipboard(String text) {
        if (text == null) return null;
        try {
            return new ClickEvent(ClickEvent.Action.COPY_TO_CLIPBOARD, text);
        } catch (Throwable t) {
            return createModernClickEvent(text, "CopyToClipboard", "class_10606");
        }
    }

    public static ClickEvent openUrlEvent(String url) {
        if (url == null) return null;
        try {
            return new ClickEvent(ClickEvent.Action.OPEN_URL, url);
        } catch (Throwable t) {
            return createModernClickEvent(url, "OpenUrl", "class_10608");
        }
    }

    // simpleNames holds the Mojang name and the Fabric intermediary name of the nested class
    private static ClickEvent createModernClickEvent(String value, String... simpleNames) {
        try {
            for (Class<?> nested : ClickEvent.class.getDeclaredClasses()) {
                if (matchesSimpleName(nested, simpleNames)) {
                    try {
                        return (ClickEvent) nested.getConstructor(String.class).newInstance(value);
                    } catch (NoSuchMethodException ignored) {}
                    try {
                        return (ClickEvent) nested.getConstructor(URI.class).newInstance(URI.create(value));
                    } catch (NoSuchMethodException ignored) {}
                }
            }
        } catch (Throwable ignored) {}
        return null;
    }

    public static HoverEvent showText(Component text) {
        if (text == null) return null;
        try {
            return new HoverEvent(HoverEvent.Action.SHOW_TEXT, text);
        } catch (Throwable t) {
            try {
                for (Class<?> nested : HoverEvent.class.getDeclaredClasses()) {
                    if (matchesSimpleName(nested, "ShowText", "class_10613")) {
                        return (HoverEvent) nested.getConstructor(Component.class).newInstance(text);
                    }
                }
            } catch (Throwable ignored) {}
            return null;
        }
    }

    public static Component style(Component component, ChatFormatting color, Boolean underlined, ClickEvent click, HoverEvent hover) {
        if (component == null) return null;
        try {
            Style s = Style.EMPTY;
            if (color != null) s = s.withColor(color);
            if (underlined != null) s = s.withUnderlined(underlined);
            if (click != null) s = s.withClickEvent(click);
            if (hover != null) s = s.withHoverEvent(hover);
            Style finalStyle = s;
            if (component instanceof MutableComponent mc) {
                return mc.withStyle(style -> finalStyle.applyTo(style));
            }
            return component.copy().withStyle(style -> finalStyle.applyTo(style));
        } catch (Throwable t) {
            return component;
        }
    }


    public static Component withStyle(Component component, UnaryOperator<Style> operator) {
        if (component == null) return null;
        if (component instanceof MutableComponent mc) return mc.withStyle(operator);
        return component.copy().withStyle(operator);
    }


    public static ArgumentType<?> playerArgument() {
        try {
            // Widen to Object first so javac emits checkcast ArgumentType (EntityArgument no longer implements ArgumentType in 26.4+).
            Object arg = EntityArgument.player();
            return (ArgumentType<?>) arg;
        } catch (NoSuchMethodError e) {
            try {
                Method m = EntityArgument.class.getMethod("player");
                return (ArgumentType<?>) m.invoke(null);
            } catch (Throwable t) {
                throw new RuntimeException("Failed to resolve EntityArgument.player()", t);
            }
        }
    }

    @SuppressWarnings("unchecked")
    public static Predicate<CommandSourceStack> commandRequirement(Predicate<CommandSourceStack> fallback) {
        if (ALWAYS_PASS_PERMISSION_CHECK != null) {
            return (Predicate<CommandSourceStack>) ALWAYS_PASS_PERMISSION_CHECK;
        }
        return fallback;
    }

    // wrap dedicated-server check so the singleplayer host can use restored commands too
    @SuppressWarnings("unchecked")
    public static ArgumentBuilder<CommandSourceStack, LiteralArgumentBuilder<CommandSourceStack>> requiresOwnerOr(
            LiteralArgumentBuilder<CommandSourceStack> instance,
            Predicate<CommandSourceStack> predicate) {
        if (isPermissionProviderCheck(predicate)) {
            OwnerPermissionBridge bridge = getOwnerPermissionBridge(predicate.getClass());
            if (bridge != null) {
                try {
                    Predicate<CommandSourceStack> wrapped = (Predicate<CommandSourceStack>) bridge.wrapProviderCheck(predicate);
                    if (wrapped != null) {
                        return instance.requires(wrapped);
                    }
                } catch (Throwable t) {
                    E4allClient.LOGGER.warn("e4all: failed to wrap PermissionProviderCheck for owner command access", t);
                }
            }
            return instance.requires(predicate);
        }
        return instance.requires(src -> {
            try {
                if (isSingleplayerOwner(src.getServer(), src.getPlayerOrException())) {
                    return true;
                }
            } catch (CommandSyntaxException ignored) {}
            return predicate.test(src);
        });
    }

    public static Object wrapOwnerPermissionSet(ServerPlayer player, Object originalPermSet) {
        if (originalPermSet == null || player == null) {
            return originalPermSet;
        }
        try {
            if (!Config.INSTANCE.restoreDedicatedCommands.value()) {
                return originalPermSet;
            }
        } catch (Throwable ignored) {}

        MinecraftServer server = getServer(player);
        if (!isSingleplayerOwner(server, player)) {
            return originalPermSet;
        }
        OwnerPermissionBridge bridge = getOwnerPermissionBridge(null);
        if (bridge == null) {
            return originalPermSet;
        }
        return bridge.wrapPermissionSet(originalPermSet);
    }

    private static boolean isPermissionProviderCheck(Predicate<?> predicate) {
        if (predicate == null) return false;
        if (PERMISSION_PROVIDER_CHECK_CLASS != null && PERMISSION_PROVIDER_CHECK_CLASS.isInstance(predicate)) {
            return true;
        }
        String name = predicate.getClass().getName();
        return "net.minecraft.server.permissions.PermissionProviderCheck".equals(name)
                || "net.minecraft.class_12095".equals(name);
    }

    private static OwnerPermissionBridge getOwnerPermissionBridge(Class<?> ppcHint) {
        OwnerPermissionBridge existing = ownerPermissionBridge;
        if (existing != null) return existing;
        if (ownerPermissionBridgeFailed) return null;
        synchronized (Mirror.class) {
            if (ownerPermissionBridge != null) return ownerPermissionBridge;
            if (ownerPermissionBridgeFailed) return null;
            Class<?> ppcClass = ppcHint != null ? ppcHint : PERMISSION_PROVIDER_CHECK_CLASS;
            if (ppcClass == null) {
                return null;
            }
            try {
                ownerPermissionBridge = OwnerPermissionBridge.create(ppcClass);
                return ownerPermissionBridge;
            } catch (Throwable t) {
                ownerPermissionBridgeFailed = true;
                E4allClient.LOGGER.warn("e4all: failed to initialize owner permission bridge for {}", ppcClass.getName(), t);
                return null;
            }
        }
    }

    private static final class OwnerPermissionBridge {
        private final Field checkField;
        private final Constructor<?> ppcConstructor;
        private final Class<?> permCheckClass;
        private final Method checkMethod;
        private final Class<?> permSetClass;
        private final Method hasPermissionMethod;
        private final Object ownerPermissionMarker;

        private OwnerPermissionBridge(
                Field checkField,
                Constructor<?> ppcConstructor,
                Class<?> permCheckClass,
                Method checkMethod,
                Class<?> permSetClass,
                Method hasPermissionMethod,
                Object ownerPermissionMarker) {
            this.checkField = checkField;
            this.ppcConstructor = ppcConstructor;
            this.permCheckClass = permCheckClass;
            this.checkMethod = checkMethod;
            this.permSetClass = permSetClass;
            this.hasPermissionMethod = hasPermissionMethod;
            this.ownerPermissionMarker = ownerPermissionMarker;
        }

        static OwnerPermissionBridge create(Class<?> ppcClass) throws Exception {
            Field checkField = null;
            for (Field f : ppcClass.getDeclaredFields()) {
                if (!java.lang.reflect.Modifier.isStatic(f.getModifiers())) {
                    checkField = f;
                    break;
                }
            }
            if (checkField == null) {
                throw new IllegalStateException("No PermissionCheck field on " + ppcClass.getName());
            }
            checkField.setAccessible(true);
            Class<?> permCheckClass = checkField.getType();
            Method checkMethod = findSingleArgBooleanMethod(permCheckClass);
            if (checkMethod == null) {
                throw new IllegalStateException("No check(PermissionSet) method on " + permCheckClass.getName());
            }
            Class<?> permSetClass = checkMethod.getParameterTypes()[0];
            Method hasPermissionMethod = findSingleArgBooleanMethod(permSetClass);
            if (hasPermissionMethod == null) {
                throw new IllegalStateException("No hasPermission(Permission) method on " + permSetClass.getName());
            }
            Class<?> permissionClass = hasPermissionMethod.getParameterTypes()[0];
            Constructor<?> ppcConstructor = ppcClass.getConstructor(permCheckClass);
            Object marker = Proxy.newProxyInstance(
                    permissionClass.getClassLoader(),
                    new Class<?>[]{permissionClass},
                    (proxy, method, args) -> {
                        if (method.getDeclaringClass() == Object.class) {
                            return handleObjectMethod(proxy, method, args, "e4all:owner_restored_command");
                        }
                        return null;
                    });
            return new OwnerPermissionBridge(
                    checkField,
                    ppcConstructor,
                    permCheckClass,
                    checkMethod,
                    permSetClass,
                    hasPermissionMethod,
                    marker);
        }

        private static Method findSingleArgBooleanMethod(Class<?> iface) {
            for (Method m : iface.getMethods()) {
                if (m.getDeclaringClass() != Object.class
                        && m.getParameterCount() == 1
                        && m.getReturnType() == boolean.class) {
                    return m;
                }
            }
            return null;
        }

        Object wrapProviderCheck(Object originalProvider) throws Exception {
            Object originalCheck = checkField.get(originalProvider);
            if (originalCheck == null) {
                return null;
            }
            Object wrappedCheck = Proxy.newProxyInstance(
                    permCheckClass.getClassLoader(),
                    new Class<?>[]{permCheckClass},
                    (proxy, method, args) -> {
                        if (method.equals(checkMethod) && args != null && args.length == 1) {
                            Object permSet = args[0];
                            if (permSet != null && grantsOwnerMarker(permSet)) {
                                return true;
                            }
                            return invokeUnwrapped(checkMethod, originalCheck, args);
                        }
                        if (method.getDeclaringClass() == Object.class) {
                            return handleObjectMethod(proxy, method, args, "e4all:owner_or(" + originalCheck + ")");
                        }
                        return invokeUnwrapped(method, originalCheck, args);
                    });
            return ppcConstructor.newInstance(wrappedCheck);
        }

        Object wrapPermissionSet(Object originalPermSet) {
            if (originalPermSet == null || !permSetClass.isInstance(originalPermSet)) {
                return originalPermSet;
            }
            if (grantsOwnerMarker(originalPermSet)) {
                return originalPermSet;
            }
            Class<?>[] interfaces = collectPermissionSetInterfaces(originalPermSet.getClass());
            if (interfaces.length == 0) {
                interfaces = new Class<?>[]{permSetClass};
            }
            ClassLoader cl = permSetClass.getClassLoader();
            if (cl == null) {
                cl = originalPermSet.getClass().getClassLoader();
            }
            return Proxy.newProxyInstance(cl, interfaces, (proxy, method, args) -> {
                if (isSameMethod(method, hasPermissionMethod) && args != null && args.length == 1) {
                    if (args[0] == ownerPermissionMarker) {
                        return true;
                    }
                    return invokeUnwrapped(method, originalPermSet, args);
                }
                if (method.getParameterCount() == 1
                        && permSetClass.isAssignableFrom(method.getReturnType())
                        && method.getParameterTypes()[0] == permSetClass) {
                    Object merged = invokeUnwrapped(method, originalPermSet, args);
                    return wrapPermissionSet(merged);
                }
                if (method.getDeclaringClass() == Object.class && "equals".equals(method.getName())
                        && args != null && args.length == 1 && args[0] == proxy) {
                    return true;
                }
                return invokeUnwrapped(method, originalPermSet, args);
            });
        }

        private boolean grantsOwnerMarker(Object permSet) {
            try {
                return Boolean.TRUE.equals(hasPermissionMethod.invoke(permSet, ownerPermissionMarker));
            } catch (Throwable ignored) {
                return false;
            }
        }

        private Class<?>[] collectPermissionSetInterfaces(Class<?> type) {
            Set<Class<?>> collected = new LinkedHashSet<>();
            for (Class<?> cur = type; cur != null; cur = cur.getSuperclass()) {
                collectInterfaces(cur, collected);
            }
            collected.add(permSetClass);
            return collected.toArray(new Class<?>[0]);
        }

        private void collectInterfaces(Class<?> type, Set<Class<?>> out) {
            for (Class<?> iface : type.getInterfaces()) {
                if (permSetClass.isAssignableFrom(iface) && out.add(iface)) {
                    collectInterfaces(iface, out);
                }
            }
        }

        private static boolean isSameMethod(Method a, Method b) {
            if (a.equals(b)) return true;
            return a.getName().equals(b.getName())
                    && a.getReturnType() == b.getReturnType()
                    && java.util.Arrays.equals(a.getParameterTypes(), b.getParameterTypes());
        }

        private static Object invokeUnwrapped(Method method, Object target, Object[] args) throws Throwable {
            try {
                return method.invoke(target, args);
            } catch (InvocationTargetException e) {
                throw e.getCause() != null ? e.getCause() : e;
            }
        }

        private static Object handleObjectMethod(Object proxy, Method method, Object[] args, String text) {
            return switch (method.getName()) {
                case "equals" -> args != null && args.length == 1 && proxy == args[0];
                case "hashCode" -> System.identityHashCode(proxy);
                case "toString" -> text;
                default -> null;
            };
        }
    }

    public static void sendSuccessToSource(CommandSourceStack source, Component message) {
        if (source == null || message == null) return;
        try {
            source.sendSuccess(() -> message, false);
            return;
        } catch (NoSuchMethodError | Exception ignored) {}
        try {
            Method m = findMethod(source.getClass(), new Class<?>[]{Component.class, boolean.class}, "sendSuccess", "method_9226");
            if (m != null) {
                m.invoke(source, message, false);
                return;
            }
        } catch (Throwable ignored) {}
        try {
            source.sendSystemMessage(message);
        } catch (Throwable ignored) {}
    }

    public static void sendFailureToSource(CommandSourceStack source, Component message) {
        if (source == null || message == null) return;
        try {
            source.sendFailure(message);
        } catch (Throwable t) {
            try { source.sendSystemMessage(message); } catch (Throwable ignored) {}
        }
    }

    public static boolean hasPermission(CommandSourceStack source, int level) {
        if (source == null) return false;
        try {
            return source.hasPermission(level);
        } catch (NoSuchMethodError | Exception e) {
            try {
                Method m = source.getClass().getMethod("hasPermissionLevel", int.class);
                return (boolean) m.invoke(source, level);
            } catch (Throwable ignored) {}
            try {
                Method permsMethod = findMethod(source.getClass(), new Class<?>[0], "permissions", "method_75037");
                Object perms = permsMethod != null ? permsMethod.invoke(source) : null;
                if (perms != null) {
                    Class<?> levelSetCls = findClass("net.minecraft.server.permissions.LevelBasedPermissionSet", "net.minecraft.class_12086");
                    if (levelSetCls != null && levelSetCls.isInstance(perms)) {
                        Object permLevel = findMethod(levelSetCls, new Class<?>[0], "level", "method_75009").invoke(perms);
                        int id = (int) findMethod(permLevel.getClass(), new Class<?>[0], "id", "method_75026").invoke(permLevel);
                        return id >= level;
                    }
                    Class<?> permSetCls = findClass("net.minecraft.server.permissions.PermissionSet", "net.minecraft.class_12096");
                    Object allPerms = findField(permSetCls, "ALL_PERMISSIONS", "field_63208").get(null);
                    if (perms == allPerms) {
                        return true;
                    }
                }
            } catch (Throwable ignored) {}
        }
        return false;
    }


    private static boolean isRemotePlayerConnection(ServerPlayer player) {
        if (player == null) return false;
        try {
            Connection conn = E4allClient.resolveConnection(player);
            if (conn != null) {
                java.net.SocketAddress addr = conn.getRemoteAddress();
                if (addr != null && !(addr instanceof io.netty.channel.local.LocalAddress)) {
                    return true;
                }
            }
        } catch (Throwable ignored) {}
        return false;
    }

    public static boolean isSingleplayerOwner(MinecraftServer server, ServerPlayer player) {
        if (server == null || player == null || server.isDedicatedServer()) return false;
        if (isRemotePlayerConnection(player)) return false;
        try {
            Method m = player.getClass().getMethod("isSingleplayerOwner");
            if (m.getParameterCount() == 0 && m.getReturnType() == boolean.class) {
                return (boolean) m.invoke(player);
            }
        } catch (Throwable ignored) {}
        try {
            GameProfile profile = player.getGameProfile();
            if (profile != null && server.isSingleplayerOwner(profile)) return true;
        } catch (Throwable ignored) {}
        return isSingleplayerOwnerObj(server, player);
    }

    public static boolean isSingleplayerOwnerObj(MinecraftServer server, Object maybeProfile) {
        if (server == null || maybeProfile == null || server.isDedicatedServer()) return false;
        if (maybeProfile instanceof ServerPlayer sp && isRemotePlayerConnection(sp)) {
            return false;
        }
        if (isSingleplayerOwnerIdentity(server, maybeProfile)) return true;
        // Legacy heuristic: with only the host online, a login profile is almost certainly theirs.
        // Login gating must NOT use this, or guests bypass the whitelist while the host is alone.
        try {
            if (server.getPlayerList() != null && server.getPlayerList().getPlayerCount() <= 1) return true;
        } catch (Throwable ignored) {}
        return false;
    }

    /**
     * Identity-only host check, safe for login gating: a remote guest is never mistaken for the
     * host just because the host is the only player currently in the world. Handles GameProfile
     * (1.18-26.2) and NameAndId (26.3+) without compile-time coupling to either type.
     */
    public static boolean isStrictSingleplayerOwner(MinecraftServer server, Object maybeProfile) {
        if (server == null || maybeProfile == null || server.isDedicatedServer()) return false;
        if (maybeProfile instanceof ServerPlayer sp && isRemotePlayerConnection(sp)) return false;
        return isSingleplayerOwnerIdentity(server, maybeProfile);
    }

    private static Object getSingleplayerProfile(MinecraftServer server) {
        try {
            Method m = findMethod(server.getClass(), new Class<?>[0], "getSingleplayerProfile", "method_43824");
            if (m != null) return m.invoke(server);
        } catch (Throwable ignored) {}
        return null;
    }

    private static boolean isSingleplayerOwnerIdentity(MinecraftServer server, Object profile) {
        UUID targetId = getProfileId(profile);
        String targetName = getProfileName(profile);

        try {
            Minecraft mc = (Minecraft) getMinecraft();
            if (mc != null && mc.getUser() != null) {
                UUID userId = getProfileId(mc.getUser());
                if (targetId != null && targetId.equals(userId)) return true;
                if (targetName != null && targetName.equalsIgnoreCase(mc.getUser().getName())) return true;
            }
        } catch (Throwable ignored) {}

        // The profile the integrated server was created with (GameProfile on all supported versions).
        try {
            Object singleplayerProfile = getSingleplayerProfile(server);
            UUID ownerId = getProfileId(singleplayerProfile);
            String ownerName = getProfileName(singleplayerProfile);
            if (targetId != null && targetId.equals(ownerId)) return true;
            if (targetName != null && ownerName != null && targetName.equalsIgnoreCase(ownerName)) return true;
        } catch (Throwable ignored) {}

        // MinecraftServer.isSingleplayerOwner(GameProfile) on older versions, (NameAndId) on 26.3+.
        try {
            for (Method m : server.getClass().getMethods()) {
                if (!(m.getName().equals("isSingleplayerOwner") || m.getName().equals("method_19466")) || m.getParameterCount() != 1) continue;
                if (!m.getParameterTypes()[0].isInstance(profile)) continue;
                if (Boolean.TRUE.equals(m.invoke(server, profile))) return true;
            }
        } catch (Throwable ignored) {}

        try {
            Method m = findMethod(server.getClass(), new Class<?>[0], "getSingleplayerName", "method_3811");
            Object res = m != null ? m.invoke(server) : null;
            if (res instanceof String s && !s.isEmpty() && targetName != null && targetName.equalsIgnoreCase(s)) return true;
        } catch (Throwable ignored) {}
        return false;
    }

    public static UUID getProfileId(Object profile) {
        if (profile == null) return null;
        if (profile instanceof UUID uuid) return uuid;
        if (profile instanceof GameProfile gp) {
            try {
                return gp.getId();
            } catch (NoSuchMethodError ignored) {}
        }
        if (profile instanceof net.minecraft.world.entity.Entity entity) {
            return getEntityUuid(entity);
        }
        for (String methodName : new String[]{"getId", "id", "getUUID", "uuid", "getProfileId", "m_20148_", "m_142081_", "m_240411_", "method_5667", "method_44717"}) {
            try {
                Method m = profile.getClass().getMethod(methodName);
                if (m.getParameterCount() != 0 || m.getReturnType() != UUID.class) continue;
                Object res = m.invoke(profile);
                if (res instanceof UUID u) return u;
            } catch (Throwable ignored) {}
        }
        for (String gpMethod : new String[]{"getGameProfile", "m_92548_", "m_36316_", "method_1677", "method_7334"}) {
            try {
                Method m = profile.getClass().getMethod(gpMethod);
                if (m.getParameterCount() != 0) continue;
                Object gp = m.invoke(profile);
                if (gp != null && gp != profile) {
                    UUID id = getProfileId(gp);
                    if (id != null) return id;
                }
            } catch (Throwable ignored) {}
        }
        return null;
    }

    /**
     * Resolves an entity's UUID safely across 1.18.2 (SRG m_142081_) and 1.19+ (SRG m_20148_).
     */
    public static UUID getEntityUuid(net.minecraft.world.entity.Entity entity) {
        if (entity == null) return null;
        try {
            return entity.getUUID();
        } catch (NoSuchMethodError ignored) {
        } catch (Throwable ignored) {}
        for (String methodName : new String[]{"getUUID", "m_20148_", "m_142081_", "method_5667"}) {
            try {
                Method m = entity.getClass().getMethod(methodName);
                if (m.getParameterCount() == 0 && m.getReturnType() == UUID.class) {
                    Object res = m.invoke(entity);
                    if (res instanceof UUID u) return u;
                }
            } catch (Throwable ignored) {}
        }
        for (String gpMethod : new String[]{"getGameProfile", "m_36316_", "method_7334"}) {
            try {
                Method m = entity.getClass().getMethod(gpMethod);
                if (m.getParameterCount() == 0) {
                    Object gp = m.invoke(entity);
                    if (gp instanceof GameProfile profile) {
                        return profile.getId();
                    }
                }
            } catch (Throwable ignored) {}
        }
        return null;
    }

    /**
     * Resolves the local client user's profile UUID safely across 1.18.2 (User.getGameProfile) and 1.19+ (User.getProfileId).
     */
    public static UUID getClientUserUuid() {
        try {
            Minecraft mc = (Minecraft) getMinecraft();
            if (mc == null) return null;
            if (mc.player != null) {
                UUID playerUuid = getEntityUuid(mc.player);
                if (playerUuid != null) return playerUuid;
            }
            Object user = mc.getUser();
            if (user != null) {
                try {
                    UUID id = ((net.minecraft.client.User) user).getProfileId();
                    if (id != null) return id;
                } catch (NoSuchMethodError ignored) {
                } catch (Throwable ignored) {}
                UUID fallback = getProfileId(user);
                if (fallback != null) return fallback;
            }
        } catch (Throwable ignored) {}
        return null;
    }

    public static String getProfileName(Object profile) {
        if (profile == null) return null;
        if (profile instanceof String s) return s;
        if (profile instanceof GameProfile gp) {
            try {
                return gp.getName();
            } catch (NoSuchMethodError ignored) {}
        }
        if (profile instanceof ServerPlayer sp) return sp.getScoreboardName();
        for (String methodName : new String[]{"getName", "name", "getScoreboardName", "method_5820"}) {
            try {
                Method m = profile.getClass().getMethod(methodName);
                if (m.getParameterCount() != 0 || m.getReturnType() != String.class) continue;
                Object res = m.invoke(profile);
                if (res instanceof String s) return s;
            } catch (Throwable ignored) {}
        }
        return null;
    }

    public static MinecraftServer getServer(ServerPlayer player) {
        if (player == null) return null;
        try { return player.getServer(); } catch (Throwable ignored) {}
        try { return player.level().getServer(); } catch (Throwable ignored) {}
        return null;
    }

    public static MinecraftServer getServer(CommandSourceStack source) {
        return source == null ? null : source.getServer();
    }

    public static ServerPlayer getPlayer(CommandSourceStack source) {
        if (source == null) return null;
        try { return source.getPlayerOrException(); } catch (Throwable ignored) {}
        try { return source.getPlayer(); } catch (Throwable ignored) {}
        return null;
    }


    public static void setUsingWhitelist(MinecraftServer server, PlayerList playerList, boolean enabled) {
        if (playerList != null) {
            try { playerList.setUsingWhiteList(enabled); return; } catch (Throwable ignored) {}
        }
        if (server != null && server.getPlayerList() != null) {
            try { server.getPlayerList().setUsingWhiteList(enabled); return; } catch (Throwable ignored) {}
        }
        if (server != null) {
            for (String methodName : new String[]{"setUsingWhitelist", "method_73589", "m_417823_"}) {
                try {
                    Method m = server.getClass().getMethod(methodName, boolean.class);
                    m.invoke(server, enabled);
                    return;
                } catch (Throwable ignored) {}
            }
        }
    }


    public static Object getMinecraft() {
        try { return Minecraft.getInstance(); } catch (Throwable t) { return null; }
    }

    public static void executeOnClient(Runnable task) {
        if (task == null) return;
        Minecraft mc = (Minecraft) getMinecraft();
        if (mc != null) mc.execute(task);
        else task.run();
    }

    public static Connection getClientConnection() {
        try {
            Minecraft mc = (Minecraft) getMinecraft();
            if (mc == null) return null;
            var listener = mc.getConnection();
            if (listener == null) return null;
            try {
                return listener.getConnection();
            } catch (NoSuchMethodError ignored) {
                // ClientPacketListener.getConnection() was added in 1.19.4; read the Connection field on 1.18-1.19.3
                return link.e4all.voice.VoiceControl.getConnectionFromListener(listener);
            }
        } catch (Throwable ignored) {}
        return null;
    }

    public static boolean isInWorld() {
        try {
            Minecraft mc = (Minecraft) getMinecraft();
            return mc != null && mc.player != null;
        } catch (Throwable ignored) {
            return false;
        }
    }

    public static void addMessage(Component message) {
        if (message == null) return;
        executeOnClient(() -> {
            try {
                Minecraft mc = (Minecraft) getMinecraft();
                if (mc == null) return;
                if (tryAddToGuiChat(mc.gui, message)) return;
                if (mc.player != null) {
                    try {
                        mc.player.displayClientMessage(message, false);
                        return;
                    } catch (Throwable ignored) {}
                    try {
                        mc.player.sendSystemMessage(message);
                        return;
                    } catch (Throwable ignored) {}
                    for (String mName : new String[]{"displayClientMessage", "sendSystemMessage"}) {
                        try {
                            Method m = mc.player.getClass().getMethod(mName, Component.class);
                            m.invoke(mc.player, message);
                            return;
                        } catch (Throwable ignored) {}
                    }
                }
                E4allClient.LOGGER.warn("Could not dispatch message to client chat: {}", getString(message));
            } catch (Throwable t) {
                E4allClient.LOGGER.error("Failed to add message to client chat!", t);
            }
        });
    }

    static boolean tryAddToGuiChat(Object gui, Component message) {
        if (gui == null) return false;
        try {
            if (gui instanceof net.minecraft.client.gui.Gui mcGui) {
                var chat = mcGui.getChat();
                if (chat != null) {
                    chat.addMessage(message);
                    return true;
                }
            }
        } catch (Throwable ignored) {}

        Object chat = findChatComponent(gui);
        if (chat == null) return false;
        for (String mName : new String[]{"addMessage", "addClientSystemMessage", "addServerSystemMessage", "m_93055_", "m_240403_", "method_1812"}) {
            try {
                Method m = chat.getClass().getMethod(mName, Component.class);
                m.invoke(chat, message);
                return true;
            } catch (Throwable ignored) {}
        }
        for (Method m : chat.getClass().getMethods()) {
            if (m.getParameterCount() == 1 && Component.class.isAssignableFrom(m.getParameterTypes()[0])) {
                try {
                    m.invoke(chat, message);
                    return true;
                } catch (Throwable ignored) {}
            }
        }
        return false;
    }

    private static Object findChatComponent(Object gui) {
        for (String mName : new String[]{"getChat", "m_93088_", "method_1743"}) {
            try {
                Object chat = gui.getClass().getMethod(mName).invoke(gui);
                if (chat != null) return chat;
            } catch (Throwable ignored) {}
        }
        for (String fName : new String[]{"chat", "f_93005_", "field_2014", "hud"}) {
            try {
                Field f = gui.getClass().getDeclaredField(fName);
                f.setAccessible(true);
                Object obj = f.get(gui);
                if (obj == null) continue;
                if (obj.getClass().getSimpleName().contains("Chat")) return obj;
                for (String mName : new String[]{"getChat", "m_93088_", "method_1743"}) {
                    try {
                        Object chat = obj.getClass().getMethod(mName).invoke(obj);
                        if (chat != null) return chat;
                    } catch (Throwable ignored) {}
                }
                for (Method m : obj.getClass().getMethods()) {
                    if (m.getParameterCount() == 0 && m.getReturnType().getSimpleName().contains("ChatComponent")) {
                        try {
                            Object chat = m.invoke(obj);
                            if (chat != null) return chat;
                        } catch (Throwable ignored) {}
                    }
                }
            } catch (Throwable ignored) {}
        }
        return null;
    }

    public static boolean isSingleplayerOwnerName(MinecraftServer server, String username) {
        if (server == null || username == null || username.isEmpty() || server.isDedicatedServer()) return false;
        try {
            Minecraft mc = (Minecraft) getMinecraft();
            if (mc != null && mc.getUser() != null && username.equalsIgnoreCase(mc.getUser().getName())) {
                return true;
            }
        } catch (Throwable ignored) {}
        try {
            Object sp = getSingleplayerProfile(server);
            String ownerName = getProfileName(sp);
            if (ownerName != null && username.equalsIgnoreCase(ownerName)) return true;
        } catch (Throwable ignored) {}
        try {
            Method m = findMethod(server.getClass(), new Class<?>[0], "getSingleplayerName", "method_3811");
            Object res = m != null ? m.invoke(server) : null;
            if (res instanceof String s && !s.isEmpty() && username.equalsIgnoreCase(s)) return true;
        } catch (Throwable ignored) {}
        return false;
    }

    public static boolean isSingleplayerOwnerUuid(MinecraftServer server, UUID uuid) {
        if (server == null || uuid == null || server.isDedicatedServer()) return false;
        try {
            Minecraft mc = (Minecraft) getMinecraft();
            if (mc != null && mc.getUser() != null && uuid.equals(getProfileId(mc.getUser()))) {
                return true;
            }
        } catch (Throwable ignored) {}
        try {
            Object sp = getSingleplayerProfile(server);
            if (uuid.equals(getProfileId(sp))) return true;
        } catch (Throwable ignored) {}
        return false;
    }

    public static String getHelloPacketUsername(Object packet) {
        if (packet == null) return null;
        for (String methodName : new String[]{"name", "m_238040_", "method_12644"}) {
            try {
                Method m = packet.getClass().getMethod(methodName);
                if (m.getParameterCount() == 0 && m.getReturnType() == String.class) {
                    Object res = m.invoke(packet);
                    if (res instanceof String s) return s;
                }
            } catch (Throwable ignored) {}
        }
        for (String methodName : new String[]{"getGameProfile", "m_134793_", "method_12645"}) {
            try {
                Method m = packet.getClass().getMethod(methodName);
                if (m.getParameterCount() == 0) {
                    String name = getProfileName(m.invoke(packet));
                    if (name != null) return name;
                }
            } catch (Throwable ignored) {}
        }
        for (Field f : packet.getClass().getDeclaredFields()) {
            try {
                f.setAccessible(true);
                Object v = f.get(packet);
                if (v instanceof String s) return s;
                String name = getProfileName(v);
                if (name != null) return name;
            } catch (Throwable ignored) {}
        }
        return null;
    }

    private static Field findLoginStateField(Class<?> listenerClass) {
        Class<?> cur = listenerClass;
        while (cur != null && cur != Object.class) {
            for (Field f : cur.getDeclaredFields()) {
                if (f.getType().isEnum()) {
                    f.setAccessible(true);
                    return f;
                }
            }
            cur = cur.getSuperclass();
        }
        return null;
    }

    private static Field findLoginGameProfileField(Class<?> listenerClass) {
        Class<?> cur = listenerClass;
        while (cur != null && cur != Object.class) {
            for (Field f : cur.getDeclaredFields()) {
                if (f.getType() == GameProfile.class) {
                    f.setAccessible(true);
                    return f;
                }
            }
            cur = cur.getSuperclass();
        }
        return null;
    }

    public static String getLoginStateName(Object loginListener) {
        if (loginListener == null) return null;
        try {
            Field f = findLoginStateField(loginListener.getClass());
            if (f != null) {
                Object val = f.get(loginListener);
                if (val instanceof Enum<?> e) return e.name();
            }
        } catch (Throwable ignored) {}
        return null;
    }

    public static boolean setLoginStateByName(Object loginListener, String stateName) {
        if (loginListener == null || stateName == null) return false;
        try {
            Field f = findLoginStateField(loginListener.getClass());
            if (f == null) return false;
            Object[] constants = f.getType().getEnumConstants();
            if (constants == null) return false;
            for (Object c : constants) {
                if (c instanceof Enum<?> e && stateName.equals(e.name())) {
                    f.set(loginListener, c);
                    return true;
                }
            }
        } catch (Throwable t) {
            E4allClient.LOGGER.warn("e4all: failed to update login state to {}", stateName, t);
        }
        return false;
    }

    /**
     * Handles async UUID Fixer resolution on 1.18 - 1.20.1 where handleHello sets
     * State.READY_TO_ACCEPT instead of calling startClientVerification.
     */
    public static void resolveLegacyModernLoginTail(
            Object loginListener,
            MinecraftServer server,
            Connection connection,
            Consumer<Component> disconnectFn) {
        if (loginListener == null || server == null || connection == null) return;
        if (!Config.INSTANCE.offlineMode.value()
                || !Config.INSTANCE.uuidFixer.value()
                || connection.isMemoryConnection()) {
            return;
        }
        if (!"READY_TO_ACCEPT".equals(getLoginStateName(loginListener))) {
            return;
        }
        try {
            Field gpField = findLoginGameProfileField(loginListener.getClass());
            if (gpField == null) return;
            Object currentProfile = gpField.get(loginListener);
            if (!(currentProfile instanceof GameProfile) || getProfileId(currentProfile) != null) {
                return;
            }
            String username = getProfileName(currentProfile);
            if (username == null || username.isEmpty()) return;

            UUID cached = UuidFixer.getCachedSync(username);
            if (cached != null) {
                if (isSingleplayerOwnerUuid(server, cached)) {
                    disconnectFn.accept(translatable("text.e4all_minecraft.error.hostImpersonation"));
                    return;
                }
                gpField.set(loginListener, new GameProfile(cached, username));
                return;
            }

            if (!setLoginStateByName(loginListener, "AUTHENTICATING")) {
                return;
            }
            UuidFixer.resolveAsync(username).whenComplete((uuid, err) -> {
                UUID resolved = uuid != null ? uuid : UuidFixer.offlineUuid(username);
                server.execute(() -> {
                    if (!connection.isConnected()) return;
                    if (isSingleplayerOwnerUuid(server, resolved)) {
                        disconnectFn.accept(translatable("text.e4all_minecraft.error.hostImpersonation"));
                        return;
                    }
                    try {
                        gpField.set(loginListener, new GameProfile(resolved, username));
                    } catch (Throwable t) {
                        E4allClient.LOGGER.warn("e4all: failed to set resolved login profile for {}", username, t);
                    }
                    setLoginStateByName(loginListener, "READY_TO_ACCEPT");
                });
            });
        } catch (Throwable t) {
            E4allClient.LOGGER.warn("e4all: failed legacy-modern UUID Fixer login tail", t);
        }
    }

}
