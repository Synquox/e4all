package link.e4all.servers;

import link.e4all.Config;
import link.e4all.E4allBackgroundScreen;
import link.e4all.E4allJoinScreen;
import link.e4all.E4allClient;
import link.e4all.GuestJoinController;
import link.e4all.Mirror;
import link.e4all.ScreenWidgetHelper;
import link.e4all.p2p.BackendClients;
import link.e4all.p2p.ConnectionCode;
import link.e4all.p2p.ConnectionDiagnostics;
import link.e4all.p2p.GuestJoinAttempt;
import link.e4all.p2p.JoinState;
import link.e4all.p2p.JoinStateMachine;
import net.minecraft.ChatFormatting;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.components.StringWidget;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.network.chat.Component;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicBoolean;

public class E4AllServersScreen extends Screen implements E4allBackgroundScreen {
    private static final String[] SPINNER = {"|", "/", "-", "\\"};

    private final Screen parent;
    private final int requestedPage;
    private int page;
    private List<GuestServerStore.Entry> entries = List.of();
    private final List<RowRefs> rows = new ArrayList<>();
    private StringWidget statusWidget;
    private volatile String statusMessage;
    private volatile int statusColor = 0xCCCCCC;
    private volatile boolean refreshing = false;
    private volatile boolean joining = false;
    private final AtomicBoolean closed = new AtomicBoolean(false);
    private GuestJoinController joinController;
    private long tickCount = 0L;

    private static final class RowRefs {
        GuestServerStore.Entry entry;
        StringWidget nameWidget;
        StringWidget statusWidget;
        StringWidget motdWidget;
        StringWidget metaWidget;
        Button join;
        Button delete;
        int labelX;
        int textRightX;
    }

    public E4AllServersScreen(Screen parent) {
        this(parent, 0);
    }

    public E4AllServersScreen(Screen parent, int page) {
        super(Mirror.translatable("text.e4all_minecraft.servers.browser.title"));
        this.parent = parent;
        this.requestedPage = page;
        this.statusMessage = Mirror.translatedString("text.e4all_minecraft.servers.browser.status.default");
    }

