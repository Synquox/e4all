package link.e4all.servers;

import link.e4all.E4allBackgroundScreen;
import link.e4all.E4allClient;
import link.e4all.Mirror;
import link.e4all.QuiclimeSession;
import link.e4all.ScreenWidgetHelper;
import link.e4all.SessionManager;
import net.minecraft.ChatFormatting;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.components.EditBox;
import net.minecraft.client.gui.components.StringWidget;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.network.chat.Component;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicBoolean;

public class HostSettingsScreen extends Screen implements E4allBackgroundScreen {
    private final Screen parent;
    private HostSettingsStore.Settings settings;
    private EditBox motdInput;
    private EditBox savedDaysInput;
    private StringWidget savedDaysLabel;
    private Button modeButton;
    private Button savedCodeButton;
    private Button passwordButton;
    private StringWidget statusWidget;
    private volatile String statusMessage = "";
    private volatile int statusColor = 0xCCCCCC;
    private volatile boolean busy = false;
    private final AtomicBoolean closed = new AtomicBoolean(false);
    private final List<String> savedCodeChoices = new ArrayList<>();

    public HostSettingsScreen(Screen parent) {
        super(Mirror.translatable("text.e4all_minecraft.servers.settings.title"));
        this.parent = parent;
    }

    @Override
    protected void init() {
        this.settings = HostSettingsStore.load();
        this.savedCodeChoices.clear();
        List<HostCodeStore.SavedCode> activeSaved = new ArrayList<>();
        for (HostCodeStore.SavedCode saved : HostCodeStore.list()) {
            if (!saved.isExpired()) {
                activeSaved.add(saved);
            }
        }
        if (activeSaved.size() < HostCodeStore.MAX_SAVED_CODES) {
            this.savedCodeChoices.add(null);
        }
        for (HostCodeStore.SavedCode saved : activeSaved) {
            if (!this.savedCodeChoices.contains(saved.code)) {
                this.savedCodeChoices.add(saved.code);
            }
        }
        if (this.savedCodeChoices.isEmpty()) {
            this.savedCodeChoices.add(null);
        }
        if (this.settings.reuseSavedCode != null && !this.savedCodeChoices.contains(this.settings.reuseSavedCode)) {
            this.settings.reuseSavedCode = null;
        }
        if (this.settings.reuseSavedCode == null && activeSaved.size() >= HostCodeStore.MAX_SAVED_CODES) {
            this.settings.reuseSavedCode = this.savedCodeChoices.get(0);
        }

        int centerX = this.width / 2;
        int boxW = Math.min(296, this.width - 40);
        int left = centerX - boxW / 2;
        int y = 26;

        this.addCenteredText(8, this.title);

        int halfW = (boxW - 6) / 2;
        this.modeButton = Button.builder(modeText(), b -> toggleMode())
                .bounds(left, y, halfW, 20).build();
        this.addRenderableWidget(this.modeButton);
        this.savedCodeButton = Button.builder(savedCodeText(), b -> cycleSavedCode())
                .bounds(left + halfW + 6, y, halfW, 20).build();
        this.addRenderableWidget(this.savedCodeButton);

        y += 26;
        this.savedDaysInput = new EditBox(this.font, left, y, 42, 20,
                Mirror.translatable("text.e4all_minecraft.servers.settings.field.savedDays"));
        this.savedDaysInput.setMaxLength(2);
        this.savedDaysInput.setValue(String.valueOf(this.settings.savedTtlDays));
        this.addRenderableWidget(this.savedDaysInput);
        this.savedDaysLabel = new StringWidget(left + 50, y + 6, boxW - 50, 10,
                styled(savedDaysLabelText(), ChatFormatting.GRAY), this.font);
        this.addRenderableWidget(this.savedDaysLabel);

        y += 28;
        this.addRenderableWidget(new StringWidget(left, y, boxW, 10,
                styled(Mirror.translatedString("text.e4all_minecraft.servers.settings.field.motd"),
                        ChatFormatting.WHITE), this.font));
        y += 12;
        this.motdInput = new EditBox(this.font, left, y, boxW, 20,
                Mirror.translatable("text.e4all_minecraft.servers.settings.field.motd"));
        this.motdInput.setMaxLength(256);
        this.motdInput.setValue(this.settings.motd == null ? "" : this.settings.motd);
        this.motdInput.setHint(Mirror.translatable("text.e4all_minecraft.servers.settings.hint.motd"));
        this.addRenderableWidget(this.motdInput);

        y += 28;
        int halfBtnW = (boxW - 6) / 2;
        this.passwordButton = Button.builder(passwordText(), b -> togglePassword())
                .bounds(left, y, halfBtnW, 20).build();
        this.addRenderableWidget(this.passwordButton);
        this.addRenderableWidget(Button.builder(Mirror.translatable("text.e4all_minecraft.servers.settings.button.passwords"),
                        b -> openPasswordProfiles())
                .bounds(left + halfBtnW + 6, y, halfBtnW, 20).build());

        y += 28;
        this.addCenteredText(y,
                styled(Mirror.translatedString("text.e4all_minecraft.servers.settings.hint.liveLine2"),
                        ChatFormatting.DARK_GRAY));

        Component initialStatus = styled(statusMessage, formattingForColor(statusColor));
        int statusW = this.font.width(initialStatus);
        this.statusWidget = new StringWidget(Math.max(0, (this.width - statusW) / 2), y + 14, statusW, 10,
                initialStatus, this.font);
        this.addRenderableWidget(this.statusWidget);

        int bottomY = this.height - 28;
        int btnW = Math.min(100, (this.width - 30) / 3);
        int bottomLeft = centerX - (btnW * 3 + 8) / 2;
        this.addRenderableWidget(Button.builder(
                        Mirror.translatable("text.e4all_minecraft.common.saveApply"), b -> saveAndApply(false))
                .bounds(bottomLeft, bottomY, btnW, 20).build());
        this.addRenderableWidget(Button.builder(Mirror.translatable("text.e4all_minecraft.common.cancel"), b -> onClose())
                .bounds(bottomLeft + btnW + 4, bottomY, btnW, 20).build());
        this.addRenderableWidget(Button.builder(Mirror.translatable("text.e4all_minecraft.common.done"), b -> saveAndApply(true))
                .bounds(bottomLeft + (btnW + 4) * 2, bottomY, btnW, 20).build());
        updateButtonStates();
    }

