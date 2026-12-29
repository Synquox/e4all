package link.e4all;

import link.e4all.p2p.BackendClients;
import link.e4all.p2p.ConnectionCode;
import link.e4all.p2p.ConnectionDiagnostics;
import link.e4all.p2p.GuestJoinAttempt;
import link.e4all.p2p.JoinState;
import link.e4all.p2p.JoinStateMachine;
import link.e4all.servers.GuestServerStore;
import link.e4all.servers.ServerPasswordScreen;
import net.minecraft.ChatFormatting;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.components.EditBox;
import net.minecraft.client.gui.components.StringWidget;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.network.chat.Component;

import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicBoolean;

public class E4allJoinScreen extends Screen implements E4allBackgroundScreen {
    public enum Mode {
        ADD_SERVER,
        DIRECT_CONNECT
    }

    private static final String[] SPINNER = {"|", "/", "-", "\\"};

    private final Screen parent;
    private final Mode mode;
    private EditBox nameInput;
    private EditBox codeInput;
    private Button actionButton;
    private StringWidget statusWidget;
    private volatile String statusMessage;
    private volatile int statusColor = 0xCCCCCC;
    private volatile boolean isBusy = false;
    private final AtomicBoolean closed = new AtomicBoolean(false);
    private GuestJoinController joinController;
    private long tickCount = 0L;

    public E4allJoinScreen(Screen parent) {
        this(parent, Mode.ADD_SERVER);
    }

    public E4allJoinScreen(Screen parent, Mode mode) {
        super(Mirror.translatable(mode == Mode.ADD_SERVER
                ? "text.e4all_minecraft.servers.join.title.add"
                : "text.e4all_minecraft.servers.join.title.direct"));
        this.parent = parent;
        this.mode = mode == null ? Mode.ADD_SERVER : mode;
        this.statusMessage = Mirror.translatedString(this.mode == Mode.ADD_SERVER
                ? "text.e4all_minecraft.servers.join.status.addHint"
                : "text.e4all_minecraft.servers.join.status.directHint");
    }

    @Override
    protected void init() {
        this.closed.set(false);
        int centerX = this.width / 2;
        int boxWidth = Math.min(280, this.width - 60);
        int left = centerX - boxWidth / 2;
        int y = Math.max(46, this.height / 2 - 60);

        this.addCenteredText(Math.max(14, y - 34), this.title);

        if (this.mode == Mode.ADD_SERVER) {
            this.nameInput = new EditBox(this.font, left, y, boxWidth, 20,
                    Mirror.translatable("text.e4all_minecraft.servers.join.field.name"));
            this.nameInput.setMaxLength(GuestServerStore.MAX_NAME_LENGTH);
            this.nameInput.setHint(Mirror.translatable("text.e4all_minecraft.servers.join.field.nameHint"));
            this.addRenderableWidget(this.nameInput);

            y += 36;
        }

        this.codeInput = new EditBox(this.font, left, y, boxWidth, 20,
                Mirror.translatable("text.e4all_minecraft.servers.join.field.code"));
        this.codeInput.setMaxLength(8192);
        this.codeInput.setHint(Mirror.translatable(this.mode == Mode.ADD_SERVER
                ? "text.e4all_minecraft.servers.join.field.codeHintAdd"
                : "text.e4all_minecraft.servers.join.field.codeHintDirect"));
        this.addRenderableWidget(this.codeInput);

        y += 32;
        int half = Math.min(130, boxWidth / 2);
        this.actionButton = Button.builder(Mirror.translatable(this.mode == Mode.ADD_SERVER
                        ? "text.e4all_minecraft.servers.join.button.add"
                        : "text.e4all_minecraft.servers.join.button.connect"),
                b -> startAction()).bounds(centerX - half - 4, y, half, 20).build();
        this.addRenderableWidget(this.actionButton);
        Button backButton = Button.builder(Mirror.translatable("text.e4all_minecraft.common.back"), b -> onClose())
                .bounds(centerX + 4, y, half, 20).build();
        this.addRenderableWidget(backButton);

        Component sc = statusComponent();
        int sw = Math.min(this.font.width(sc), this.width);
        this.statusWidget = new StringWidget(Math.max(0, (this.width - sw) / 2), y + 30, sw, 10, sc, this.font);
        this.addRenderableWidget(this.statusWidget);

        this.setInitialFocus(this.codeInput);
    }

