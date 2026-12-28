package link.e4all.servers;

import link.e4all.E4allBackgroundScreen;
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
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.CompletableFuture;

public class PasswordProfilesScreen extends Screen implements E4allBackgroundScreen {
    private final Screen parent;
    private EditBox labelInput;
    private EditBox passwordInput;
    private StringWidget statusWidget;
    private final List<ProfileRow> rows = new ArrayList<>();
    private volatile String statusMessage = "";
    private volatile int statusColor = 0xCCCCCC;
    private volatile boolean busy = false;
    private int page = 0;
    private static final int PAGE_SIZE = 3;

    private static final class ProfileRow {
        PasswordProfileStore.Profile profile;
        Button use;
        Button reenter;
        Button delete;
    }

    public PasswordProfilesScreen(Screen parent) {
        this(parent, 0, "", 0xCCCCCC);
    }

    public PasswordProfilesScreen(Screen parent, int page) {
        this(parent, page, "", 0xCCCCCC);
    }

    public PasswordProfilesScreen(Screen parent, int page, String statusMessage, int statusColor) {
        super(Mirror.translatable("text.e4all_minecraft.servers.profiles.title"));
        this.parent = parent;
        this.page = page;
        this.statusMessage = statusMessage == null ? "" : statusMessage;
        this.statusColor = statusColor;
    }

    @Override
    protected void init() {
        this.rows.clear();
        int centerX = this.width / 2;
        int boxW = Math.min(280, this.width - 40);
        int left = centerX - boxW / 2;
        int y = 26;

        this.addCenteredText(8, this.title);

        int labelW = (boxW - 6) / 2;
        int passW = boxW - labelW - 6;
        this.labelInput = new EditBox(this.font, left, y, labelW, 20,
                Mirror.translatable("text.e4all_minecraft.servers.profiles.field.label"));
        this.labelInput.setMaxLength(PasswordProfileStore.MAX_LABEL_LENGTH);
        this.labelInput.setHint(Mirror.translatable("text.e4all_minecraft.servers.profiles.field.labelHint"));
        this.addRenderableWidget(this.labelInput);
        this.passwordInput = new EditBox(this.font, left + labelW + 6, y, passW, 20,
                Mirror.translatable("text.e4all_minecraft.servers.profiles.field.password"));
        this.passwordInput.setMaxLength(PasswordProfileStore.MAX_PASSWORD_LENGTH);
        this.passwordInput.setHint(Mirror.translatable("text.e4all_minecraft.servers.profiles.field.password"));
        this.addRenderableWidget(this.passwordInput);

        y += 24;
        this.addRenderableWidget(Button.builder(
                        Mirror.translatable("text.e4all_minecraft.servers.profiles.button.create"), b -> createProfile())
                .bounds(centerX - 80, y, 160, 20).build());

        y += 26;
        this.addCenteredText(y,
                styled(Mirror.translatedString("text.e4all_minecraft.servers.profiles.hint.vault"),
                        ChatFormatting.GRAY));

        y += 18;
        List<PasswordProfileStore.Profile> profiles = PasswordProfileStore.list();
        int pages = Math.max(1, (profiles.size() + PAGE_SIZE - 1) / PAGE_SIZE);
        if (this.page >= pages) this.page = pages - 1;
        if (this.page < 0) this.page = 0;
        int start = this.page * PAGE_SIZE;
        int end = Math.min(profiles.size(), start + PAGE_SIZE);

        if (profiles.isEmpty()) {
            this.addCenteredText(y + 12,
                    styled(Mirror.translatedString("text.e4all_minecraft.servers.profiles.status.empty"),
                            ChatFormatting.GRAY));
        }

        int listW = Math.min(340, this.width - 24);
        int listLeft = (this.width - listW) / 2;
        int btnW = 58;
        int rowY = y;
        for (int i = start; i < end; i++) {
            PasswordProfileStore.Profile profile = profiles.get(i);
            boolean needsReentry = !profile.isExpired() && !profile.secretAvailable();
            int buttonsW = needsReentry ? (btnW * 3 + 8) : (btnW * 2 + 4);
            int textW = Math.max(80, listW - buttonsW - 10);

            ProfileRow row = new ProfileRow();
            row.profile = profile;
            this.addRenderableWidget(new StringWidget(listLeft, rowY + 5, textW, 10, profileText(profile), this.font));

            int bx = listLeft + listW - buttonsW;
            row.use = Button.builder(Mirror.translatable("text.e4all_minecraft.servers.profiles.button.use"),
                            b -> useProfile(row.profile))
                    .bounds(bx, rowY, btnW, 20).build();
            row.use.active = !profile.isExpired() && profile.secretAvailable();
            this.addRenderableWidget(row.use);
            int deleteX = bx + btnW + 4;
            if (needsReentry) {
                row.reenter = Button.builder(Mirror.translatable("text.e4all_minecraft.servers.profiles.button.reenter"),
                                b -> reenterProfile(row.profile))
                        .bounds(deleteX, rowY, btnW, 20).build();
                this.addRenderableWidget(row.reenter);
                deleteX += btnW + 4;
            }
            row.delete = Button.builder(Mirror.translatable("text.e4all_minecraft.common.delete"),
                            b -> deleteProfile(row.profile))
                    .bounds(deleteX, rowY, btnW, 20).build();
            this.addRenderableWidget(row.delete);
            this.rows.add(row);
            rowY += 24;
        }

        if (pages > 1) {
            int navY = rowY + 4;
            Button prev = Button.builder(Mirror.translatable("text.e4all_minecraft.common.prev"),
                            b -> changePage(this.page - 1))
                    .bounds(centerX - 120, navY, 56, 20).build();
            prev.active = this.page > 0;
            this.addRenderableWidget(prev);
            this.addCenteredText(navY + 5,
                    styled(Mirror.translatedString("text.e4all_minecraft.common.page", this.page + 1, pages),
                            ChatFormatting.GRAY));
            Button next = Button.builder(Mirror.translatable("text.e4all_minecraft.common.next"),
                            b -> changePage(this.page + 1))
                    .bounds(centerX + 64, navY, 56, 20).build();
            next.active = this.page + 1 < pages;
            this.addRenderableWidget(next);
        }

        Component initialStatus = styled(statusMessage, formattingForColor(statusColor));
        int statusW = Math.min(this.font.width(initialStatus), this.width);
        this.statusWidget = new StringWidget(Math.max(0, (this.width - statusW) / 2), this.height - 54, statusW, 10,
                initialStatus, this.font);
        this.addRenderableWidget(this.statusWidget);

        this.addRenderableWidget(Button.builder(Mirror.translatable("text.e4all_minecraft.common.back"), b -> onClose())
                .bounds(centerX - 60, this.height - 30, 120, 20).build());
    }

