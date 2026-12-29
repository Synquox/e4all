package link.e4all;

import io.netty.bootstrap.ServerBootstrap;
import io.netty.channel.ChannelFuture;
import io.netty.channel.ChannelHandler;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelInboundHandlerAdapter;
import io.netty.channel.EventLoopGroup;
import link.e4all.auth.PasswordAuthGate;
import link.e4all.dialtone.DialtoneAddress;
import link.e4all.dialtone.DialtoneServerChannel;
import link.e4all.natives.BundledNatives;
import link.e4all.p2p.BackendClients;
import link.e4all.p2p.ConnectionCode;
import link.e4all.p2p.DirectAddressDiscovery;
import link.e4all.p2p.DirectCandidate;
import link.e4all.p2p.HolePunchCoordinator;
import link.e4all.p2p.PortMapper;
import link.e4all.p2p.StunClient;
import link.e4all.servers.HostCodeStore;
import link.e4all.servers.HostSettingsStore;
import link.e4all.servers.PasswordProfileStore;
import link.e4all.servers.ServerPaths;
import link.e4mc.iroh.Endpoint;
import net.minecraft.ChatFormatting;
import net.minecraft.network.chat.Component;
import net.minecraft.server.MinecraftServer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.net.InetSocketAddress;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

public class QuiclimeSession {
    private static final Logger LOGGER = LoggerFactory.getLogger(E4allClient.MOD_ID);
    private static final long STOP_WATCHDOG_MS = 5000L;
    private static final int LEASE_SECONDS = 43_200; // 12 hours
    private static final long HEARTBEAT_INTERVAL_SECONDS = 36_000L; // 10 hours
    private static final long heartbeatFailureBackoffMs = 5_000L;
    private static final long INVITE_CHANNEL_WAIT_MS = 2500L;
    private static final int MAX_INVITE_CODE_COLLISION_RETRIES = 3;

    final ChannelHandler handler;
    final EventLoopGroup group;

    private final MinecraftServer ownerServer;
    private final int localPort;

    public volatile State state = State.STARTING;
    public volatile Throwable failureCause = null;
    public volatile String assignedDomain = null;

    public enum State {
        STARTING,
        STARTED,
        UNHEALTHY,
        STOPPING,
        STOPPED
    }

    public enum ShortInviteRequestResult {
        STARTED,
        ALREADY_EXISTS,
        IN_PROGRESS,
        NOT_READY,
        NOT_CONFIGURED,
        STOPPED
    }

    private volatile DialtoneServerChannel dialtoneChannel;
    private volatile String cachedTicket;
    private volatile long longCodeCreatedAtMs = 0L;
    private volatile List<DirectCandidate> discoveredCandidates = List.of();
    private volatile String shortInviteCode;
    private volatile String shortInviteDeleteToken;
    private volatile long shortInviteExpiresAtMs = 0L;
    private volatile String signalingSessionId;
    private volatile HolePunchCoordinator.HostHandle holePunchHandle;
    private final CompletableFuture<Void> stopFuture = new CompletableFuture<>();
    private final AtomicBoolean stopInitiated = new AtomicBoolean(false);
    private final AtomicBoolean shareCodeAnnounced = new AtomicBoolean(false);
    private final AtomicBoolean signalingInitialized = new AtomicBoolean(false);
    private final AtomicBoolean shortInviteRequestInFlight = new AtomicBoolean(false);
    private final ScheduledExecutorService backendExecutor = Executors.newSingleThreadScheduledExecutor(r -> {
        Thread t = new Thread(r, "e4all-invite-backend");
        t.setDaemon(true);
        return t;
    });

    private volatile HostSettingsStore.Settings hostSettings = new HostSettingsStore.Settings();
    private volatile boolean savedMode = false;
    private volatile PasswordAuthGate passwordAuthGate = null;
    private volatile BackendClients.ServerMetadata publicMetadata = BackendClients.ServerMetadata.empty();
    private volatile String publishedInviteCode;
    private volatile boolean inviteOriginWs;
    private volatile ScheduledFuture<?> heartbeatFuture;
    private volatile long lastHeartbeatFailureMs = 0L;

    public QuiclimeSession(ChannelHandler handler, EventLoopGroup group) {
        this(handler, group, null, 0);
    }

    public QuiclimeSession(ChannelHandler handler, EventLoopGroup group, MinecraftServer ownerServer) {
        this(handler, group, ownerServer, 0);
    }

    public QuiclimeSession(ChannelHandler handler, EventLoopGroup group, MinecraftServer ownerServer, int localPort) {
        this.handler = handler;
        this.group = group;
        this.ownerServer = ownerServer;
        this.localPort = localPort;
    }

    public int localPort() {
        if (localPort > 0) {
            return localPort;
        }
        if (ownerServer != null) {
            try {
                int p = ownerServer.getPort();
                if (p > 0) return p;
            } catch (Throwable ignored) {}
        }
        if (Agnos.isClient()) {
            try {
                net.minecraft.client.Minecraft mc = (net.minecraft.client.Minecraft) Mirror.getMinecraft();
                if (mc != null && mc.getSingleplayerServer() != null) {
                    int p = mc.getSingleplayerServer().getPort();
                    if (p > 0) return p;
                }
            } catch (Throwable ignored) {}
        }
        return 0;
    }

    public MinecraftServer ownerServer() {
        return ownerServer;
    }

    public boolean ownsServer(MinecraftServer server) {
        return server != null && server == ownerServer;
    }

    public boolean isSavedMode() {
        return savedMode;
    }

    public boolean isPasswordRequired() {
        return passwordAuthGate != null;
    }

    public void startAsync() {
        var thread = new Thread(this::start, "e4all_direct-init");
        thread.setDaemon(true);
        thread.start();
    }

    private static int configInt(int fallback, java.util.function.IntSupplier getter) {
        try {
            return getter.getAsInt();
        } catch (Throwable t) {
            return fallback;
        }
    }

    private void loadHostSettings() {
        HostSettingsStore.Settings settings = HostSettingsStore.load();
        this.hostSettings = settings;
        this.savedMode = settings.isSavedMode();
        PasswordAuthGate gate = resolvePasswordGate(settings);
        this.passwordAuthGate = gate;
        this.publicMetadata = buildMetadata(settings, gate != null);
    }

