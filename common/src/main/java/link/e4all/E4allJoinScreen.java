package link.e4all;

import link.e4all.dialtone.DialtoneAmbientSession;
import link.e4all.p2p.BackendClients;
import link.e4all.p2p.ConnectionCode;
import link.e4all.p2p.HolePunchCoordinator;
import link.e4mc.iroh.Endpoint;
import net.minecraft.ChatFormatting;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.components.EditBox;
import net.minecraft.client.gui.components.StringWidget;
import net.minecraft.client.gui.screens.ConnectScreen;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.multiplayer.ServerData;
import net.minecraft.client.multiplayer.resolver.ServerAddress;
import net.minecraft.network.chat.Component;

import java.lang.reflect.Method;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicBoolean;

public class E4allJoinScreen extends Screen {
    private static final String[] SPINNER = {"|", "/", "-", "\\"};
    private static final String DEFAULT_STATUS = "Enter a code from your friend to join.";

    private final Screen parent;
    private EditBox shortCodeInput;
    private EditBox longCodeInput;
    private Button joinButton;
    private Button pasteShortButton;
    private Button pasteLongButton;
    private StringWidget statusWidget;
    private volatile String statusMessage = DEFAULT_STATUS;
    private volatile int statusColor = 0xCCCCCC;
    private volatile boolean isBusy = false;
    private volatile boolean connectLaunched = false;
    private final AtomicBoolean closed = new AtomicBoolean(false);
    private long tickCount = 0L;

    public E4allJoinScreen(Screen parent) {
        super(Mirror.literal("e4all Join"));
        this.parent = parent;
    }

    @Override
    protected void init() {
        int centerX = this.width / 2;
        int boxWidth = Math.min(280, this.width - 108);
        int pasteWidth = 64;
        int rowLeft = centerX - (boxWidth + 6 + pasteWidth) / 2;
        int shortY = Math.max(62, this.height / 2 - 42);
        int longY = shortY + 42;
        int fullRowWidth = boxWidth + 6 + pasteWidth;

        // use StringWidget so we don't depend on GuiGraphics
        this.addRenderableWidget(new StringWidget(0, Math.max(20, shortY - 34), this.width, 10, this.title, this.font));

        this.addRenderableWidget(new StringWidget(rowLeft, shortY - 12, fullRowWidth, 10,
                styled("Invite Code:", ChatFormatting.WHITE), this.font));
        this.shortCodeInput = new EditBox(this.font, rowLeft, shortY, boxWidth, 20,
                Mirror.literal("Invite Code"));
        this.shortCodeInput.setMaxLength(16);
        this.shortCodeInput.setHint(Mirror.literal("XXXX-XXXX"));
        this.addRenderableWidget(this.shortCodeInput);

        this.pasteShortButton = Button.builder(Mirror.literal("Paste"), b -> pasteInto(this.shortCodeInput, true))
                .bounds(rowLeft + boxWidth + 6, shortY, pasteWidth, 20).build();
        this.addRenderableWidget(this.pasteShortButton);

        this.addRenderableWidget(new StringWidget(rowLeft, longY - 12, fullRowWidth, 10,
                styled("Full Code (optional):", ChatFormatting.WHITE), this.font));
        this.longCodeInput = new EditBox(this.font, rowLeft, longY, boxWidth, 20,
                Mirror.literal("Full Code"));
        this.longCodeInput.setMaxLength(8192);
        this.longCodeInput.setHint(Mirror.literal("v1_..."));
        this.addRenderableWidget(this.longCodeInput);

        this.pasteLongButton = Button.builder(Mirror.literal("Paste"), b -> pasteInto(this.longCodeInput, false))
                .bounds(rowLeft + boxWidth + 6, longY, pasteWidth, 20).build();
        this.addRenderableWidget(this.pasteLongButton);

        int btnY = longY + 34;
        int halfBtn = Math.min(130, fullRowWidth / 2);
        this.joinButton = Button.builder(Mirror.literal("Join"), b -> startJoin())
                .bounds(centerX - halfBtn - 4, btnY, halfBtn, 20).build();
        this.addRenderableWidget(this.joinButton);

        Button backButton = Button.builder(Mirror.literal("Back"), b -> onClose())
                .bounds(centerX + 4, btnY, halfBtn, 20).build();
        this.addRenderableWidget(backButton);

        if (this.connectLaunched) {
            this.connectLaunched = false;
            this.isBusy = false;
            this.statusMessage = DEFAULT_STATUS;
            this.statusColor = 0xCCCCCC;
        }

        this.statusWidget = new StringWidget(0, longY + 66, this.width, 10, statusComponent(), this.font);
        this.addRenderableWidget(this.statusWidget);

        this.setInitialFocus(this.shortCodeInput);
    }