    private void addCenteredText(int y, Component text) {
        int w = Math.min(this.font.width(text), this.width);
        int x = Math.max(0, (this.width - w) / 2);
        this.addRenderableWidget(new StringWidget(x, y, w, 10, text, this.font));
    }

    private void startAction() {
        if (isBusy) return;
        String codeRaw = this.codeInput != null ? this.codeInput.getValue().trim() : "";
        String nameRaw = this.nameInput != null ? this.nameInput.getValue().trim() : "";
        if (codeRaw.isEmpty()) {
            setStatus(Mirror.translatedString("text.e4all_minecraft.servers.join.error.pasteCode"), 0xFFAA00);
            return;
        }
        ConnectionCode.Parsed parsed = ConnectionCode.parse(codeRaw);
        if (parsed.kind() == ConnectionCode.Kind.LONG_DIRECT) {
            if (parsed.errorMessage() != null) {
                setStatus(parsed.errorMessage(), 0xFF5555);
                return;
            }
            if (parsed.irohTicket() == null || parsed.irohTicket().isBlank()) {
                setStatus(Mirror.translatedString("text.e4all_minecraft.servers.join.error.invalidDirect"), 0xFF5555);
                return;
            }
            handleLongCode(nameRaw, codeRaw, parsed);
            return;
        }
        if (parsed.kind() == ConnectionCode.Kind.SHORT_INVITE) {
            resolveShortCode(nameRaw, parsed.shortCode());
            return;
        }
        setStatus(parsed.errorMessage() != null ? parsed.errorMessage()
                : Mirror.translatedString("text.e4all_minecraft.servers.join.error.looksWrong"), 0xFF5555);
    }

    private void handleLongCode(String localName, String rawCode, ConnectionCode.Parsed parsed) {
        String ticket = parsed.irohTicket();
        if (!parsed.candidates().isEmpty()) {
            link.e4all.p2p.ConnectionDiagnostics.recordHostCandidates(ticket, parsed.candidates());
        }
        GuestServerStore.Entry entry = GuestServerStore.add(localName, rawCode);
        String displayName = entry.displayName();
        entry.passwordRequired = parsed.passwordRequired();
        entry.lastStatus = "direct";
        entry.lastError = null;
        entry.lastCheckedAtMs = System.currentTimeMillis();
        GuestServerStore.update(entry);

        if (this.mode == Mode.ADD_SERVER) {
            ScreenWidgetHelper.setScreen(this.parent);
            return;
        }
        if (parsed.passwordRequired()) {
            ScreenWidgetHelper.setScreen(new ServerPasswordScreen(
                    this.parent, ticket, parsed.sessionId(), displayName, entry.displayCode(),
                    entry.motd, entry.lastStatus));
            return;
        }
        startConnect(ticket, displayName, parsed.sessionId());
    }