    private static PasswordAuthGate resolvePasswordGate(HostSettingsStore.Settings settings) {
        String profileId = settings == null ? null : settings.passwordProfileId;
        if (profileId == null || profileId.isBlank()) {
            return null;
        }
        PasswordProfileStore.Profile profile = PasswordProfileStore.get(profileId);
        if (profile == null) {
            throw new IllegalArgumentException(Mirror.translatedString(
                    "text.e4all_minecraft.servers.settings.error.profileMissing"));
        }
        if (profile.isExpired()) {
            throw new IllegalArgumentException(Mirror.translatedString(
                    "text.e4all_minecraft.servers.settings.error.profileExpired"));
        }
        char[] secret = profile.resolveSecret();
        if (secret == null || secret.length == 0) {
            throw new IllegalArgumentException(Mirror.translatedString(
                    "text.e4all_minecraft.servers.settings.error.secretReentry"));
        }
        try {
            return new PasswordAuthGate(secret, profile.expiresAtMs);
        } finally {
            Arrays.fill(secret, '\0');
        }
    }

    private static BackendClients.ServerMetadata buildMetadata(HostSettingsStore.Settings settings, boolean passwordRequired) {
        String motd = ServerPaths.sanitizeMotd(settings == null ? "" : settings.motd);
        String protocol = settings == null ? "" : ServerPaths.sanitizeDisplayName(settings.protocolVersion, 64, "");
        if (protocol.isBlank()) {
            protocol = HostSettingsStore.runtimeProtocolVersion();
        }
        return new BackendClients.ServerMetadata(motd, protocol, passwordRequired);
    }

    public void start() {
        try {
            if (stopInitiated.get()) {
                return;
            }
            if (!BundledNatives.isLoaded()) {
                throw new UnsupportedOperationException(
                        "Bundled iroh native library is not loaded (" + BundledNatives.lastError() + "). Run /e4all doctor for details.");
            }
            if (!Config.INSTANCE.dialtoneHostEnabled.value()) {
                throw new IllegalStateException("Direct P2P hosting is disabled in config (dialtoneHostEnabled=false).");
            }
            loadHostSettings();

            int effectivePort = localPort();
            DirectAddressDiscovery.Report discovery = DirectAddressDiscovery.discover(effectivePort > 0 ? effectivePort : 25565);
            List<DirectCandidate> gathered = new ArrayList<>(discovery.candidates());

            try {
                List<StunClient.StunServer> stunServers = StunClient.parseServerList(Config.INSTANCE.stunServers.value());
                if (!stunServers.isEmpty()) {
                    DirectCandidate reflexive = StunClient.discoverReflexive(stunServers, 2000);
                    if (reflexive != null) {
                        gathered.add(reflexive);
                        LOGGER.info("e4all: STUN discovered reflexive candidate: {}", reflexive.formatCompact());
                    } else {
                        LOGGER.debug("e4all: STUN unavailable or timed out (continuing with local/IPv6 candidates)");
                    }
                }
            } catch (Throwable t) {
                LOGGER.debug("e4all: STUN discovery skipped: {}", t.getMessage());
            }

            if (effectivePort > 0 && (Config.INSTANCE.enablePcp.value()
                    || Config.INSTANCE.enableNatPmp.value()
                    || Config.INSTANCE.enableUpnp.value())) {
                try {
                    PortMapper.MappingResult mapping = PortMapper.tryMapUdp(
                            null,
                            effectivePort,
                            3600,
                            Config.INSTANCE.enablePcp.value(),
                            Config.INSTANCE.enableNatPmp.value(),
                            Config.INSTANCE.enableUpnp.value(),
                            1000);
                    if (mapping.isSuccess()) {
                        gathered.add(mapping.externalCandidate());
                        LOGGER.info("e4all: automatic UDP port mapping active: {}", mapping.message());
                    } else {
                        LOGGER.debug("e4all: {}", mapping.message());
                    }
                } catch (Throwable t) {
                    LOGGER.debug("e4all: port mapping skipped: {}", t.getMessage());
                }
            }

            this.discoveredCandidates = List.copyOf(gathered);
            boolean hasInternetCandidate = gathered.stream()
                    .anyMatch(c -> c.type() != DirectCandidate.CandidateType.LAN && !c.isTicket());
            if (!hasInternetCandidate) {
                LOGGER.warn("e4all: no global IPv6, public IPv4, STUN-reflexive, or port-mapped address detected ({}; directCandidates={}). "
                        + "Direct joins over the internet may fail under CGNAT/symmetric NAT/strict firewall; no relay fallback exists.",
                        discovery.summary(), gathered.size());
            } else {
                LOGGER.info("e4all: direct address candidate(s) ready ({}; directCandidates={}) - embedded into Long Connection Code",
                        discovery.summary(), gathered.size());
            }

            ServerBootstrap b = new ServerBootstrap();
            b.group(group)
                    .channel(DialtoneServerChannel.class)
                    .handler(new ChannelInboundHandlerAdapter() {
                        @Override
                        public void userEventTriggered(ChannelHandlerContext ctx, Object evt) {
                            if (evt instanceof DialtoneAddress dialtoneAddress) {
                                onDirectTicket(dialtoneAddress.actualAddress);
                            }
                            ctx.fireUserEventTriggered(evt);
                        }

                        @Override
                        public void exceptionCaught(ChannelHandlerContext ctx, Throwable cause) {
                            LOGGER.warn("e4all: direct P2P listener error", cause);
                        }
                    })
                    .childHandler(handler);

            ChannelFuture bindFuture = b.bind(new InetSocketAddress(0));
            bindFuture.addListener((ChannelFuture f) -> {
                if (!f.isSuccess()) {
                    failWithDiagnostics(f.cause());
                    return;
                }
                if (!(f.channel() instanceof DialtoneServerChannel dsc)) {
                    failWithDiagnostics(new IllegalStateException("Expected DialtoneServerChannel, got " + f.channel().getClass().getName()));
                    return;
                }
                if (stopInitiated.get()) {
                    dsc.close();
                    return;
                }
                this.dialtoneChannel = dsc;
                dsc.setHostPasswordGateSupplier(() -> this.passwordAuthGate);
                LOGGER.info("e4all: direct-only iroh endpoint bound (relays disabled)");

                try {
                    Endpoint endpoint = dsc.getEndpoint();
                    if (endpoint != null) {
                        String initial = endpoint.address();
                        if (initial != null && !initial.isBlank()) {
                            onDirectTicket(initial);
                        }
                        endpoint.waitOnline().whenComplete((ticket, err) -> {
                            if (stopInitiated.get()) return;
                            if (err != null) {
                                if (cachedTicket == null) {
                                    failWithDiagnostics(err);
                                } else {
                                    LOGGER.debug("e4all: waitOnline ended after initial direct ticket", err);
                                }
                                return;
                            }
                            if (ticket != null && !ticket.isBlank()) {
                                onDirectTicket(ticket);
                            }
                        });
                    }
                } catch (Throwable t) {
                    if (cachedTicket == null) {
                        failWithDiagnostics(t);
                    }
                }
            });
        } catch (Throwable e) {
            failWithDiagnostics(e);
        }
    }