    private void pasteInto(EditBox target, boolean isShortField) {
        String clip = Minecraft.getInstance().keyboardHandler.getClipboard();
        if (clip == null || clip.isBlank()) {
            setStatus("Clipboard is empty.", 0xFFAA00);
            return;
        }
        String trimmed = clip.trim();
        target.setValue(trimmed);
        if (isShortField && this.longCodeInput != null) {
            this.longCodeInput.setValue("");
        } else if (!isShortField && this.shortCodeInput != null) {
            this.shortCodeInput.setValue("");
        }
        setStatus("Pasted from clipboard.", 0x55FF55);
    }

    private void startJoin() {
        if (isBusy) {
            return;
        }
        String shortRaw = this.shortCodeInput != null ? this.shortCodeInput.getValue().trim() : "";
        String longRaw = this.longCodeInput != null ? this.longCodeInput.getValue().trim() : "";

        if (!longRaw.isEmpty()) {
            ConnectionCode.Parsed parsed = ConnectionCode.parse(longRaw);
            if (parsed.kind() != ConnectionCode.Kind.LONG_DIRECT) {
                setStatus(parsed.errorMessage() != null ? parsed.errorMessage() : "That code doesn't look right.", 0xFF5555);
                return;
            }
            if (parsed.errorMessage() != null) {
                setStatus(parsed.errorMessage(), 0xFF5555);
                return;
            }
            setBusy(true);
            setStatus("Connecting...", 0x55FFFF);
            launchConnect("v1_" + parsed.irohTicket());
            return;
        }

        if (shortRaw.isEmpty()) {
            setStatus("Please enter a code first.", 0xFFAA00);
            return;
        }

        // handle pasting a full v1_ code into the short code box
        ConnectionCode.Parsed parsed = ConnectionCode.parse(shortRaw);
        if (parsed.kind() == ConnectionCode.Kind.LONG_DIRECT) {
            if (parsed.errorMessage() != null) {
                setStatus(parsed.errorMessage(), 0xFF5555);
                return;
            }
            setBusy(true);
            setStatus("Connecting...", 0x55FFFF);
            launchConnect("v1_" + parsed.irohTicket());
            return;
        }

        if (parsed.kind() == ConnectionCode.Kind.INVALID) {
            setStatus(parsed.errorMessage() != null ? parsed.errorMessage() : "That code doesn't look right.", 0xFF5555);
            return;
        }

        String shortCode = parsed.shortCode();
        String inviteUrl = "";
        String signalingUrl = "";
        String stunRaw = "";
        int timeoutMs = 5000;
        int maxRetries = 2;
        try {
            inviteUrl = Config.INSTANCE.inviteCodeServiceUrl.value();
            signalingUrl = Config.INSTANCE.signalingServiceUrl.value();
            stunRaw = Config.INSTANCE.stunServers.value();
            timeoutMs = Config.INSTANCE.backendRequestTimeoutMs.value();
            maxRetries = Config.INSTANCE.backendMaxRetries.value();
        } catch (Throwable ignored) {}

        if (inviteUrl == null || inviteUrl.isBlank()) {
            setStatus("Short codes aren't available. Ask for the full code.", 0xFF5555);
            return;
        }

        setBusy(true);
        setStatus("Looking up code " + shortCode + "...", 0x55FFFF);
        final String fInviteUrl = inviteUrl;
        final String fSignalingUrl = signalingUrl;
        final String[] fStunServers = HolePunchCoordinator.toStunServerStrings(stunRaw);
        final int fTimeout = timeoutMs;
        final int fRetries = maxRetries;

        CompletableFuture.runAsync(() -> {
            try {
                BackendClients.InviteCodeClient inviteClient = new BackendClients.InviteCodeClient(fInviteUrl, fTimeout, fRetries);
                BackendClients.ResolvedInvite resolvedInvite = inviteClient.resolveInviteRecord(shortCode);
                ConnectionCode.Parsed resolved = ConnectionCode.parse(resolvedInvite.invite());
                if (resolved.kind() != ConnectionCode.Kind.LONG_DIRECT || resolved.irohTicket() == null) {
                    throw new IllegalStateException("Couldn't read that invite code.");
                }

                if (resolvedInvite.sessionId() != null && fSignalingUrl != null && !fSignalingUrl.isBlank()) {
                    try {
                        setStatus("Connecting to host...", 0x55FFFF);
                        Endpoint endpoint = null;
                        try {
                            endpoint = DialtoneAmbientSession.INSTANCE.getOrStart();
                        } catch (Throwable epErr) {
                            E4allClient.LOGGER.debug("e4all: could not pre-start Dialtone endpoint for hole punching: {}", epErr.getMessage());
                        }
                        BackendClients.SignalingClient sigClient = new BackendClients.SignalingClient(fSignalingUrl, fTimeout, fRetries);
                        HolePunchCoordinator.prepareGuestJoin(sigClient, resolvedInvite.sessionId(), resolved.irohTicket(), endpoint, fStunServers);
                    } catch (Throwable sigErr) {
                        E4allClient.LOGGER.warn("e4all: P2P-Signaling unavailable ({}); continuing with resolved direct ticket.",
                                sigErr.getMessage());
                    }
                }

                if (closed.get()) return;
                final String targetTicket = resolved.irohTicket();
                Minecraft.getInstance().execute(() -> {
                    if (closed.get()) return;
                    setStatus("Found! Connecting...", 0x55FF55);
                    launchConnect("v1_" + targetTicket);
                });
            } catch (Throwable t) {
                if (closed.get()) return;
                String msg = t.getMessage() != null ? t.getMessage() : t.getClass().getSimpleName();
                Minecraft.getInstance().execute(() -> {
                    setBusy(false);
                    setStatus("Couldn't join: " + msg, 0xFF5555);
                });
            }
        });
    }