    @Override
    protected void init() {
        this.closed.set(false);
        this.joining = false;
        this.refreshing = false;
        this.rows.clear();
        this.entries = GuestServerStore.list();
        int listW = Math.min(420, this.width - 24);
        int listLeft = (this.width - listW) / 2;
        int rowH = 44;
        int headerBottom = 44;
        int footerTop = this.height - 62;
        int rowsPerPage = Math.max(1, Math.min(6, (footerTop - headerBottom) / rowH));
        int pages = Math.max(1, (this.entries.size() + rowsPerPage - 1) / rowsPerPage);
        this.page = Math.max(0, Math.min(this.requestedPage, pages - 1));

        this.addRenderableWidget(ServerUiHelper.centeredString(this.font, this.width / 2, 12, this.width - 16, this.title));
        Component sc = statusComponent();
        this.statusWidget = ServerUiHelper.centeredString(this.font, this.width / 2, 26, this.width - 16, sc);
        this.addRenderableWidget(this.statusWidget);

        int rowY = headerBottom + 4;
        int start = this.page * rowsPerPage;
        int end = Math.min(this.entries.size(), start + rowsPerPage);
        int buttonW = 54;
        int deleteX = listLeft + listW - buttonW;
        int joinX = deleteX - 4 - buttonW;
        int labelX = listLeft;
        int textRightX = joinX - 8;
        int textW = Math.max(80, textRightX - labelX);

        if (this.entries.isEmpty()) {
            int emptyY = Math.max(headerBottom + 16, (headerBottom + footerTop) / 2 - 5);
            this.addRenderableWidget(ServerUiHelper.centeredString(this.font, this.width / 2, emptyY, this.width - 24,
                    Mirror.style(Mirror.translatable("text.e4all_minecraft.servers.browser.status.empty"),
                            ChatFormatting.GRAY, null, null, null)));
        }

        for (int i = start; i < end; i++) {
            GuestServerStore.Entry entry = this.entries.get(i);
            RowRefs refs = new RowRefs();
            refs.entry = entry;
            refs.labelX = labelX;
            refs.textRightX = textRightX;

            Component statusText = statusBadge(entry);
            int statusW = this.font.width(statusText);
            int nameMaxW = Math.max(40, textW - statusW - 6);
            refs.nameWidget = ServerUiHelper.leftString(this.font, labelX, rowY + 2, nameMaxW, nameLine(entry, nameMaxW));
            refs.statusWidget = ServerUiHelper.rightString(this.font, textRightX, rowY + 2, statusW, statusText);
            refs.motdWidget = ServerUiHelper.leftString(this.font, labelX, rowY + 14, textW, motdLine(entry, textW));
            refs.metaWidget = ServerUiHelper.leftString(this.font, labelX, rowY + 26, textW, metaLine(entry, textW));
            this.addRenderableWidget(refs.nameWidget);
            this.addRenderableWidget(refs.statusWidget);
            this.addRenderableWidget(refs.motdWidget);
            this.addRenderableWidget(refs.metaWidget);

            refs.join = Button.builder(Mirror.translatable("text.e4all_minecraft.common.join"), b -> joinEntry(refs.entry))
                    .bounds(joinX, rowY + 8, buttonW, 20).build();
            refs.join.active = !entry.isExpired();
            this.addRenderableWidget(refs.join);
            refs.delete = Button.builder(Mirror.translatable("text.e4all_minecraft.common.delete"), b -> deleteEntry(refs.entry))
                    .bounds(deleteX, rowY + 8, buttonW, 20).build();
            this.addRenderableWidget(refs.delete);
            this.rows.add(refs);
            rowY += rowH;
        }

        int fullW = Math.min(310, this.width - 24);
        int fullX = (this.width - fullW) / 2;
        int bottomY = this.height - 54;
        int bw = (fullW - 8) / 3;
        this.addRenderableWidget(Button.builder(Mirror.translatable("text.e4all_minecraft.servers.browser.button.addServer"),
                        b -> ScreenWidgetHelper.setScreen(new E4allJoinScreen(this, E4allJoinScreen.Mode.ADD_SERVER)))
                .bounds(fullX, bottomY, bw, 20).build());
        this.addRenderableWidget(Button.builder(Mirror.translatable("text.e4all_minecraft.servers.browser.button.directConnect"),
                        b -> ScreenWidgetHelper.setScreen(new E4allJoinScreen(this, E4allJoinScreen.Mode.DIRECT_CONNECT)))
                .bounds(fullX + bw + 4, bottomY, bw, 20).build());
        this.addRenderableWidget(Button.builder(Mirror.translatable("text.e4all_minecraft.servers.browser.button.refresh"),
                        b -> refreshAll())
                .bounds(fullX + (bw + 4) * 2, bottomY, bw, 20).build());

        int navY = this.height - 28;
        if (pages > 1) {
            this.addRenderableWidget(ServerUiHelper.centeredString(this.font, this.width / 2, bottomY - 12, this.width - 16,
                    Mirror.style(Mirror.translatable("text.e4all_minecraft.common.page", this.page + 1, pages),
                            ChatFormatting.GRAY, null, null, null)));
            Button prev = Button.builder(Mirror.translatable("text.e4all_minecraft.common.prev"), b -> {
                        if (this.page > 0) {
                            ScreenWidgetHelper.setScreen(new E4AllServersScreen(this.parent, this.page - 1));
                        }
                    })
                    .bounds(fullX, navY, bw, 20).build();
            prev.active = this.page > 0;
            this.addRenderableWidget(prev);
            this.addRenderableWidget(Button.builder(Mirror.translatable("text.e4all_minecraft.common.back"), b -> onClose())
                    .bounds(fullX + bw + 4, navY, bw, 20).build());
            Button next = Button.builder(Mirror.translatable("text.e4all_minecraft.common.next"), b -> {
                        if ((this.page + 1) * rowsPerPage < this.entries.size()) {
                            ScreenWidgetHelper.setScreen(new E4AllServersScreen(this.parent, this.page + 1));
                        }
                    })
                    .bounds(fullX + (bw + 4) * 2, navY, bw, 20).build();
            next.active = (this.page + 1) * rowsPerPage < this.entries.size();
            this.addRenderableWidget(next);
        } else {
            this.addRenderableWidget(Button.builder(Mirror.translatable("text.e4all_minecraft.common.back"), b -> onClose())
                    .bounds((this.width - 140) / 2, navY, 140, 20).build());
        }
    }