    private String encodeShareCode(String ticket) {
        if (longCodeCreatedAtMs <= 0L) {
            longCodeCreatedAtMs = System.currentTimeMillis();
        }
        String advertisedSessionId = hasSignalingServiceUrl() ? this.signalingSessionId : null;
        return ConnectionCode.encodeLongCode(
                ticket,
                discoveredCandidates,
                longCodeCreatedAtMs,
                passwordAuthGate != null,
                advertisedSessionId
        );
    }

    private static boolean hasSignalingServiceUrl() {
        try {
            String url = Config.INSTANCE.signalingServiceUrl.value();
            return url != null && !url.isBlank();
        } catch (Throwable ignored) {
            return false;
        }
    }

    private void onDirectTicket(String rawTicket) {
        if (stopInitiated.get() || rawTicket == null || rawTicket.isBlank()) {
            return;
        }
        String sanitized = rawTicket.trim();
        try {
            String candidate = Endpoint.sanitizeTicket(sanitized);
            if (candidate != null && !candidate.isBlank()) {
                sanitized = candidate.trim();
            }
        } catch (Throwable t) {
            LOGGER.warn("e4all: sanitizeTicket failed, using raw ticket", t);
        }
        if (sanitized.equals(cachedTicket)) {
            return;
        }
        cachedTicket = sanitized;

        boolean first = signalingInitialized.compareAndSet(false, true);
        if (first) {
            this.signalingSessionId = generateSessionId();
        }

        String shareCode = encodeShareCode(sanitized);
        assignedDomain = shareCode;
        state = State.STARTED;

        if (first) {
            publishHostCandidatesAsync(this.signalingSessionId, discoveredCandidates);
        }

        if (shareCodeAnnounced.compareAndSet(false, true)) {
            LOGGER.info("e4all: direct P2P session started; Long Connection Code issued (length={}, candidates={})",
                    shareCode.length(), discoveredCandidates.size());
            notifyShareCode(shareCode);
            if (first) {
                maybeAutoRequestShortInvite();
            }
        } else {
            LOGGER.info("e4all: direct P2P Long Connection Code updated (length={}, candidates={})",
                    shareCode.length(), discoveredCandidates.size());
        }
        if (!first) {
            updateInviteTicketAsync(shareCode, this.signalingSessionId);
        }
    }

    private static String generateSessionId() {
        byte[] bytes = new byte[12];
        new java.security.SecureRandom().nextBytes(bytes);
        return "e4a_" + java.util.Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
    }

    private static int inviteTimeoutMs() {
        try {
            return Config.INSTANCE.backendRequestTimeoutMs.value();
        } catch (Throwable ignored) {
            return 5000;
        }
    }

    private static int inviteMaxRetries() {
        try {
            return Config.INSTANCE.backendMaxRetries.value();
        } catch (Throwable ignored) {
            return 2;
        }
    }

