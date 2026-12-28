package link.e4all.servers;

import link.e4all.E4allBackgroundScreen;
import link.e4all.GuestJoinController;
import link.e4all.Mirror;
import link.e4all.ScreenWidgetHelper;
import link.e4all.p2p.GuestJoinAttempt;
import link.e4all.p2p.JoinState;
import net.minecraft.ChatFormatting;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.components.EditBox;
import net.minecraft.client.gui.components.StringWidget;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.network.chat.Component;

import java.util.Arrays;
import java.util.concurrent.atomic.AtomicBoolean;

public class ServerPasswordScreen extends Screen implements E4allBackgroundScreen {
    private final Screen parent;
    private final String ticket;
    private final String sessionId;
    private final String serverName;
    private final String codeLabel;
    private final String motd;
    private final String status;
    private final AtomicBoolean closed = new AtomicBoolean(false);
    private EditBox passwordInput;
    private Button submitButton;
    private StringWidget statusWidget;
    private volatile String statusMessage = "";
    private volatile int statusColor = 0xCCCCCC;
    private volatile boolean busy = false;
    private GuestJoinController joinController;

    public ServerPasswordScreen(Screen parent, String ticket, String serverName, String codeLabel) {
        this(parent, ticket, null, serverName, codeLabel, "", "active");
    }

    public ServerPasswordScreen(
            Screen parent,
            String ticket,
            String sessionId,
            String serverName,
            String codeLabel,
            String motd,
            String status
    ) {
        super(Mirror.translatable("text.e4all_minecraft.servers.password.title"));
        this.parent = parent;
        this.ticket = ticket;
        this.sessionId = sessionId;
        this.serverName = serverName == null || serverName.isBlank()
                ? Mirror.translatedString("text.e4all_minecraft.servers.password.defaultName") : serverName;
        this.codeLabel = codeLabel == null ? "" : codeLabel;
        this.motd = motd == null ? "" : motd.replace('\r', ' ').replace('\n', ' ').trim();
        this.status = status == null || status.isBlank() ? "active" : status;
    }

    @Override
    protected void init() {
        this.closed.set(false);
        int centerX = this.width / 2;
        int formWidth = Math.min(280, this.width - 48);
        int formLeft = centerX - formWidth / 2;

        int headerW = Math.min(340, this.width - 32);
        int headerLeft = centerX - headerW / 2;
        int headerRight = headerLeft + headerW;
        int headerY = Math.max(18, this.height / 2 - 96);

        String badgeText = statusLabel();
        Component badge = Mirror.style(Mirror.literal(badgeText), statusColorFormatting(), null, null, null);
        int badgeW = this.font.width(badge);
        int textX = headerLeft;
        int nameMaxW = Math.max(60, headerRight - textX - badgeW - 8);
        int motdMaxW = Math.max(60, headerRight - textX);

        String displayName = ServerUiHelper.fitText(this.font, this.serverName, nameMaxW);
        this.addRenderableWidget(ServerUiHelper.leftString(this.font, textX, headerY + 4, nameMaxW,
                Mirror.style(Mirror.literal(displayName), ChatFormatting.WHITE, null, null, null)));
        this.addRenderableWidget(ServerUiHelper.rightString(this.font, headerRight, headerY + 4, badgeW, badge));

        String motdText = this.motd.isEmpty()
                ? (this.codeLabel.isEmpty() ? Mirror.translatedString("text.e4all_minecraft.servers.browser.line2.noMotd") : this.codeLabel)
                : this.motd;
        this.addRenderableWidget(ServerUiHelper.leftString(this.font, textX, headerY + 17, motdMaxW,
                Mirror.style(Mirror.literal(ServerUiHelper.fitText(this.font, motdText, motdMaxW)),
                        ChatFormatting.GRAY, null, null, null)));

        int y = Math.max(headerY + 52, this.height / 2 - 36);
        Component prompt = Mirror.style(
                Mirror.translatable("text.e4all_minecraft.servers.password.prompt"),
                ChatFormatting.WHITE, null, null, null);
        this.addRenderableWidget(ServerUiHelper.centeredString(this.font, centerX, y, this.width - 24, prompt));

        y += 18;
        this.addRenderableWidget(ServerUiHelper.leftString(this.font, formLeft, y, formWidth,
                Mirror.style(Mirror.translatable("text.e4all_minecraft.servers.password.label.enter"),
                        ChatFormatting.GRAY, null, null, null)));

        y += 12;
        this.passwordInput = new EditBox(this.font, formLeft, y, formWidth, 20,
                Mirror.translatable("text.e4all_minecraft.servers.password.field.password"));
        this.passwordInput.setMaxLength(PasswordProfileStore.MAX_PASSWORD_LENGTH);
        ServerUiHelper.maskPasswordBox(this.passwordInput);
        this.addRenderableWidget(this.passwordInput);

        y += 28;
        int gap = 6;
        int buttonW = (formWidth - gap) / 2;
        this.submitButton = Button.builder(Mirror.translatable("text.e4all_minecraft.servers.password.button.submit"), b -> submit())
                .bounds(formLeft, y, buttonW, 20).build();
        this.addRenderableWidget(this.submitButton);
        this.addRenderableWidget(Button.builder(Mirror.translatable("text.e4all_minecraft.common.cancel"), b -> onClose())
                .bounds(formLeft + buttonW + gap, y, formWidth - buttonW - gap, 20).build());

        y += 26;
        Component initialStatus = Mirror.style(Mirror.literal(statusMessage), colorFormatting(statusColor), null, null, null);
        this.statusWidget = ServerUiHelper.centeredString(this.font, centerX, y, this.width - 24, initialStatus);
        this.addRenderableWidget(this.statusWidget);

        this.addRenderableWidget(ServerUiHelper.centeredString(this.font, centerX, Math.min(this.height - 20, y + 18), this.width - 24,
                Mirror.style(Mirror.translatable("text.e4all_minecraft.servers.password.hint.directOnly"),
                        ChatFormatting.DARK_GRAY, null, null, null)));

        this.setInitialFocus(this.passwordInput);
    }