    private void startConnect(String ticket, String displayName, String sessionId) {
        setBusy(true);
        setStatus(Mirror.translatedString("text.e4all_minecraft.servers.join.status.directConnecting"), 0x55FFFF);
        GuestJoinController controller = new GuestJoinController(
                this.parent,
                ticket,
                displayName,
                null,
                sessionId,
                new GuestJoinController.Callbacks() {
                    @Override
                    public void onState(JoinState state) {
                        if (closed.get()) return;
                        switch (state) {
                            case DIRECT_CONNECTING -> setStatus(Mirror.translatedString(
                                    "text.e4all_minecraft.servers.join.status.directConnecting"), 0x55FFFF);
                            case SIGNALING_PREPARING -> setStatus(Mirror.translatedString(
                                    "text.e4all_minecraft.servers.join.status.signalingPreparing"), 0x55FFFF);
                            case CONNECTING -> setStatus(Mirror.translatedString(
                                    "text.e4all_minecraft.servers.join.status.coordinatedConnecting"), 0x55FFFF);
                            case CONNECTED -> setStatus(Mirror.translatedString(
                                    "text.e4all_minecraft.servers.join.status.connected"), 0x55FF55);
                            default -> {
                            }
                        }
                    }

                    @Override
                    public void onOutcome(GuestJoinAttempt.JoinOutcome outcome) {
                        if (closed.get()) return;
                        if (outcome.state() == JoinState.CANCELLED) {
                            setBusy(false);
                            setStatus(Mirror.translatedString(
                                    "text.e4all_minecraft.servers.join.status.cancelled"), 0xFFAA00);
                        } else if (!outcome.success()) {
                            setBusy(false);
                            setStatus(joinFailureMessage(outcome.failure()), 0xFF5555);
                        }
                    }
                },
                r -> Minecraft.getInstance().execute(r));
        this.joinController = controller;
        controller.start();
    }

    private static String joinFailureMessage(JoinStateMachine.FailureKind failure) {
        if (failure == JoinStateMachine.FailureKind.START_FAILURE) {
            return Mirror.translatedString("text.e4all_minecraft.servers.join.error.couldNotStartRetry");
        }
        if (failure == JoinStateMachine.FailureKind.INCOMPATIBLE) {
            return Mirror.translatedString("text.e4all_minecraft.servers.join.error.incompatible");
        }
        return Mirror.translatedString("text.e4all_minecraft.servers.join.error.connectFailed");
    }

    private void resolveShortCode(String localName, String shortCode) {
        String inviteUrl;
        try {
            inviteUrl = Config.INSTANCE.inviteCodeServiceUrl.value();
        } catch (Throwable t) {
            inviteUrl = "";
        }
        if (inviteUrl == null || inviteUrl.isBlank()) {
            setStatus(Mirror.translatedString("text.e4all_minecraft.servers.join.error.shortUnavailable"), 0xFF5555);
            return;
        }
        int timeoutMs = 5000;
        int maxRetries = 2;
        try {
            timeoutMs = Config.INSTANCE.backendRequestTimeoutMs.value();
            maxRetries = Config.INSTANCE.backendMaxRetries.value();
        } catch (Throwable ignored) {}
        final String url = inviteUrl;
        final int timeout = timeoutMs;
        final int retries = maxRetries;
        setBusy(true);
        setStatus(Mirror.translatedString("text.e4all_minecraft.servers.join.status.lookingUp", shortCode), 0x55FFFF);
        CompletableFuture.runAsync(() -> {
            try {
                BackendClients.InviteCodeClient client = new BackendClients.InviteCodeClient(url, timeout, retries);
                BackendClients.ResolvedInvite resolvedInvite = client.resolveInviteRecord(shortCode);
                GuestServerStore.Entry entry = GuestServerStore.add(localName, shortCode);
                entry.shortCode = true;
                entry.code = shortCode;
                applyResolvedMetadata(client, entry, resolvedInvite, shortCode);
                GuestServerStore.update(entry);

                if (!resolvedInvite.usable()) {
                    if (closed.get()) return;
                    if (mode == Mode.ADD_SERVER) {
                        Minecraft.getInstance().execute(() -> ScreenWidgetHelper.setScreen(parent));
                    } else {
                        String msg = resolvedInvite.offline()
                                ? Mirror.translatedString("text.e4all_minecraft.servers.join.status.reservedOffline")
                                : Mirror.translatedString("text.e4all_minecraft.servers.join.status.notActive");
                        Minecraft.getInstance().execute(() -> {
                            if (closed.get()) return;
                            setBusy(false);
                            setStatus(msg, 0xFFAA00);
                        });
                    }
                    return;
                }
                ConnectionCode.Parsed resolved = ConnectionCode.parse(resolvedInvite.invite());
                if (resolved.kind() != ConnectionCode.Kind.LONG_DIRECT || resolved.irohTicket() == null) {
                    throw new IllegalStateException(
                            Mirror.translatedString("text.e4all_minecraft.servers.join.error.resolveFailed"));
                }
                if (closed.get()) return;

                if (mode == Mode.ADD_SERVER) {
                    Minecraft.getInstance().execute(() -> ScreenWidgetHelper.setScreen(parent));
                    return;
                }
                String ticket = resolved.irohTicket();
                if (!resolved.candidates().isEmpty()) {
                    ConnectionDiagnostics.recordHostCandidates(ticket, resolved.candidates());
                }
                boolean needsPassword = resolvedInvite.metadata().passwordRequired() || resolved.passwordRequired();
                String rawSessionId = resolvedInvite.sessionId();
                String sessionId = (rawSessionId == null || rawSessionId.isBlank())
                        ? resolved.sessionId() : rawSessionId;
                String displayName = entry.displayName();
                String motd = entry.motd;
                String statusLabel = entry.lastStatus;
                Minecraft.getInstance().execute(() -> {
                    if (closed.get()) return;
                    if (needsPassword) {
                        ScreenWidgetHelper.setScreen(new ServerPasswordScreen(
                                parent, ticket, sessionId, displayName, shortCode, motd, statusLabel));
                    } else {
                        startConnect(ticket, displayName, sessionId);
                    }
                });
            } catch (Throwable t) {
                if (closed.get()) return;
                String msg = t.getMessage() != null ? t.getMessage() : t.getClass().getSimpleName();
                Minecraft.getInstance().execute(() -> {
                    if (closed.get()) return;
                    setBusy(false);
                    setStatus(Mirror.translatedString("text.e4all_minecraft.servers.join.error.resolveFailed", msg), 0xFF5555);
                });
            }
        });
    }