    private static String inviteServiceUrl() {
        try {
            String url = Config.INSTANCE.inviteCodeServiceUrl.value();
            return url == null || url.isBlank() ? null : url;
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static boolean debugLogging() {
        try {
            return Config.INSTANCE.debugLogging.value();
        } catch (Throwable ignored) {
            return false;
        }
    }

    private static BackendClients.InviteCodeClient newInviteClient(String url) {
        return new BackendClients.InviteCodeClient(url, inviteTimeoutMs(), inviteMaxRetries());
    }

    private static int sessionInviteTtlSeconds() {
        try {
            return Config.INSTANCE.inviteCodeTtlSeconds.value();
        } catch (Throwable ignored) {
            return 3600;
        }
    }

    private void maybeAutoRequestShortInvite() {
        if (!this.savedMode || this.shortInviteCode != null) {
            return;
        }
        ShortInviteRequestResult result = requestShortInviteAsync();
        if (result != ShortInviteRequestResult.STARTED
                && result != ShortInviteRequestResult.ALREADY_EXISTS
                && result != ShortInviteRequestResult.IN_PROGRESS) {
            LOGGER.debug("e4all: automatic short invite code request skipped ({})", result);
        }
    }

    public ShortInviteRequestResult requestShortInviteAsync() {
        if (stopInitiated.get()) {
            return ShortInviteRequestResult.STOPPED;
        }
        String existing = this.shortInviteCode;
        if (existing != null) {
            notifyShortInviteAnnounced(existing, this.savedMode, this.shortInviteExpiresAtMs);
            return ShortInviteRequestResult.ALREADY_EXISTS;
        }
        String longCode = this.assignedDomain;
        String sessionId = this.signalingSessionId;
        if (longCode == null || longCode.isBlank() || sessionId == null) {
            return ShortInviteRequestResult.NOT_READY;
        }
        if (inviteServiceUrl() == null) {
            return ShortInviteRequestResult.NOT_CONFIGURED;
        }
        if (!shortInviteRequestInFlight.compareAndSet(false, true)) {
            return ShortInviteRequestResult.IN_PROGRESS;
        }
        try {
            backendExecutor.execute(() -> registerShortInviteTask(longCode, sessionId));
        } catch (Throwable t) {
            shortInviteRequestInFlight.set(false);
            LOGGER.warn("e4all: could not schedule short invite code generation: {}", describeError(t));
            return ShortInviteRequestResult.STOPPED;
        }
        return ShortInviteRequestResult.STARTED;
    }

    private HolePunchCoordinator.HostHandle awaitInviteHostHandle() {
        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(INVITE_CHANNEL_WAIT_MS);
        while (!stopInitiated.get()) {
            HolePunchCoordinator.HostHandle handle = this.holePunchHandle;
            if (handle != null) {
                long remainingNanos = deadline - System.nanoTime();
                long remainingMs = remainingNanos <= 0L
                        ? 0L
                        : Math.max(1L, TimeUnit.NANOSECONDS.toMillis(remainingNanos));
                return handle.awaitInviteReady(remainingMs) ? handle : null;
            }
            long remainingNanos = deadline - System.nanoTime();
            if (remainingNanos <= 0L) {
                return null;
            }
            try {
                Thread.sleep(Math.min(25L, Math.max(1L, TimeUnit.NANOSECONDS.toMillis(remainingNanos))));
            } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
                return null;
            }
        }
        return null;
    }

    private static BackendClients.BackendException inviteFrameFailure(
            HolePunchCoordinator.InviteFrameException ife,
            String fallbackMessage
    ) {
        String code = ife.errorCode() == null || ife.errorCode().isBlank() ? "invite_error" : ife.errorCode();
        String message = ife.getMessage() == null || ife.getMessage().isBlank() ? fallbackMessage : ife.getMessage();
        return new BackendClients.BackendException(ife.status(), code, message);
    }

    private void registerShortInviteTask(String longCode, String sessionId) {
        try {
            if (stopInitiated.get()) {
                return;
            }
            String url = inviteServiceUrl();
            if (url == null) {
                return;
            }
            BackendClients.InviteCodeClient client = newInviteClient(url);
            BackendClients.ServerMetadata metadata = this.publicMetadata;
            HostSettingsStore.Settings settings = this.hostSettings;
            boolean dbg = debugLogging();
            boolean saved = this.savedMode;
            String reuseCode = saved ? settings.reuseSavedCode : null;
            HolePunchCoordinator.HostHandle wsHandle = awaitInviteHostHandle();
            String createdCode = null;
            String deleteToken = null;
            long expiresAtMs = 0L;
            long createdAtMs = 0L;
            boolean bound = false;
            boolean originWs = false;
            try {
                if (reuseCode != null) {
                    HostCodeStore.SavedCode savedRecord = HostCodeStore.get(reuseCode);
                    String token = HostCodeStore.getDeleteToken(reuseCode);
                    if (savedRecord != null && token != null && !savedRecord.isExpired()) {
                        try {
                            BackendClients.ResolvedInvite boundInvite = null;
                            boolean bindViaWs = false;
                            if (wsHandle != null) {
                                try {
                                    boundInvite = wsHandle.bindInvite(
                                            reuseCode, token, longCode, sessionId, metadata, LEASE_SECONDS);
                                    bindViaWs = true;
                                } catch (HolePunchCoordinator.InviteFramesUnsupportedException ue) {
                                    wsHandle = null;
                                } catch (HolePunchCoordinator.InviteFrameException ife) {
                                    throw inviteFrameFailure(ife, "Invite-Code server rejected the saved-code bind.");
                                }
                            }
                            if (boundInvite == null) {
                                boundInvite = client.bindSession(
                                        reuseCode, token, longCode, sessionId, metadata, LEASE_SECONDS);
                            }
                            createdCode = reuseCode;
                            deleteToken = token;
                            expiresAtMs = boundInvite.expiresAtMs();
                            createdAtMs = boundInvite.createdAtMs();
                            bound = true;
                            originWs = bindViaWs;
                            HostCodeStore.update(reuseCode,
                                    boundInvite.createdAtMs() > 0 ? boundInvite.createdAtMs() : savedRecord.createdAtMs,
                                    boundInvite.expiresAtMs() > 0 ? boundInvite.expiresAtMs() : savedRecord.expiresAtMs);
                        } catch (BackendClients.BackendException be) {
                            if (be.httpStatus() == 410 || be.httpStatus() == 404) {
                                LOGGER.warn("e4all: saved invite code '{}' is expired or missing on the server; issuing a new saved code.", reuseCode);
                                HostCodeStore.remove(reuseCode);
                                reuseCode = null;
                            } else {
                                throw be;
                            }
                        }
                    } else {
                        if (savedRecord != null && savedRecord.isExpired()) {
                            LOGGER.warn("e4all: saved invite code '{}' has expired locally; issuing a new saved code.", reuseCode);
                            HostCodeStore.remove(reuseCode);
                        }
                        reuseCode = null;
                    }
                }
                if (!bound) {
                    int ttlSeconds = saved
                            ? Math.max(60, Math.min(PasswordProfileStore.clampDays(settings.savedTtlDays) * 86_400, 30 * 86_400))
                            : sessionInviteTtlSeconds();
                    String mode = saved ? "saved" : "session";
                    BackendClients.CreatedInvite created = null;
                    for (int attempt = 0; attempt < MAX_INVITE_CODE_COLLISION_RETRIES && created == null; attempt++) {
                        String candidateCode = ConnectionCode.generateShortCode();
                        String candidateToken = ConnectionCode.generateDeleteToken();
                        String requestId = ConnectionCode.generateRequestId();
                        if (wsHandle != null) {
                            try {
                                created = wsHandle.createInvite(
                                        longCode, sessionId, ttlSeconds, mode, metadata, LEASE_SECONDS,
                                        candidateCode, candidateToken, requestId);
                                originWs = true;
                            } catch (HolePunchCoordinator.InviteFramesUnsupportedException ue) {
                                wsHandle = null;
                            } catch (HolePunchCoordinator.InviteFrameException ife) {
                                if ("code_collision".equals(ife.errorCode())
                                        && attempt + 1 < MAX_INVITE_CODE_COLLISION_RETRIES) {
                                    continue;
                                }
                                throw inviteFrameFailure(ife, "Invite-Code server rejected invite creation.");
                            }
                        }
                        if (created == null) {
                            try {
                                created = client.createInviteRecord(
                                        longCode, sessionId, ttlSeconds, mode, metadata, LEASE_SECONDS,
                                        candidateCode, candidateToken, requestId);
                                originWs = false;
                            } catch (BackendClients.BackendException be) {
                                if ("code_collision".equals(be.errorCode())
                                        && attempt + 1 < MAX_INVITE_CODE_COLLISION_RETRIES) {
                                    continue;
                                }
                                throw be;
                            }
                        }
                    }
                    if (created == null) {
                        throw new BackendClients.BackendException(503, "code_generation_exhausted",
                                "Could not allocate a unique Short Invite Code.");
                    }
                    createdCode = created.code();
                    deleteToken = created.deleteToken() != null ? created.deleteToken() : null;
                    expiresAtMs = created.expiresAtMs();
                    createdAtMs = System.currentTimeMillis();
                    if (saved) {
                        HostCodeStore.save(createdCode, createdAtMs, expiresAtMs, deleteToken);
                    }
                }
                if (createdCode == null || deleteToken == null) {
                    return;
                }
                this.shortInviteCode = createdCode;
                this.shortInviteDeleteToken = deleteToken;
                this.shortInviteExpiresAtMs = expiresAtMs;
                this.publishedInviteCode = longCode;
                this.inviteOriginWs = originWs;
                DialtoneTicketCache.invalidate(createdCode);
                if (saved) {
                    try {
                        HostSettingsStore.Settings latest = HostSettingsStore.load();
                        latest.reuseSavedCode = createdCode;
                        HostSettingsStore.save(latest);
                    } catch (Throwable t) {
                        LOGGER.debug("e4all: could not persist reused saved code selection: {}", t.getMessage());
                    }
                }
                if (stopInitiated.get()) {
                    // already stopped while registering, leave fields so cleanup kills this code
                    return;
                }
                if (dbg) {
                    LOGGER.debug("e4all: invite code registered (mode={}, ttl={}s, boundExisting={})",
                            saved ? "saved" : "session", sessionInviteTtlSeconds(), bound);
                }
                LOGGER.info("e4all: registered optional short invite code '{}' (mode={}, game data remains direct P2P)",
                        createdCode, saved ? "saved" : "session");
                notifyShortInviteAnnounced(createdCode, saved, expiresAtMs);
                startHeartbeat();
                String latestLongCode = this.assignedDomain;
                if (latestLongCode != null && !latestLongCode.isBlank()
                        && !latestLongCode.equals(longCode) && !stopInitiated.get()) {
                    updateInviteTicketAsync(latestLongCode, sessionId);
                }
            } catch (Throwable t) {
                LOGGER.warn("e4all: optional Invite-Code server unavailable ({}); Long Connection Code still works offline.", t.getMessage());
                if (!stopInitiated.get() && this.shortInviteCode == null) {
                    notifyShortInviteFailed(t);
                }
            }
        } finally {
            shortInviteRequestInFlight.set(false);
        }
    }

    private void notifyShortInviteFailed(Throwable t) {
        if (!Agnos.isClient()) {
            return;
        }
        try {
            String message = t == null
                    ? Mirror.translatedString("text.e4all_minecraft.shortInvite.unknownError")
                    : (t.getMessage() == null || t.getMessage().isBlank() ? t.getClass().getSimpleName() : t.getMessage());
            Component prefix = Mirror.style(Mirror.literal("[e4all]"), ChatFormatting.GOLD, null, null, null);
            Component retry = Mirror.style(
                    Mirror.translatable("text.e4all_minecraft.shortInvite.retry"),
                    ChatFormatting.AQUA,
                    Boolean.TRUE,
                    Mirror.runCommand("/e4all invite"),
                    Mirror.showText(Mirror.translatable("text.e4all_minecraft.shortInvite.promptHover"))
            );
            Mirror.addMessage(Mirror.append(
                    Mirror.append(prefix, Mirror.append(Mirror.literal(" "),
                            Mirror.translatable("text.e4all_minecraft.shortInvite.failed", message))),
                    Mirror.append(Mirror.literal(" "), retry)));
        } catch (Throwable ex) {
            LOGGER.debug("e4all: could not send short invite failure chat message", ex);
        }
    }

    private void updateInviteTicketAsync(String longCode, String sessionId) {
        if (longCode == null || longCode.equals(publishedInviteCode) || this.shortInviteCode == null) {
            return;
        }
        backendExecutor.execute(() -> {
            if (stopInitiated.get()) {
                return;
            }
            String code = this.shortInviteCode;
            String token = this.shortInviteDeleteToken;
            String url = inviteServiceUrl();
            if (code == null || token == null || url == null) {
                return;
            }
            try {
                BackendClients.ResolvedInvite bound = null;
                boolean bindViaWs = false;
                HolePunchCoordinator.HostHandle handle = this.holePunchHandle;
                if (handle != null && handle.awaitInviteReady(500L)) {
                    try {
                        bound = handle.bindInvite(code, token, longCode, sessionId, this.publicMetadata, LEASE_SECONDS);
                        bindViaWs = true;
                    } catch (HolePunchCoordinator.InviteFramesUnsupportedException ignored) {
                        bound = null;
                    } catch (HolePunchCoordinator.InviteFrameException ife) {
                        throw inviteFrameFailure(ife, "Invite-Code server rejected saved-code rebind.");
                    }
                }
                if (bound == null) {
                    BackendClients.InviteCodeClient client = newInviteClient(url);
                    bound = client.bindSession(code, token, longCode, sessionId, this.publicMetadata, LEASE_SECONDS);
                    bindViaWs = false;
                }
                if (bindViaWs) {
                    this.inviteOriginWs = true;
                }
                this.publishedInviteCode = longCode;
                DialtoneTicketCache.invalidate(code);
                if (this.savedMode && bound.expiresAtMs() > 0) {
                    HostCodeStore.update(code,
                            bound.createdAtMs() > 0 ? bound.createdAtMs() : 0L,
                            bound.expiresAtMs());
                }
                LOGGER.info("e4all: short invite code '{}' rebound to updated direct session", code);
            } catch (Throwable t) {
                LOGGER.warn("e4all: could not update short invite code '{}' for a new direct ticket: {}", code, t.getMessage());
            }
        });
    }

    public void applyPublishedSettings() {
        HostSettingsStore.Settings latest = HostSettingsStore.load();
        PasswordAuthGate newGate = resolvePasswordGate(latest);
        PasswordAuthGate oldGate;
        String longCodeToPublish = null;
        boolean longCodeChanged = false;
        synchronized (this) {
            this.hostSettings = latest;
            this.savedMode = latest.isSavedMode();
            oldGate = this.passwordAuthGate;
            this.passwordAuthGate = newGate;
            this.publicMetadata = buildMetadata(latest, newGate != null);
            if (this.cachedTicket != null && !stopInitiated.get()) {
                String previousShareCode = this.assignedDomain;
                String nextShareCode = encodeShareCode(this.cachedTicket);
                if (previousShareCode != null && !previousShareCode.equals(nextShareCode)) {
                    this.assignedDomain = nextShareCode;
                    longCodeToPublish = nextShareCode;
                    longCodeChanged = true;
                }
            }
        }
        if (oldGate != null && oldGate != newGate) {
            try {
                backendExecutor.schedule(oldGate::destroy, 15, TimeUnit.SECONDS);
            } catch (Throwable ignored) {
                oldGate.destroy();
            }
        }
        final String finalLongCode = longCodeToPublish;
        final boolean finalChanged = longCodeChanged;
        if (longCodeChanged) {
            notifyShareCode(this.assignedDomain);
        }
        if (stopInitiated.get()) {
            return;
        }
        CompletableFuture<Void> published = new CompletableFuture<>();
        try {
            backendExecutor.execute(() -> {
                try {
                    publishSettingsTask(finalLongCode);
                    published.complete(null);
                } catch (Throwable t) {
                    published.completeExceptionally(t);
                }
            });
        } catch (Throwable t) {
            throw new IllegalStateException("Could not schedule settings publish: " + describeError(t), t);
        }
        try {
            published.get(20, TimeUnit.SECONDS);
        } catch (java.util.concurrent.TimeoutException te) {
            throw new IllegalStateException("Timed out publishing server settings to the invite-code server.");
        } catch (java.util.concurrent.ExecutionException ee) {
            Throwable cause = ee.getCause() == null ? ee : ee.getCause();
            throw new IllegalStateException(cause.getMessage() == null ? cause.getClass().getSimpleName() : cause.getMessage(), cause);
        } catch (InterruptedException ie) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Interrupted while publishing server settings.");
        }
        maybeAutoRequestShortInvite();
    }