    private void addCenteredText(int y, Component text) {
        int w = Math.min(this.font.width(text), this.width);
        int x = Math.max(0, (this.width - w) / 2);
        this.addRenderableWidget(new StringWidget(x, y, w, 10, text, this.font));
    }

    private Component profileText(PasswordProfileStore.Profile profile) {
        String label = profile.label == null || profile.label.isBlank()
                ? Mirror.translatedString("text.e4all_minecraft.servers.profiles.defaultLabel")
                : profile.label;
        String expiry = "";
        if (profile.isExpired()) {
            expiry = " - " + Mirror.translatedString("text.e4all_minecraft.servers.profiles.expiry.expired");
        } else if (profile.expiresAtMs > 0) {
            long days = Math.max(1L, (profile.expiresAtMs - System.currentTimeMillis() + 86_399_999L) / 86_400_000L);
            expiry = " - " + Mirror.translatedString("text.e4all_minecraft.servers.profiles.expiry.inDays", days);
        }
        String vault = profile.secretAvailable()
                ? ""
                : Mirror.translatedString("text.e4all_minecraft.servers.profiles.suffix.reentryNeeded");
        ChatFormatting color = profile.isExpired() ? ChatFormatting.RED
                : (profile.secretAvailable() ? ChatFormatting.WHITE : ChatFormatting.GOLD);
        return Mirror.style(Mirror.literal(truncate(label, 24) + expiry + vault), color, null, null, null);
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

    private void changePage(int next) {
        ScreenWidgetHelper.setScreen(new PasswordProfilesScreen(this.parent, Math.max(0, next), statusMessage, statusColor));
    }

    private void refreshScreen() {
        ScreenWidgetHelper.setScreen(new PasswordProfilesScreen(this.parent, this.page, statusMessage, statusColor));
    }

    private void createProfile() {
        if (busy) return;
        String label = this.labelInput != null ? this.labelInput.getValue().trim() : "";
        String passwordText = this.passwordInput != null ? this.passwordInput.getValue() : "";
        if (passwordText.isEmpty()) {
            setStatus(Mirror.translatedString("text.e4all_minecraft.servers.profiles.error.emptyPassword"), 0xFFAA00);
            return;
        }
        char[] secret = passwordText.toCharArray();
        if (this.passwordInput != null) this.passwordInput.setValue("");
        try {
            PasswordProfileStore.Profile created = PasswordProfileStore.createPermanent(label, secret);
            statusMessage = Mirror.translatedString(
                    "text.e4all_minecraft.servers.profiles.status.created", created.label);
            statusColor = 0x55FF55;
            refreshScreen();
        } catch (IllegalArgumentException e) {
            setStatus(e.getMessage(), 0xFF5555);
        } catch (Throwable t) {
            setStatus(Mirror.translatedString("text.e4all_minecraft.servers.profiles.status.saveFailed"), 0xFF5555);
        } finally {
            Arrays.fill(secret, '\0');
        }
    }

    private void useProfile(PasswordProfileStore.Profile profile) {
        if (busy || profile == null) return;
        if (profile.isExpired()) {
            setStatus(Mirror.translatedString("text.e4all_minecraft.servers.profiles.status.expired"), 0xFF5555);
            return;
        }
        char[] secret = profile.resolveSecret();
        boolean available = secret != null && secret.length > 0;
        if (secret != null) Arrays.fill(secret, '\0');
        if (!available) {
            setStatus(Mirror.translatedString("text.e4all_minecraft.servers.profiles.status.unavailable"), 0xFFAA00);
            return;
        }
        HostSettingsStore.Settings settings = HostSettingsStore.load();
        settings.passwordProfileId = profile.id;
        HostSettingsStore.save(settings);
        publishLive(Mirror.translatedString(
                "text.e4all_minecraft.servers.profiles.status.enabled", profile.label));
    }

    private void reenterProfile(PasswordProfileStore.Profile profile) {
        if (busy || profile == null) return;
        if (profile.isExpired()) {
            setStatus(Mirror.translatedString("text.e4all_minecraft.servers.profiles.status.expiredCannotRevive"), 0xFF5555);
            return;
        }
        String passwordText = this.passwordInput != null ? this.passwordInput.getValue() : "";
        if (passwordText.isEmpty()) {
            setStatus(Mirror.translatedString("text.e4all_minecraft.servers.profiles.status.enterToReenter"), 0xFFAA00);
            return;
        }
        char[] secret = passwordText.toCharArray();
        if (this.passwordInput != null) this.passwordInput.setValue("");
        try {
            if (PasswordProfileStore.reenterSecret(profile.id, secret)) {
                statusMessage = Mirror.translatedString("text.e4all_minecraft.servers.profiles.status.reentered");
                statusColor = 0x55FF55;
                refreshScreen();
            } else {
                setStatus(Mirror.translatedString("text.e4all_minecraft.servers.profiles.status.profileMissing"), 0xFF5555);
            }
        } catch (IllegalArgumentException e) {
            setStatus(e.getMessage(), 0xFF5555);
        } catch (Throwable t) {
            setStatus(Mirror.translatedString("text.e4all_minecraft.servers.profiles.status.reenterFailed"), 0xFF5555);
        } finally {
            Arrays.fill(secret, '\0');
        }
    }

    private void deleteProfile(PasswordProfileStore.Profile profile) {
        if (busy || profile == null) return;
        if (!PasswordProfileStore.delete(profile.id)) {
            setStatus(Mirror.translatedString("text.e4all_minecraft.servers.profiles.status.profileMissing"), 0xFF5555);
            return;
        }
        HostSettingsStore.Settings settings = HostSettingsStore.load();
        boolean wasSelected = profile.id.equals(settings.passwordProfileId);
        if (wasSelected) {
            settings.passwordProfileId = null;
            HostSettingsStore.save(settings);
        }
        statusMessage = Mirror.translatedString("text.e4all_minecraft.servers.profiles.status.deleted");
        statusColor = 0x55FF55;
        refreshScreen();
        if (wasSelected) {
            publishLive(Mirror.translatedString("text.e4all_minecraft.servers.profiles.status.disabledDeleted"));
        }
    }

    private void publishLive(String successMessage) {
        QuiclimeSession session = SessionManager.current();
        HostSettingsStore.Settings current = HostSettingsStore.load();
        if (session == null) {
            setStatus(successMessage + Mirror.translatedString("text.e4all_minecraft.servers.profiles.status.whenHostingStarts"),
                    0x55FF55);
            return;
        }
        setBusy(true);
        setStatus(Mirror.translatedString("text.e4all_minecraft.servers.profiles.status.publishing"), 0x55FFFF);
        CompletableFuture.runAsync(() -> {
            try {
                HostSettingsStore.save(current);
                session.applyPublishedSettings();
                Minecraft.getInstance().execute(() -> {
                    if (!this.isClosed()) {
                        setBusy(false);
                        setStatus(successMessage + Mirror.translatedString("text.e4all_minecraft.common.publishedLive"),
                                0x55FF55);
                    }
                });
            } catch (Throwable t) {
                String msg = t.getMessage() == null ? t.getClass().getSimpleName() : t.getMessage();
                Minecraft.getInstance().execute(() -> {
                    if (!this.isClosed()) {
                        setBusy(false);
                        setStatus(Mirror.translatedString("text.e4all_minecraft.servers.profiles.status.publishFailed", msg),
                                0xFF5555);
                    }
                });
            }
        });
    }

    private boolean closed = false;

    @Override
    public void removed() {
        super.removed();
        this.closed = true;
    }

    private boolean isClosed() {
        return this.closed;
    }

    private void setBusy(boolean value) {
        this.busy = value;
        for (ProfileRow row : rows) {
            if (row.use != null) row.use.active = !value && !row.profile.isExpired();
            if (row.reenter != null) row.reenter.active = !value && !row.profile.isExpired();
            if (row.delete != null) row.delete.active = !value;
        }
        if (this.labelInput != null) this.labelInput.setEditable(!value);
        if (this.passwordInput != null) this.passwordInput.setEditable(!value);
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
    public void onClose() {
        if (this.passwordInput != null) this.passwordInput.setValue("");
        ScreenWidgetHelper.setScreen(new HostSettingsScreen(this.parent));
    }
}