    private String statusLabel() {
        return switch (this.status) {
            case "active" -> Mirror.translatedString("text.e4all_minecraft.servers.browser.statusLabel.active");
            case "offline" -> Mirror.translatedString("text.e4all_minecraft.servers.browser.statusLabel.offline");
            case "expired", "not_found" -> Mirror.translatedString("text.e4all_minecraft.servers.browser.statusLabel.expired");
            case "direct" -> Mirror.translatedString("text.e4all_minecraft.servers.browser.statusLabel.direct");
            default -> Mirror.translatedString("text.e4all_minecraft.servers.browser.statusLabel.active");
        };
    }

    private ChatFormatting statusColorFormatting() {
        return switch (this.status) {
            case "active" -> ChatFormatting.GREEN;
            case "offline" -> ChatFormatting.GOLD;
            case "expired", "not_found", "error" -> ChatFormatting.RED;
            case "direct" -> ChatFormatting.AQUA;
            default -> ChatFormatting.GREEN;
        };
    }

    private void submit() {
        if (busy) return;
        String value = this.passwordInput != null ? this.passwordInput.getValue() : "";
        if (value.isEmpty()) {
            setStatus(Mirror.translatedString("text.e4all_minecraft.servers.password.error.empty"), 0xFFAA00);
            return;
        }
        char[] password = value.toCharArray();
        if (this.passwordInput != null) this.passwordInput.setValue("");
        setBusy(true);
        setStatus(Mirror.translatedString("text.e4all_minecraft.servers.password.status.verifying"), 0x55FFFF);
        GuestJoinController controller = new GuestJoinController(
                this.parent,
                this.ticket,
                this.serverName,
                password,
                this.sessionId,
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
                            link.e4all.p2p.JoinStateMachine.FailureKind failure = outcome.failure();
                            String key;
                            if (failure == link.e4all.p2p.JoinStateMachine.FailureKind.AUTH_PASSWORD) {
                                key = "text.e4all_minecraft.auth.incorrectPassword";
                            } else if (failure == link.e4all.p2p.JoinStateMachine.FailureKind.INCOMPATIBLE) {
                                key = "text.e4all_minecraft.servers.join.error.incompatible";
                            } else {
                                key = "text.e4all_minecraft.servers.password.error.launchFailed";
                            }
                            setStatus(Mirror.translatedString(key), 0xFF5555);
                        }
                    }
                },
                r -> Minecraft.getInstance().execute(r));
        Arrays.fill(password, '\0');
        this.joinController = controller;
        controller.start();
    }

    private void setBusy(boolean busy) {
        this.busy = busy;
        if (this.submitButton != null) this.submitButton.active = !busy;
        if (this.passwordInput != null) this.passwordInput.setEditable(!busy);
        updateStatus();
    }

    private void setStatus(String message, int color) {
        this.statusMessage = message;
        this.statusColor = color;
        updateStatus();
    }

    private void updateStatus() {
        if (this.statusWidget != null) {
            Component comp = Mirror.style(Mirror.literal(statusMessage), colorFormatting(statusColor), null, null, null);
            this.statusWidget.setMessage(comp);
            int w = Math.min(this.font.width(comp), this.width - 24);
            this.statusWidget.setWidth(Math.max(1, w));
            this.statusWidget.setX(Math.max(0, this.width / 2 - Math.max(1, w) / 2));
        }
    }

    private static ChatFormatting colorFormatting(int color) {
        return switch (color) {
            case 0x55FF55 -> ChatFormatting.GREEN;
            case 0xFF5555 -> ChatFormatting.RED;
            case 0xFFAA00 -> ChatFormatting.GOLD;
            case 0x55FFFF -> ChatFormatting.AQUA;
            default -> ChatFormatting.GRAY;
        };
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
        if (this.passwordInput != null) this.passwordInput.setValue("");
        this.closed.set(true);
        ScreenWidgetHelper.setScreen(this.parent);
    }
}