    private static String describeError(Throwable t) {
        return t == null ? "unknown error" : (t.getMessage() == null ? t.getClass().getSimpleName() : t.getMessage());
    }

    private void publishSettingsTask(String longCode) throws Exception {
        if (stopInitiated.get()) {
            return;
        }
        String code = this.shortInviteCode;
        String token = this.shortInviteDeleteToken;
        String url = inviteServiceUrl();
        if (code == null || token == null || url == null) {
            return;
        }
        BackendClients.InviteCodeClient client = newInviteClient(url);
        BackendClients.ServerMetadata metadata = this.publicMetadata;
        Exception failure = null;
        try {
            boolean updatedViaWs = false;
            HolePunchCoordinator.HostHandle handle = this.holePunchHandle;
            if (handle != null && handle.awaitInviteReady(500L)) {
                try {
                    handle.updateInviteMetadata(code, token, metadata);
                    updatedViaWs = true;
                } catch (HolePunchCoordinator.InviteFramesUnsupportedException ignored) {
                    updatedViaWs = false;
                } catch (HolePunchCoordinator.InviteFrameException ife) {
                    throw inviteFrameFailure(ife, "Invite-Code server rejected metadata update.");
                }
            }
            if (!updatedViaWs) {
                client.updateMetadata(code, token, metadata);
            }
        } catch (Throwable t) {
            LOGGER.warn("e4all: could not update invite metadata: {}", describeError(t));
            failure = t instanceof Exception e ? e : new RuntimeException(describeError(t), t);
        }
        boolean longCodeChanged = longCode != null && !longCode.equals(this.publishedInviteCode);
        if (longCodeChanged) {
            try {
                BackendClients.ResolvedInvite bound = null;
                boolean bindViaWs = false;
                HolePunchCoordinator.HostHandle handle = this.holePunchHandle;
                if (handle != null && handle.awaitInviteReady(500L)) {
                    try {
                        bound = handle.bindInvite(code, token, longCode, this.signalingSessionId,
                                metadata, LEASE_SECONDS);
                        bindViaWs = true;
                    } catch (HolePunchCoordinator.InviteFramesUnsupportedException ignored) {
                        bound = null;
                    } catch (HolePunchCoordinator.InviteFrameException ife) {
                        throw inviteFrameFailure(ife, "Invite-Code server rejected session rebind.");
                    }
                }
                if (bound == null) {
                    bound = client.bindSession(
                            code, token, longCode, this.signalingSessionId, metadata, LEASE_SECONDS);
                    bindViaWs = false;
                }
                if (bindViaWs) {
                    this.inviteOriginWs = true;
                }
                this.publishedInviteCode = longCode;
                DialtoneTicketCache.invalidate(code);
                if (this.savedMode && bound.expiresAtMs() > 0) {
                    HostCodeStore.update(code,
                            bound.createdAtMs() > 0 ? bound.createdAtMs() : 0L,
                            bound.expiresAtMs());
                }
            } catch (Throwable t) {
                LOGGER.warn("e4all: could not rebind short invite code after settings change: {}", describeError(t));
                if (failure == null) {
                    failure = t instanceof Exception e ? e : new RuntimeException(describeError(t), t);
                }
            }
        }
        if (failure != null) {
            throw failure;
        }
    }