    private Component nameLine(GuestServerStore.Entry e, int maxPx) {
        String fitted = ServerUiHelper.fitText(this.font, e.displayName(), maxPx);
        return Mirror.style(Mirror.literal(fitted), ChatFormatting.WHITE, null, null, null);
    }

    private Component statusBadge(GuestServerStore.Entry e) {
        String status = e.lastStatus == null ? "unknown" : e.lastStatus;
        ChatFormatting color = switch (status) {
            case "active" -> ChatFormatting.GREEN;
            case "offline" -> ChatFormatting.GOLD;
            case "expired", "error" -> ChatFormatting.RED;
            case "direct" -> ChatFormatting.AQUA;
            default -> ChatFormatting.GRAY;
        };
        String statusLabel = switch (status) {
            case "active" -> Mirror.translatedString("text.e4all_minecraft.servers.browser.statusLabel.active");
            case "offline" -> Mirror.translatedString("text.e4all_minecraft.servers.browser.statusLabel.offline");
            case "expired", "not_found" -> Mirror.translatedString("text.e4all_minecraft.servers.browser.statusLabel.expired");
            case "direct" -> Mirror.translatedString("text.e4all_minecraft.servers.browser.statusLabel.direct");
            case "error" -> Mirror.translatedString("text.e4all_minecraft.servers.browser.statusLabel.error");
            default -> Mirror.translatedString("text.e4all_minecraft.servers.browser.statusLabel.notChecked");
        };
        if (e.isExpired()) {
            statusLabel = Mirror.translatedString("text.e4all_minecraft.servers.browser.statusLabel.expired");
            color = ChatFormatting.RED;
        }
        return Mirror.style(Mirror.literal(statusLabel), color, null, null, null);
    }

    private Component motdLine(GuestServerStore.Entry e, int maxPx) {
        String text;
        if (e.motd != null && !e.motd.isBlank()) {
            text = e.motd.replace('\r', ' ').replace('\n', ' ').trim();
        } else {
            text = e.shortCode ? (e.isExpired()
                    ? Mirror.translatedString("text.e4all_minecraft.servers.browser.line2.codeExpired")
                    : Mirror.translatedString("text.e4all_minecraft.servers.browser.line2.noMotd"))
                    : Mirror.translatedString("text.e4all_minecraft.servers.browser.line2.fullCode");
        }
        return Mirror.style(Mirror.literal(ServerUiHelper.fitText(this.font, text, maxPx)),
                ChatFormatting.GRAY, null, null, null);
    }

    private Component metaLine(GuestServerStore.Entry e, int maxPx) {
        StringBuilder sb = new StringBuilder();
        sb.append(e.displayCode());
        if (e.protocolVersion != null && !e.protocolVersion.isBlank()) {
            sb.append(" · v").append(e.protocolVersion);
        }
        if (e.passwordRequired) {
            sb.append(" · ").append(Mirror.translatedString("text.e4all_minecraft.servers.browser.line2.password"));
        }
        if (e.expiresAtMs > 0) {
            sb.append(" · ").append(isExpiredLabel(e));
        }
        return Mirror.style(Mirror.literal(ServerUiHelper.fitText(this.font, sb.toString(), maxPx)),
                ChatFormatting.DARK_GRAY, null, null, null);
    }