    public static void applyResolvedMetadata(
            BackendClients.InviteCodeClient client,
            GuestServerStore.Entry entry,
            BackendClients.ResolvedInvite resolvedInvite,
            String shortCode
    ) {
        BackendClients.ServerMetadata meta = resolvedInvite.metadata();
        entry.motd = meta == null ? "" : (meta.motd() == null ? "" : meta.motd());
        entry.protocolVersion = meta == null ? "" : (meta.protocolVersion() == null ? "" : meta.protocolVersion());
        entry.passwordRequired = meta != null && meta.passwordRequired();
        entry.expiresAtMs = resolvedInvite.expiresAtMs() > 0 ? resolvedInvite.expiresAtMs() : entry.expiresAtMs;
        entry.mode = resolvedInvite.mode() == null ? "session" : resolvedInvite.mode();
        entry.lastCheckedAtMs = System.currentTimeMillis();
        entry.lastStatus = resolvedInvite.usable() ? "active" : "offline";
        entry.lastError = resolvedInvite.usable() ? null
                : Mirror.translatedString(resolvedInvite.offline()
                        ? "text.e4all_minecraft.servers.browser.statusLabel.offline"
                        : "text.e4all_minecraft.servers.browser.error.inviteNotActive");
    }

    private void setBusy(boolean busy) {
        this.isBusy = busy;
        if (this.actionButton != null) this.actionButton.active = !busy;
        if (this.codeInput != null) this.codeInput.setEditable(!busy);
        if (this.nameInput != null) this.nameInput.setEditable(!busy);
        updateStatusWidget();
    }

    private void setStatus(String message, int color) {
        this.statusMessage = message;
        this.statusColor = color;
        updateStatusWidget();
    }

    private void updateStatusWidget() {
        if (this.statusWidget != null) {
            Component comp = statusComponent();
            this.statusWidget.setMessage(comp);
            int w = Math.min(this.font.width(comp), this.width);
            this.statusWidget.setWidth(w);
            this.statusWidget.setX(Math.max(0, (this.width - w) / 2));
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
    public void removed() {
        this.closed.set(true);
        super.removed();
    }

    @Override
    public void onClose() {
        GuestJoinController controller = this.joinController;
        if (controller != null && !controller.isTerminal()) {
            controller.cancel();
        }
        this.closed.set(true);
        ScreenWidgetHelper.setScreen(this.parent);
    }
}