    private void startHeartbeat() {
        ScheduledFuture<?> previous = this.heartbeatFuture;
        if (previous != null) {
            previous.cancel(false);
        }
        this.heartbeatFuture = backendExecutor.scheduleAtFixedRate(() -> {
            if (stopInitiated.get() || SessionManager.current() != this) {
                cancelHeartbeat();
                return;
            }
            String code = this.shortInviteCode;
            String token = this.shortInviteDeleteToken;
            String sessionId = this.signalingSessionId;
            String url = inviteServiceUrl();
            if (code == null || token == null || url == null) {
                cancelHeartbeat();
                return;
            }
            long now = System.currentTimeMillis();
            if (now - lastHeartbeatFailureMs < heartbeatFailureBackoffMs && lastHeartbeatFailureMs > 0L) {
                return;
            }
            try {
                boolean heartbeatViaWs = false;
                HolePunchCoordinator.HostHandle handle = this.holePunchHandle;
                if (handle != null && handle.awaitInviteReady(750L)) {
                    try {
                        handle.heartbeatInvite(code, token, sessionId, LEASE_SECONDS);
                        heartbeatViaWs = true;
                    } catch (HolePunchCoordinator.InviteFramesUnsupportedException ignored) {
                        heartbeatViaWs = false;
                    } catch (HolePunchCoordinator.InviteFrameException ife) {
                        throw inviteFrameFailure(ife, "Invite-Code heartbeat was rejected.");
                    }
                }
                if (!heartbeatViaWs) {
                    newInviteClient(url).heartbeat(code, token, sessionId, LEASE_SECONDS);
                }
                lastHeartbeatFailureMs = 0L;
            } catch (BackendClients.BackendException be) {
                lastHeartbeatFailureMs = now;
                if (be.httpStatus() == 401 || be.httpStatus() == 403 || be.httpStatus() == 404
                        || be.httpStatus() == 409 || be.httpStatus() == 410) {
                    LOGGER.warn("e4all: invite code '{}' is no longer bound to this session; heartbeat stopped.", code);
                    cancelHeartbeat();
                } else {
                    LOGGER.debug("e4all: invite heartbeat failed with HTTP {} (will retry)", be.httpStatus());
                }
            } catch (Throwable t) {
                lastHeartbeatFailureMs = now;
                LOGGER.debug("e4all: invite heartbeat failed (will retry): {}", t.getMessage());
            }
        }, HEARTBEAT_INTERVAL_SECONDS, HEARTBEAT_INTERVAL_SECONDS, TimeUnit.SECONDS);
    }