    private static String isExpiredLabel(GuestServerStore.Entry e) {
        if (e.isExpired()) {
            return Mirror.translatedString("text.e4all_minecraft.servers.browser.line2.expired");
        }
        long remainingMs = e.expiresAtMs - System.currentTimeMillis();
        if (remainingMs >= 86_400_000L) {
            long days = Math.max(1L, (remainingMs + 86_399_999L) / 86_400_000L);
            return Mirror.translatedString("text.e4all_minecraft.servers.browser.line2.expiresInDays", days);
        }
        long hours = Math.max(1L, (remainingMs + 3_599_999L) / 3_600_000L);
        return Mirror.translatedString("text.e4all_minecraft.servers.browser.line2.expiresInHours", hours);
    }

    private void updateStatus() {
        if (this.statusWidget != null) {
            Component comp = statusComponent();
            this.statusWidget.setMessage(comp);
            int w = Math.min(this.font.width(comp), this.width);
            this.statusWidget.setWidth(w);
            this.statusWidget.setX(Math.max(0, (this.width - w) / 2));
        }
    }

    private Component statusComponent() {
        String display = statusMessage == null ? "" : statusMessage;
        if (refreshing || joining) {
            display = SPINNER[(int) ((tickCount / 4) % SPINNER.length)] + " " + display;
        }
        return Mirror.style(Mirror.literal(truncate(display, 96)), colorFormatting(statusColor), null, null, null);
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

    private void setStatus(String message, int color) {
        this.statusMessage = message;
        this.statusColor = color;
        updateStatus();
    }

    private void refreshRowsFromStore() {
        this.entries = GuestServerStore.list();
        for (RowRefs refs : this.rows) {
            GuestServerStore.Entry fresh = GuestServerStore.get(refs.entry.id);
            if (fresh == null) continue;
            refs.entry = fresh;
            int textW = Math.max(80, refs.textRightX - refs.labelX);
            Component statusComp = statusBadge(fresh);
            int statusW = this.font.width(statusComp);
            int nameMaxW = Math.max(40, textW - statusW - 6);
            if (refs.nameWidget != null) {
                Component nameComp = nameLine(fresh, nameMaxW);
                refs.nameWidget.setMessage(nameComp);
                refs.nameWidget.setWidth(Math.min(this.font.width(nameComp), nameMaxW));
            }
            if (refs.statusWidget != null) {
                refs.statusWidget.setMessage(statusComp);
                refs.statusWidget.setWidth(statusW);
                refs.statusWidget.setX(Math.max(0, refs.textRightX - statusW));
            }
            if (refs.motdWidget != null) {
                Component motdComp = motdLine(fresh, textW);
                refs.motdWidget.setMessage(motdComp);
                refs.motdWidget.setWidth(Math.min(this.font.width(motdComp), textW));
            }
            if (refs.metaWidget != null) {
                Component metaComp = metaLine(fresh, textW);
                refs.metaWidget.setMessage(metaComp);
                refs.metaWidget.setWidth(Math.min(this.font.width(metaComp), textW));
            }
            if (refs.join != null) refs.join.active = !fresh.isExpired();
        }
    }

    private void deleteEntry(GuestServerStore.Entry entry) {
        if (GuestServerStore.delete(entry.id)) {
            ScreenWidgetHelper.setScreen(new E4AllServersScreen(this.parent, this.page));
        }
    }

    private void refreshAll() {
        if (refreshing) return;
        List<GuestServerStore.Entry> snapshot = GuestServerStore.list();
        if (snapshot.isEmpty()) {
            setStatus(Mirror.translatedString("text.e4all_minecraft.servers.browser.status.noServersToRefresh"), 0xCCCCCC);
            return;
        }
        String inviteUrl;
        try {
            inviteUrl = Config.INSTANCE.inviteCodeServiceUrl.value();
        } catch (Throwable t) {
            inviteUrl = "";
        }
        int timeoutMs = 5000;
        int retries = 2;
        try {
            timeoutMs = Config.INSTANCE.backendRequestTimeoutMs.value();
            retries = Config.INSTANCE.backendMaxRetries.value();
        } catch (Throwable ignored) {}
        final String url = inviteUrl;
        final int fTimeout = timeoutMs;
        final int fRetries = retries;
        refreshing = true;
        setStatus(Mirror.translatedString("text.e4all_minecraft.servers.browser.status.refreshing"), 0x55FFFF);
        CompletableFuture.runAsync(() -> {
            int changed = 0;
            for (GuestServerStore.Entry e : snapshot) {
                if (closed.get()) return;
                GuestServerStore.Entry fresh = GuestServerStore.get(e.id);
                if (fresh == null) continue;
                fresh.lastCheckedAtMs = System.currentTimeMillis();
                if (!fresh.shortCode) {
                    if (fresh.isExpired()) {
                        fresh.lastStatus = "expired";
                        fresh.lastError = Mirror.translatedString("text.e4all_minecraft.servers.browser.error.directExpired");
                    } else {
                        ConnectionCode.Parsed parsed = ConnectionCode.parse(fresh.code);
                        fresh.passwordRequired = parsed.passwordRequired();
                        fresh.lastStatus = fresh.expiresAtMs > 0 && parsed.errorMessage() != null ? "expired" : "direct";
                        fresh.lastError = parsed.errorMessage();
                    }
                    GuestServerStore.update(fresh);
                    changed++;
                    continue;
                }
                if (url == null || url.isBlank()) {
                    fresh.lastStatus = "error";
                    fresh.lastError = Mirror.translatedString("text.e4all_minecraft.servers.browser.error.inviteNotConfigured");
                    GuestServerStore.update(fresh);
                    continue;
                }
                try {
                    BackendClients.InviteCodeClient client = new BackendClients.InviteCodeClient(url, fTimeout, fRetries);
                    BackendClients.ResolvedInvite resolved = client.resolveInviteRecord(fresh.code);
                    E4allJoinScreen.applyResolvedMetadata(client, fresh, resolved, fresh.code);
                    changed++;
                } catch (BackendClients.BackendException be) {
                    if (be.httpStatus() == 410 || be.httpStatus() == 404) {
                        fresh.lastStatus = "expired";
                        fresh.lastError = be.getMessage();
                    } else {
                        fresh.lastStatus = "error";
                        fresh.lastError = be.getMessage();
                    }
                } catch (Throwable t) {
                    fresh.lastStatus = "error";
                    fresh.lastError = t.getMessage() == null ? t.getClass().getSimpleName() : t.getMessage();
                }
                GuestServerStore.update(fresh);
            }
            final int result = changed;
            Minecraft.getInstance().execute(() -> {
                if (closed.get()) return;
                refreshing = false;
                refreshRowsFromStore();
                setStatus(Mirror.translatedString("text.e4all_minecraft.servers.browser.status.refreshed", result), 0x55FF55);
            });
        });
    }

    private void joinEntry(GuestServerStore.Entry snapshot) {
        if (joining) return;
        GuestServerStore.Entry entry = GuestServerStore.get(snapshot.id);
        if (entry == null) return;
        if (!entry.shortCode) {
            ConnectionCode.Parsed parsed = ConnectionCode.parse(entry.code);
            if (parsed.kind() != ConnectionCode.Kind.LONG_DIRECT || parsed.irohTicket() == null) {
                setStatus(Mirror.translatedString("text.e4all_minecraft.servers.browser.error.directInvalid"), 0xFF5555);
                return;
            }
            if (parsed.errorMessage() != null) {
                entry.lastStatus = "expired";
                entry.lastError = parsed.errorMessage();
                GuestServerStore.update(entry);
                refreshRowsFromStore();
                setStatus(parsed.errorMessage(), 0xFF5555);
                return;
            }
            if (entry.expiresAtMs > 0 && System.currentTimeMillis() >= entry.expiresAtMs) {
                entry.lastStatus = "expired";
                GuestServerStore.update(entry);
                refreshRowsFromStore();
                setStatus(Mirror.translatedString("text.e4all_minecraft.servers.browser.error.directExpired"), 0xFF5555);
                return;
            }
            if (!parsed.candidates().isEmpty()) {
                link.e4all.p2p.ConnectionDiagnostics.recordHostCandidates(parsed.irohTicket(), parsed.candidates());
            }
            if (entry.passwordRequired || parsed.passwordRequired()) {
                ScreenWidgetHelper.setScreen(new ServerPasswordScreen(
                        this, parsed.irohTicket(), parsed.sessionId(), entry.displayName(), entry.displayCode(),
                        entry.motd, entry.lastStatus));
                return;
            }
            startConnect(parsed.irohTicket(), entry.displayName(), parsed.sessionId());
            return;
        }

        String inviteUrl;
        try {
            inviteUrl = Config.INSTANCE.inviteCodeServiceUrl.value();
        } catch (Throwable t) {
            inviteUrl = "";
        }
        if (inviteUrl == null || inviteUrl.isBlank()) {
            setStatus(Mirror.translatedString("text.e4all_minecraft.servers.browser.error.shortUnavailable"), 0xFF5555);
            return;
        }
        int timeoutMs = 5000;
        int retries = 2;
        try {
            timeoutMs = Config.INSTANCE.backendRequestTimeoutMs.value();
            retries = Config.INSTANCE.backendMaxRetries.value();
        } catch (Throwable ignored) {}
        final String url = inviteUrl;
        final int fTimeout = timeoutMs;
        final int fRetries = retries;
        joining = true;
        setStatus(Mirror.translatedString("text.e4all_minecraft.servers.browser.status.lookingUp", entry.code), 0x55FFFF);
        final String entryId = entry.id;
        CompletableFuture.runAsync(() -> {
            try {
                BackendClients.InviteCodeClient client = new BackendClients.InviteCodeClient(url, fTimeout, fRetries);
                BackendClients.ResolvedInvite resolvedInvite = client.resolveInviteRecord(entry.code);
                GuestServerStore.Entry fresh = GuestServerStore.get(entryId);
                if (fresh == null) fresh = entry;
                E4allJoinScreen.applyResolvedMetadata(client, fresh, resolvedInvite, fresh.code);
                GuestServerStore.update(fresh);
                if (!resolvedInvite.usable()) {
                    String msg = resolvedInvite.offline()
                            ? Mirror.translatedString("text.e4all_minecraft.servers.browser.status.offlineSaved")
                            : Mirror.translatedString("text.e4all_minecraft.servers.browser.error.inviteNotActive");
                    Minecraft.getInstance().execute(() -> {
                        if (closed.get()) return;
                        joining = false;
                        refreshRowsFromStore();
                        setStatus(msg, 0xFFAA00);
                    });
                    return;
                }
                ConnectionCode.Parsed resolved = ConnectionCode.parse(resolvedInvite.invite());
                if (resolved.kind() != ConnectionCode.Kind.LONG_DIRECT || resolved.irohTicket() == null) {
                    throw new IllegalStateException(
                            Mirror.translatedString("text.e4all_minecraft.servers.browser.error.resolveFailed"));
                }
                String ticket = resolved.irohTicket();
                if (!resolved.candidates().isEmpty()) {
                    ConnectionDiagnostics.recordHostCandidates(ticket, resolved.candidates());
                }
                if (closed.get()) return;
                boolean needsPassword = resolvedInvite.metadata().passwordRequired() || resolved.passwordRequired();
                String rawSessionId = resolvedInvite.sessionId();
                String sessionId = (rawSessionId == null || rawSessionId.isBlank())
                        ? resolved.sessionId() : rawSessionId;
                String displayName = fresh.displayName();
                String codeLabel = fresh.displayCode();
                String motd = fresh.motd;
                String statusLabel = fresh.lastStatus;
                Minecraft.getInstance().execute(() -> {
                    if (closed.get()) return;
                    joining = false;
                    refreshRowsFromStore();
                    if (needsPassword) {
                        ScreenWidgetHelper.setScreen(new ServerPasswordScreen(
                                this, ticket, sessionId, displayName, codeLabel, motd, statusLabel));
                    } else {
                        startConnect(ticket, displayName, sessionId);
                    }
                });
            } catch (BackendClients.BackendException be) {
                final String errorMessage;
                final boolean expired = be.httpStatus() == 410 || be.httpStatus() == 404;
                GuestServerStore.Entry fresh = GuestServerStore.get(entryId);
                if (fresh != null) {
                    fresh.lastStatus = expired ? "expired" : "error";
                    fresh.lastError = be.getMessage();
                    fresh.lastCheckedAtMs = System.currentTimeMillis();
                    GuestServerStore.update(fresh);
                }
                if (expired) {
                    errorMessage = Mirror.translatedString("text.e4all_minecraft.servers.browser.error.expiredOrNotFound");
                } else {
                    errorMessage = be.getMessage() != null ? be.getMessage()
                            : Mirror.translatedString("text.e4all_minecraft.servers.browser.error.inviteLookupFailed");
                }
                Minecraft.getInstance().execute(() -> {
                    if (closed.get()) return;
                    joining = false;
                    refreshRowsFromStore();
                    setStatus(errorMessage, 0xFF5555);
                });
            } catch (Throwable t) {
                String msg = t.getMessage() != null ? t.getMessage() : t.getClass().getSimpleName();
                Minecraft.getInstance().execute(() -> {
                    if (closed.get()) return;
                    joining = false;
                    refreshRowsFromStore();
                    setStatus(Mirror.translatedString("text.e4all_minecraft.servers.browser.error.couldNotJoin", msg), 0xFF5555);
                });
            }
        });
    }

    private void startConnect(String ticket, String displayName, String sessionId) {
        setStatus(Mirror.translatedString("text.e4all_minecraft.servers.join.status.directConnecting"), 0x55FFFF);
        GuestJoinController controller = new GuestJoinController(
                this,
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
                            setStatus(Mirror.translatedString(
                                    "text.e4all_minecraft.servers.join.status.cancelled"), 0xFFAA00);
                        } else if (!outcome.success()) {
                            JoinStateMachine.FailureKind failure = outcome.failure();
                            String message = failure == JoinStateMachine.FailureKind.START_FAILURE
                                    ? Mirror.translatedString("text.e4all_minecraft.servers.browser.error.couldNotStart")
                                    : (failure == JoinStateMachine.FailureKind.INCOMPATIBLE
                                            ? Mirror.translatedString("text.e4all_minecraft.servers.join.error.incompatible")
                                            : Mirror.translatedString("text.e4all_minecraft.servers.join.error.connectFailed"));
                            setStatus(message, 0xFF5555);
                        }
                    }
                },
                r -> Minecraft.getInstance().execute(r));
        this.joinController = controller;
        controller.start();
    }

    private static String truncate(String s, int max) {
        if (s == null) return "";
        String clean = s.replace('\r', ' ').replace('\n', ' ');
        return clean.length() <= max ? clean : clean.substring(0, Math.max(0, max - 3)) + "...";
    }

    @Override
    public void tick() {
        super.tick();
        this.tickCount++;
        if (refreshing || joining) {
            updateStatus();
        }
    }

    @Override
    public void removed() {
        super.removed();
        this.closed.set(true);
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
