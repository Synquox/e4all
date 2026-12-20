package link.e4all;

import io.netty.bootstrap.ServerBootstrap;
import io.netty.channel.ChannelFuture;
import io.netty.channel.ChannelHandler;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelInboundHandlerAdapter;
import io.netty.channel.EventLoopGroup;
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
import link.e4mc.iroh.Endpoint;
import net.minecraft.ChatFormatting;
import net.minecraft.network.chat.Component;
import net.minecraft.server.MinecraftServer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.net.InetSocketAddress;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

public class QuiclimeSession {
    private static final Logger LOGGER = LoggerFactory.getLogger(E4allClient.MOD_ID);
    private static final long STOP_WATCHDOG_MS = 5000L;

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

    private volatile DialtoneServerChannel dialtoneChannel;
    private volatile String cachedTicket;
    private volatile List<DirectCandidate> discoveredCandidates = List.of();
    private volatile String shortInviteCode;
    private volatile String shortInviteDeleteToken;
    private volatile String signalingSessionId;
    private volatile HolePunchCoordinator.HostHandle holePunchHandle;
    private final CompletableFuture<Void> stopFuture = new CompletableFuture<>();
    private final AtomicBoolean stopInitiated = new AtomicBoolean(false);
    private final AtomicBoolean shareCodeAnnounced = new AtomicBoolean(false);
    private final AtomicBoolean inviteRegistered = new AtomicBoolean(false);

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