    private void cancelHeartbeat() {
        ScheduledFuture<?> hb = this.heartbeatFuture;
        this.heartbeatFuture = null;
        if (hb != null) {
            try {
                hb.cancel(false);
            } catch (Throwable ignored) {
            }
        }
    }

    private void notifyShortInviteAnnounced(String code, boolean saved, long expiresAtMs) {
        if (!Agnos.isClient()) {
            return;
        }
        try {
            Component prefix = Mirror.style(Mirror.literal("[e4all]"), ChatFormatting.GOLD, null, null, null);
            Component copyPart = Mirror.style(
                    Mirror.literal(code),
                    ChatFormatting.GREEN,
                    Boolean.TRUE,
                    Mirror.copyToClipboard(code),
                    Mirror.showText(Mirror.translatable("text.e4all_minecraft.shortInvite.copyHover"))
            );
            Mirror.addMessage(Mirror.append(Mirror.append(prefix,
                    Mirror.translatable("text.e4all_minecraft.shortInvite.label")), copyPart));
            if (saved && expiresAtMs > 0) {
                long daysLeft = Math.max(1L, (expiresAtMs - System.currentTimeMillis() + 86_399_999L) / 86_400_000L);
                Mirror.addMessage(Mirror.style(
                        Mirror.translatable("text.e4all_minecraft.shortInvite.saved", daysLeft),
                        ChatFormatting.GRAY, null, null, null));
            } else {
                Mirror.addMessage(Mirror.style(
                        Mirror.translatable("text.e4all_minecraft.shortInvite.sessionOnly"),
                        ChatFormatting.GRAY, null, null, null));
            }
        } catch (Throwable t) {
            LOGGER.debug("e4all: could not send short invite code chat message", t);
        }
    }

    private void publishHostCandidatesAsync(String sessionId, List<DirectCandidate> candidates) {
        if (sessionId == null) {
            return;
        }
        String sigUrl = "";
        int timeoutMs = 5000;
        int maxRetries = 2;
        String stunRaw = "";
        try {
            sigUrl = Config.INSTANCE.signalingServiceUrl.value();
            timeoutMs = Config.INSTANCE.backendRequestTimeoutMs.value();
            maxRetries = Config.INSTANCE.backendMaxRetries.value();
            stunRaw = Config.INSTANCE.stunServers.value();
        } catch (Throwable ignored) {}
        if (sigUrl == null || sigUrl.isBlank()) {
            return;
        }
        final String url = sigUrl;
        final int timeout = timeoutMs;
        final int retries = maxRetries;
        final String[] stunServers = HolePunchCoordinator.toStunServerStrings(stunRaw);
        CompletableFuture.runAsync(() -> {
            if (stopInitiated.get()) {
                return;
            }
            DialtoneServerChannel dsc = this.dialtoneChannel;
            Endpoint endpoint = dsc != null ? dsc.getEndpoint() : null;
            BackendClients.SignalingClient signaling = new BackendClients.SignalingClient(url, timeout, retries);
            HolePunchCoordinator.HostHandle handle =
                    HolePunchCoordinator.startHost(signaling, sessionId, endpoint, candidates, stunServers);
            HolePunchCoordinator.HostHandle previous;
            synchronized (this) {
                if (stopInitiated.get()) {
                    handle.close();
                    return;
                }
                previous = this.holePunchHandle;
                this.holePunchHandle = handle;
            }
            if (previous != null) {
                previous.close();
            }
        });
    }