    private void launchConnect(String connectHost) {
        try {
            String host = connectHost.endsWith(".e4all") ? connectHost : connectHost + ".e4all";
            ConnectionCode.Parsed parsed = ConnectionCode.parse(host);
            String ticket = (parsed.kind() == ConnectionCode.Kind.LONG_DIRECT
                    && parsed.irohTicket() != null && !parsed.irohTicket().isBlank())
                    ? parsed.irohTicket()
                    : null;
            // short placeholder host so IDN.toASCII doesn't choke on long tickets
            ServerAddress address = ServerAddress.parseString(ticket != null ? "e4all.local" : host);
            if (ticket != null) {
                ((TicketSmuggler) (Object) address).e4mc$setSmuggledTicket(ticket);
            }
            ServerData data = createServerData("e4all Join", host);
            this.connectLaunched = true;
            setBusy(false);
            setStatus(DEFAULT_STATUS, 0xCCCCCC);
            invokeStartConnecting(this, Minecraft.getInstance(), address, data);
        } catch (Throwable t) {
            this.connectLaunched = false;
            setBusy(false);
            setStatus("Couldn't connect: " + t.getMessage(), 0xFF5555);
        }
    }

    private static ServerData createServerData(String name, String host) throws Exception {
        Class<?> typeClass = findClass("net.minecraft.client.multiplayer.ServerData$Type", "net.minecraft.class_642$class_8678");
        if (typeClass != null) {
            @SuppressWarnings({"unchecked", "rawtypes"})
            Object otherType = Enum.valueOf((Class<Enum>) typeClass, "OTHER");
            return ServerData.class.getConstructor(String.class, String.class, typeClass)
                    .newInstance(name, host, otherType);
        }
        return ServerData.class.getConstructor(String.class, String.class, boolean.class)
                .newInstance(name, host, false);
    }