    private static Component styled(String text, ChatFormatting color) {
        return Mirror.style(Mirror.literal(text == null ? "" : text), color, null, null, null);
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

    private Component modeText() {
        boolean saved = settings != null && settings.isSavedMode();
        return Mirror.translatable(saved
                ? "text.e4all_minecraft.servers.settings.mode.saved"
                : "text.e4all_minecraft.servers.settings.mode.session");
    }

    private Component savedCodeText() {
        if (settings != null && settings.isSavedMode()) {
            String code = settings.reuseSavedCode;
            if (code == null) return Mirror.translatable("text.e4all_minecraft.servers.settings.code.newGenerated");
            HostCodeStore.SavedCode saved = HostCodeStore.get(code);
            if (saved != null && saved.expiresAtMs > 0) {
                long days = Math.max(0L, (saved.expiresAtMs - System.currentTimeMillis() + 86_399_999L) / 86_400_000L);
                return Mirror.translatable("text.e4all_minecraft.servers.settings.code.withDays", code, days);
            }
            return Mirror.translatable("text.e4all_minecraft.servers.settings.code.codeOnly", code);
        }
        return Mirror.translatable("text.e4all_minecraft.servers.settings.code.newEachSession");
    }

    private Component passwordText() {
        if (settings == null || settings.passwordProfileId == null) {
            return Mirror.translatable("text.e4all_minecraft.servers.settings.password.off");
        }
        PasswordProfileStore.Profile profile = PasswordProfileStore.get(settings.passwordProfileId);
        String label = profile == null
                ? Mirror.translatedString("text.e4all_minecraft.servers.settings.password.missingProfile")
                : (profile.label == null
                ? Mirror.translatedString("text.e4all_minecraft.servers.settings.password.defaultLabel")
                : profile.label);
        if (profile != null && profile.isExpired()) {
            label = Mirror.translatedString("text.e4all_minecraft.servers.settings.password.expiredLabel", label);
        }
        return Mirror.translatable("text.e4all_minecraft.servers.settings.password.prefix", label);
    }

    private String savedDaysLabelText() {
        if (settings == null || !settings.isSavedMode()) {
            return Mirror.translatedString("text.e4all_minecraft.servers.settings.hint.savedDaysSession");
        }
        if (settings.reuseSavedCode != null) {
            return Mirror.translatedString("text.e4all_minecraft.servers.settings.hint.savedDaysFixed");
        }
        return Mirror.translatedString("text.e4all_minecraft.servers.settings.hint.savedDays");
    }

    private void updateButtonStates() {
        boolean creatingNewSaved = settings != null && settings.isSavedMode() && settings.reuseSavedCode == null;
        if (modeButton != null) modeButton.setMessage(modeText());
        if (savedCodeButton != null) {
            savedCodeButton.setMessage(savedCodeText());
            savedCodeButton.active = settings != null && settings.isSavedMode();
        }
        if (savedDaysInput != null) {
            savedDaysInput.setEditable(creatingNewSaved && !busy);
            savedDaysInput.active = creatingNewSaved && !busy;
            savedDaysInput.setVisible(creatingNewSaved);
        }
        if (savedDaysLabel != null) {
            savedDaysLabel.setMessage(styled(savedDaysLabelText(),
                    creatingNewSaved ? ChatFormatting.GRAY : ChatFormatting.DARK_GRAY));
        }
        if (passwordButton != null) passwordButton.setMessage(passwordText());
        if (motdInput != null) motdInput.setEditable(!busy);
    }

    private void toggleMode() {
        if (settings == null) return;
        settings.mode = settings.isSavedMode() ? "session" : "saved";
        updateButtonStates();
    }

    private void cycleSavedCode() {
        if (settings == null || !settings.isSavedMode()) return;
        int current = savedCodeChoices.indexOf(settings.reuseSavedCode);
        int next = (current + 1) % savedCodeChoices.size();
        settings.reuseSavedCode = savedCodeChoices.get(next);
        updateButtonStates();
    }

    private void togglePassword() {
        if (settings == null) return;
        if (settings.passwordProfileId != null) {
            settings.passwordProfileId = null;
            updateButtonStates();
            return;
        }
        for (PasswordProfileStore.Profile p : PasswordProfileStore.list()) {
            if (!p.isExpired() && p.resolveSecret() != null) {
                settings.passwordProfileId = p.id;
                updateButtonStates();
                return;
            }
        }
        setStatus(Mirror.translatedString("text.e4all_minecraft.servers.settings.status.noProfile"), 0xFFAA00);
    }

    private void openPasswordProfiles() {
        // don't require a usable secret here since the user might be opening this to re-enter it
        if (!saveFields(false)) return;
        ScreenWidgetHelper.setScreen(new PasswordProfilesScreen(this.parent));
    }

    private boolean saveFields(boolean validatePassword) {
        if (settings == null) return false;
        try {
            settings.motd = ServerPaths.sanitizeMotd(motdInput != null ? motdInput.getValue() : settings.motd);
            settings.protocolVersion = HostSettingsStore.runtimeProtocolVersion();
            boolean creatingNewSaved = settings.isSavedMode() && settings.reuseSavedCode == null;
            if (creatingNewSaved) {
                int days = 7;
                try {
                    String raw = savedDaysInput != null ? savedDaysInput.getValue().trim() : String.valueOf(settings.savedTtlDays);
                    days = Integer.parseInt(raw);
                } catch (Throwable ignored) {
                }
                if (days < PasswordProfileStore.MIN_EXPIRY_DAYS || days > PasswordProfileStore.MAX_EXPIRY_DAYS) {
                    throw new IllegalArgumentException(
                            Mirror.translatedString("text.e4all_minecraft.servers.settings.error.savedDays"));
                }
                settings.savedTtlDays = days;
            }
            if (validatePassword && settings.passwordProfileId != null) {
                PasswordProfileStore.Profile profile = PasswordProfileStore.get(settings.passwordProfileId);
                if (profile == null) {
                    settings.passwordProfileId = null;
                    throw new IllegalArgumentException(
                            Mirror.translatedString("text.e4all_minecraft.servers.settings.error.profileMissing"));
                }
                if (profile.isExpired()) {
                    throw new IllegalArgumentException(
                            Mirror.translatedString("text.e4all_minecraft.servers.settings.error.profileExpired"));
                }
                char[] secret = profile.resolveSecret();
                boolean available = secret != null && secret.length > 0;
                if (secret != null) java.util.Arrays.fill(secret, '\0');
                if (!available) {
                    throw new IllegalArgumentException(
                            Mirror.translatedString("text.e4all_minecraft.servers.settings.error.secretReentry"));
                }
            }
            HostSettingsStore.save(settings);
            return true;
        } catch (IllegalArgumentException e) {
            setStatus(e.getMessage(), 0xFF5555);
            return false;
        } catch (Throwable t) {
            setStatus(t.getMessage() == null
                    ? Mirror.translatedString("text.e4all_minecraft.servers.settings.error.saveFailed")
                    : t.getMessage(), 0xFF5555);
            return false;
        }
    }

    private void saveAndApply(boolean closeOnSuccess) {
        if (busy || !saveFields(true)) return;
        applyLiveOrClose(closeOnSuccess, Mirror.translatedString("text.e4all_minecraft.servers.settings.status.saved"));
    }

    private void applyLiveOrClose(boolean closeOnSuccess, String successMessage) {
        QuiclimeSession session = SessionManager.current();
        if (session == null) {
            if (closeOnSuccess) {
                ScreenWidgetHelper.setScreen(parent);
            } else {
                setStatus(successMessage + Mirror.translatedString("text.e4all_minecraft.common.whenHostingStarts"),
                        0x55FF55);
            }
            return;
        }
        setBusy(true);
        setStatus(Mirror.translatedString("text.e4all_minecraft.servers.settings.status.publishing"), 0x55FFFF);
        CompletableFuture.runAsync(() -> {
            try {
                session.applyPublishedSettings();
                Minecraft.getInstance().execute(() -> {
                    if (closed.get()) return;
                    setBusy(false);
                    if (closeOnSuccess) {
                        ScreenWidgetHelper.setScreen(parent);
                    } else {
                        setStatus(successMessage + Mirror.translatedString("text.e4all_minecraft.common.publishedLive"),
                                0x55FF55);
                    }
                });
            } catch (Throwable t) {
                String msg = t.getMessage() == null ? t.getClass().getSimpleName() : t.getMessage();
                Minecraft.getInstance().execute(() -> {
                    if (closed.get()) return;
                    setBusy(false);
                    setStatus(Mirror.translatedString("text.e4all_minecraft.servers.settings.error.publishFailed", msg),
                            0xFF5555);
                });
            }
        });
    }

    private void setBusy(boolean value) {
        this.busy = value;
        updateButtonStates();
    }

    private void addCenteredText(int y, Component text) {
        int w = this.font.width(text);
        int x = Math.max(0, (this.width - w) / 2);
        this.addRenderableWidget(new StringWidget(x, y, Math.min(w, this.width), 10, text, this.font));
    }

    private void setStatus(String message, int color) {
        this.statusMessage = message == null ? "" : message;
        this.statusColor = color;
        if (this.statusWidget != null) {
            Component comp = styled(truncate(statusMessage, 110), formattingForColor(statusColor));
            this.statusWidget.setMessage(comp);
            int w = Math.min(this.font.width(comp), this.width);
            this.statusWidget.setWidth(w);
            this.statusWidget.setX(Math.max(0, (this.width - w) / 2));
        }
    }

    private static String truncate(String s, int max) {
        if (s == null) return "";
        String clean = s.replace('\r', ' ').replace('\n', ' ');
        return clean.length() <= max ? clean : clean.substring(0, Math.max(0, max - 3)) + "...";
    }

    @Override
    public void removed() {
        super.removed();
        this.closed.set(true);
    }

    @Override
    public void onClose() {
        this.closed.set(true);
        ScreenWidgetHelper.setScreen(this.parent);
    }
}