    private void cleanupOptionalBackendsAsync(HolePunchCoordinator.HostHandle handleToClose) {
        cancelHeartbeat();

        String inviteUrl = inviteServiceUrl();
        String sigUrl = "";
        int timeoutMs = 3000;
        try {
            sigUrl = Config.INSTANCE.signalingServiceUrl.value();
            timeoutMs = Config.INSTANCE.backendRequestTimeoutMs.value();
        } catch (Throwable ignored) {}

        final String finalInviteUrl = inviteUrl;
        final String finalSigUrl = sigUrl;
        final int finalTimeout = timeoutMs;
        try {
            // read fields when this actually runs so a racing stop() still cleans up the code
            backendExecutor.execute(() -> {
                try {
                    cancelHeartbeat();
                    final String code = this.shortInviteCode;
                    final String delToken = this.shortInviteDeleteToken;
                    final String sigSession = this.signalingSessionId;
                    final boolean wasSaved = this.savedMode;
                    this.shortInviteCode = null;
                    this.shortInviteDeleteToken = null;
                    this.shortInviteExpiresAtMs = 0L;
                    this.publishedInviteCode = null;
                    this.signalingSessionId = null;
                    this.inviteOriginWs = false;
                    boolean hasInvite = code != null && delToken != null && finalInviteUrl != null;
                    boolean hasSignal = sigSession != null && finalSigUrl != null && !finalSigUrl.isBlank();
                    boolean cleanedOverWs = false;
                    if ((hasInvite || hasSignal) && handleToClose != null) {
                        if (handleToClose.awaitInviteReady(hasInvite ? 500L : 250L)) {
                            try {
                                handleToClose.endSession(
                                        hasInvite ? code : null,
                                        hasInvite ? delToken : null,
                                        hasInvite ? (wasSaved ? "deactivate" : "delete") : null,
                                        hasInvite ? sigSession : null,
                                        wasSaved ? "saved" : "session");
                                cleanedOverWs = true;
                            } catch (HolePunchCoordinator.InviteFramesUnsupportedException ignored) {
                                cleanedOverWs = false;
                            } catch (HolePunchCoordinator.InviteFrameException ife) {
                                LOGGER.debug("e4all: WebSocket session cleanup was rejected ({}); falling back to HTTP cleanup.",
                                        ife.errorCode());
                                cleanedOverWs = false;
                            } catch (Throwable t) {
                                LOGGER.debug("e4all: WebSocket session cleanup failed ({}); falling back to HTTP cleanup.",
                                        t.getMessage());
                                cleanedOverWs = false;
                            }
                        }
                    }
                    if (!cleanedOverWs) {
                        if (hasInvite) {
                            DialtoneTicketCache.invalidate(code);
                            try {
                                BackendClients.InviteCodeClient client = new BackendClients.InviteCodeClient(finalInviteUrl, finalTimeout, 0);
                                if (wasSaved) {
                                    // keep reserved code, just clear the old ticket
                                    BackendClients.DeactivateResult result = client.deactivate(code, delToken, sigSession);
                                    if (result.mismatch()) {
                                        LOGGER.debug("e4all: saved code '{}' is owned by a newer session; not deactivating it.", code);
                                    }
                                } else {
                                    client.deleteInvite(code, delToken);
                                }
                            } catch (Throwable t) {
                                LOGGER.debug("e4all: could not clean up invite code '{}': {}", code, t.getMessage());
                            }
                        }
                        if (hasSignal) {
                            try {
                                new BackendClients.SignalingClient(finalSigUrl, finalTimeout, 0).clearSession(sigSession);
                            } catch (Throwable ignored) {
                            }
                        }
                    } else if (hasInvite) {
                        DialtoneTicketCache.invalidate(code);
                    }
                } finally {
                    if (handleToClose != null) {
                        try {
                            handleToClose.close();
                        } catch (Throwable ignored) {
                        }
                    }
                }
            });
        } catch (Throwable ignored) {
            if (handleToClose != null) {
                try {
                    handleToClose.close();
                } catch (Throwable ignored2) {
                }
            }
        }
        try {
            backendExecutor.shutdown();
        } catch (Throwable ignored) {
        }
    }

    public String getShortInviteCode() {
        return shortInviteCode;
    }

    public List<DirectCandidate> getDiscoveredCandidates() {
        return discoveredCandidates;
    }

    private void notifyShareCode(String shareCode) {
        if (!Agnos.isClient()) {
            return;
        }
        try {
            boolean isOffline = false;
            boolean isUuidFix = false;
            boolean hideDomain = false;
            try {
                isOffline = Config.INSTANCE.offlineMode.value();
                isUuidFix = Config.INSTANCE.uuidFixer.value();
                hideDomain = Config.INSTANCE.hideDomainInChat.value();
            } catch (Throwable ignored) {}
            boolean offerShortInvite = inviteServiceUrl() != null && shortInviteCode == null;
            Component box = HostedWorldChatBox.create(shareCode, localPort(), isOffline, isUuidFix, hideDomain,
                    offerShortInvite && !savedMode);
            Mirror.addMessage(box);
        } catch (Throwable t) {
            LOGGER.debug("e4all: could not send share code chat message", t);
        }
    }

    private void failWithDiagnostics(Throwable cause) {
        failureCause = cause;
        state = State.UNHEALTHY;
        String detail = cause == null ? "unknown error" : (cause.getMessage() != null ? cause.getMessage() : cause.getClass().getSimpleName());
        LOGGER.error("e4all: direct P2P session failed: {}. Another player may need to host (direct QUIC requires IPv6, UPnP/NAT-PMP/PCP, or UDP port forwarding).", detail, cause);
        if (Agnos.isClient()) {
            try {
                Mirror.addMessage(Mirror.style(
                        Mirror.translatable("text.e4all_minecraft.direct.hostFailed", detail),
                        ChatFormatting.RED, null, null, null));
            } catch (Throwable ignored) {}
        }
    }

    public void stop() {
        if (!stopInitiated.compareAndSet(false, true)) {
            return;
        }
        state = State.STOPPING;
        HolePunchCoordinator.HostHandle hp;
        synchronized (this) {
            hp = this.holePunchHandle;
            this.holePunchHandle = null;
        }
        cleanupOptionalBackendsAsync(hp);
        DialtoneServerChannel dsc = this.dialtoneChannel;
        this.dialtoneChannel = null;
        Runnable destroyGate = () -> {
            PasswordAuthGate gate = this.passwordAuthGate;
            this.passwordAuthGate = null;
            if (gate != null) {
                gate.destroy();
            }
        };
        if (dsc == null) {
            destroyGate.run();
            state = State.STOPPED;
            stopFuture.complete(null);
            return;
        }
        try {
            dsc.close().addListener(f -> {
                destroyGate.run();
                state = State.STOPPED;
                stopFuture.complete(null);
            });
        } catch (Throwable t) {
            LOGGER.warn("e4all: error closing direct P2P server channel", t);
            destroyGate.run();
            state = State.STOPPED;
            stopFuture.complete(null);
        }
    }

    public void stopSync() {
        stop();
        try {
            stopFuture.get(STOP_WATCHDOG_MS, TimeUnit.MILLISECONDS);
        } catch (Throwable ignored) {
            state = State.STOPPED;
        }
    }
}