    // Fabric runs on intermediary names and Loom doesn't remap reflection strings,
    // so each lookup lists the Mojang name and the intermediary one
    private static Class<?> findClass(String... names) {
        for (String name : names) {
            try {
                return Class.forName(name);
            } catch (ClassNotFoundException ignored) {
            }
        }
        return null;
    }

    private static Method findStartConnecting(Class<?>... params) {
        for (String name : new String[]{"startConnecting", "method_36877"}) {
            try {
                return ConnectScreen.class.getMethod(name, params);
            } catch (NoSuchMethodException ignored) {
            }
        }
        return null;
    }

    private static void invokeStartConnecting(Screen parent, Minecraft mc, ServerAddress address, ServerData data) throws Exception {
        // 1.20.5+ (TransferState argument)
        Class<?> transferStateCls = findClass("net.minecraft.client.multiplayer.TransferState", "net.minecraft.class_9112");
        if (transferStateCls != null) {
            Method m = findStartConnecting(Screen.class, Minecraft.class, ServerAddress.class, ServerData.class, boolean.class, transferStateCls);
            if (m != null) {
                m.invoke(null, parent, mc, address, data, false, null);
                return;
            }
        }
        // 1.20 - 1.20.4
        try {
            ConnectScreen.startConnecting(parent, mc, address, data, false);
            return;
        } catch (NoSuchMethodError ignored) {
        }
        // older MC
        Method m = findStartConnecting(Screen.class, Minecraft.class, ServerAddress.class, ServerData.class);
        if (m == null) {
            throw new NoSuchMethodException("ConnectScreen.startConnecting");
        }
        m.invoke(null, parent, mc, address, data);
    }

    private void setBusy(boolean busy) {
        this.isBusy = busy;
        if (this.joinButton != null) this.joinButton.active = !busy;
        if (this.pasteShortButton != null) this.pasteShortButton.active = !busy;
        if (this.pasteLongButton != null) this.pasteLongButton.active = !busy;
        updateStatusWidget();
    }

    private void setStatus(String message, int color) {
        this.statusMessage = message;
        this.statusColor = color;
        updateStatusWidget();
    }

    private void updateStatusWidget() {
        if (this.statusWidget != null) {
            this.statusWidget.setMessage(statusComponent());
        }
    }

    private Component statusComponent() {
        String displayStatus = statusMessage;
        if (isBusy) {
            displayStatus = SPINNER[(int) ((tickCount / 4) % SPINNER.length)] + " " + displayStatus;
        }
        return styled(displayStatus, formattingForColor(statusColor));
    }

    private static Component styled(String text, ChatFormatting color) {
        return Mirror.style(Mirror.literal(text), color, null, null, null);
    }

    private static ChatFormatting formattingForColor(int color) {
        return switch (color) {
            case 0x55FF55 -> ChatFormatting.GREEN;
            case 0xFF5555 -> ChatFormatting.RED;
            case 0xFFAA00 -> ChatFormatting.GOLD;
            case 0x55FFFF -> ChatFormatting.AQUA;
            default -> ChatFormatting.GRAY;
        };
    }

    @Override
    public void tick() {
        super.tick();
        this.tickCount++;
        if (isBusy) {
            updateStatusWidget();
        }
    }

    @Override
    public void onClose() {
        this.closed.set(true);
        ScreenWidgetHelper.setScreen(this.parent);
    }
}