    public void startAsync() {
        var thread = new Thread(this::start, "e4all_direct-init");
        thread.setDaemon(true);
        thread.start();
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
            if (!discovery.hasGlobalIpv6() && !discovery.hasPublicIpv4()) {
                LOGGER.warn("e4all: no global IPv6 or public IPv4 address detected ({}). "
                        + "Direct joins over the internet may fail under CGNAT/symmetric NAT/strict firewall; no relay fallback exists.",
                        discovery.summary());
            } else {
                LOGGER.info("e4all: direct address candidate(s) ready ({}) - embedded into Long Connection Code",
                        discovery.summary());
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
        String shareCode = ConnectionCode.encodeLongCode(sanitized, discoveredCandidates, System.currentTimeMillis());
        assignedDomain = shareCode;
        state = State.STARTED;

        if (shareCodeAnnounced.compareAndSet(false, true)) {
            LOGGER.info("e4all: direct P2P session started; Long Connection Code issued (length={}, candidates={})",
                    shareCode.length(), discoveredCandidates.size());
            notifyShareCode(shareCode);
        } else {
            LOGGER.info("e4all: direct P2P Long Connection Code updated (length={}, candidates={})",
                    shareCode.length(), discoveredCandidates.size());
        }

        if (inviteRegistered.compareAndSet(false, true)) {
            this.signalingSessionId = generateSessionId();
            registerShortInviteAsync(shareCode, this.signalingSessionId);
            publishHostCandidatesAsync(this.signalingSessionId, discoveredCandidates);
        }
    }

    private static String generateSessionId() {
        byte[] bytes = new byte[12];
        new java.security.SecureRandom().nextBytes(bytes);
        return "e4a_" + java.util.Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
    }

    private void registerShortInviteAsync(String longCode, String sessionId) {
        String inviteUrl = "";
        int ttlSeconds = 3600;
        int timeoutMs = 5000;
        int maxRetries = 2;
        boolean debug = false;
        try {
            inviteUrl = Config.INSTANCE.inviteCodeServiceUrl.value();
            ttlSeconds = Config.INSTANCE.inviteCodeTtlSeconds.value();
            timeoutMs = Config.INSTANCE.backendRequestTimeoutMs.value();
            maxRetries = Config.INSTANCE.backendMaxRetries.value();
            debug = Config.INSTANCE.debugLogging.value();
        } catch (Throwable ignored) {}
        if (inviteUrl == null || inviteUrl.isBlank()) {
            return;
        }
        final String url = inviteUrl;
        final int ttl = ttlSeconds;
        final int timeout = timeoutMs;
        final int retries = maxRetries;
        final boolean dbg = debug;
        CompletableFuture.runAsync(() -> {
            try {
                BackendClients.InviteCodeClient client = new BackendClients.InviteCodeClient(url, timeout, retries);
                BackendClients.CreatedInvite created = client.createInviteRecord(longCode, sessionId, ttl);
                shortInviteCode = created.code();
                shortInviteDeleteToken = created.deleteToken();
                if (dbg) {
                    LOGGER.debug("e4all: invite code registered (ttl={}s, sessionBound={})", ttl, created.sessionId() != null);
                }
                LOGGER.info("e4all: registered optional short invite code '{}' (game data remains direct P2P)", created.code());
                if (Agnos.isClient()) {
                    Component prefix = Mirror.style(Mirror.literal("[e4all]"), ChatFormatting.GOLD, null, null, null);
                    Component copyPart = Mirror.style(
                            Mirror.literal(created.code()),
                            ChatFormatting.GREEN,
                            Boolean.TRUE,
                            Mirror.copyToClipboard(created.code()),
                            Mirror.showText(Mirror.literal("Click to copy Short Invite Code"))
                    );
                    Mirror.addMessage(Mirror.append(Mirror.append(prefix, Mirror.literal(" Short Invite Code: ")), copyPart));
                }
            } catch (Throwable t) {
                LOGGER.warn("e4all: optional Invite-Code server unavailable ({}); Long Connection Code still works offline.", t.getMessage());
            }
        });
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
            HolePunchCoordinator.HostHandle prev = this.holePunchHandle;
            if (prev != null) {
                prev.close();
            }
            this.holePunchHandle = HolePunchCoordinator.startHost(signaling, sessionId, endpoint, candidates, stunServers);
        });
    }

    private void cleanupOptionalBackendsAsync() {
        final String code = this.shortInviteCode;
        final String delToken = this.shortInviteDeleteToken;
        final String sigSession = this.signalingSessionId;
        this.shortInviteCode = null;
        this.shortInviteDeleteToken = null;
        this.signalingSessionId = null;

        if (code != null && delToken != null) {
            String inviteUrl = "";
            int timeoutMs = 3000;
            try {
                inviteUrl = Config.INSTANCE.inviteCodeServiceUrl.value();
                timeoutMs = Config.INSTANCE.backendRequestTimeoutMs.value();
            } catch (Throwable ignored) {}
            if (inviteUrl != null && !inviteUrl.isBlank()) {
                final String url = inviteUrl;
                final int timeout = timeoutMs;
                CompletableFuture.runAsync(() -> {
                    try {
                        new BackendClients.InviteCodeClient(url, timeout, 0).deleteInvite(code, delToken);
                    } catch (Throwable ignored) {}
                });
            }
        }
        if (sigSession != null) {
            String sigUrl = "";
            int timeoutMs = 3000;
            try {
                sigUrl = Config.INSTANCE.signalingServiceUrl.value();
                timeoutMs = Config.INSTANCE.backendRequestTimeoutMs.value();
            } catch (Throwable ignored) {}
            if (sigUrl != null && !sigUrl.isBlank()) {
                final String url = sigUrl;
                final int timeout = timeoutMs;
                CompletableFuture.runAsync(() -> {
                    try {
                        new BackendClients.SignalingClient(url, timeout, 0).clearSession(sigSession);
                    } catch (Throwable ignored) {}
                });
            }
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
            Component box = HostedWorldChatBox.create(shareCode, localPort(), isOffline, isUuidFix, hideDomain);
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
                        Mirror.literal("[e4all] Direct P2P failed: " + detail + " (another player may need to host)."),
                        ChatFormatting.RED, null, null, null));
            } catch (Throwable ignored) {}
        }
    }

    public void stop() {
        if (!stopInitiated.compareAndSet(false, true)) {
            return;
        }
        state = State.STOPPING;
        HolePunchCoordinator.HostHandle hp = this.holePunchHandle;
        this.holePunchHandle = null;
        if (hp != null) {
            hp.close();
        }
        cleanupOptionalBackendsAsync();
        DialtoneServerChannel dsc = this.dialtoneChannel;
        this.dialtoneChannel = null;
        if (dsc == null) {
            state = State.STOPPED;
            stopFuture.complete(null);
            return;
        }
        try {
            dsc.close().addListener(f -> {
                state = State.STOPPED;
                stopFuture.complete(null);
            });
        } catch (Throwable t) {
            LOGGER.warn("e4all: error closing direct P2P server channel", t);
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
