package link.e4all;

import com.google.gson.Gson;
import io.netty.bootstrap.Bootstrap;
import io.netty.bootstrap.ServerBootstrap;
import io.netty.channel.*;
import io.netty.channel.epoll.EpollDatagramChannel;
import io.netty.channel.epoll.EpollEventLoopGroup;
import io.netty.channel.epoll.EpollIoHandler;
import io.netty.channel.kqueue.KQueueDatagramChannel;
import io.netty.channel.kqueue.KQueueEventLoopGroup;
import io.netty.channel.kqueue.KQueueIoHandler;
import io.netty.channel.nio.NioEventLoopGroup;
import io.netty.channel.nio.NioIoHandler;
import io.netty.channel.socket.ChannelInputShutdownEvent;
import io.netty.channel.socket.DatagramChannel;
import io.netty.channel.socket.nio.NioDatagramChannel;
import io.netty.incubator.codec.quic.*;
import link.e4all.dialtone.DialtoneAddress;
import link.e4all.dialtone.DialtoneServerChannel;
import link.e4mc.iroh.Endpoint;
import net.minecraft.ChatFormatting;
import net.minecraft.network.chat.Component;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.URI;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;

public class QuiclimeSession {
    private static final Gson gson = new Gson();
    private static final Logger LOGGER = LoggerFactory.getLogger(E4allClient.MOD_ID);

    private static final int KEEPALIVE_INTERVAL_SECONDS = 15;
    private static final int MAX_IDLE_TIMEOUT_SECONDS = 15;
    private static final int RELAY_CONNECT_TIMEOUT_MS = 15_000;
    private static final long STOP_WATCHDOG_MS = 5000L;
    private static final long RELAY_MAP_CACHE_TTL_MS = TimeUnit.MINUTES.toMillis(10);

    private static final String[] DEFAULT_RELAY_MAP = new String[]{
        "https://ap.e4mc.link:8443",
        "https://de.e4mc.link:8443",
        "https://eu.e4mc.link:8443",
        "https://jp.e4mc.link:8443",
        "https://na.e4mc.link:8443",
        "https://oc.e4mc.link:8443",
        "https://sg.e4mc.link:8443",
        "https://us.e4mc.link:8443",
        "https://cl.e4mc.link:8443",
        "https://ca.e4mc.link:8443"
    };
    private static volatile String[] cachedRelayMap = null;
    private static volatile long cachedRelayMapExpiresAtMs = 0L;

    final ChannelHandler handler;
    final EventLoopGroup group;

    // the world this tunnel belongs to, so a session never outlives it
    private final net.minecraft.server.MinecraftServer ownerServer;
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

    static class BrokerResponse {
        String id;
        String host;
        int port;
    }

    private volatile DatagramChannel datagramChannel;
    private volatile QuicChannel quicChannel;
    private volatile DialtoneServerChannel dialtoneChannel;
    private volatile QuicStreamChannel controlStreamChannel;
    private volatile String cachedTicket;
    private volatile ScheduledFuture<?> keepaliveFuture;
    private volatile ScheduledFuture<?> connectWatchdogFuture;
    private final AtomicInteger missedKeepaliveCount = new AtomicInteger(0);
    private final CompletableFuture<Void> stopFuture = new CompletableFuture<>();
    private final AtomicBoolean stopInitiated = new AtomicBoolean(false);

    public QuiclimeSession(ChannelHandler handler, EventLoopGroup group) {
        this(handler, group, null, 0);
    }

    public QuiclimeSession(ChannelHandler handler, EventLoopGroup group, net.minecraft.server.MinecraftServer ownerServer) {
        this(handler, group, ownerServer, 0);
    }

    public QuiclimeSession(ChannelHandler handler, EventLoopGroup group, net.minecraft.server.MinecraftServer ownerServer, int localPort) {
        this.handler = handler;
        this.group = group;
        this.ownerServer = ownerServer;
        this.localPort = localPort;
    }

    private int getKeepaliveInterval() {
        try { return Config.INSTANCE.keepaliveIntervalSeconds.value(); } catch (Throwable t) { return KEEPALIVE_INTERVAL_SECONDS; }
    }

    private int getRelayConnectTimeoutMs() {
        try { return Config.INSTANCE.relayConnectTimeoutMs.value(); } catch (Throwable t) { return RELAY_CONNECT_TIMEOUT_MS; }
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

    public net.minecraft.server.MinecraftServer ownerServer() {
        return ownerServer;
    }

    public boolean ownsServer(net.minecraft.server.MinecraftServer server) {
        return server != null && server == ownerServer;
    }

    public void startAsync() {
        var thread = new Thread(this::start, "e4all_minecraft-init");
        thread.setDaemon(true);
        thread.start();
    }

    private static BrokerResponse getRelay() throws Exception {
        if (Config.INSTANCE.useBroker.value()) {
            var url = new URI(Config.INSTANCE.brokerUrl.value());
            LOGGER.info("broker req: {} GET", url);
            var response = httpFetch(url);
            LOGGER.info("broker resp: status {} body {}", response.status, response.body);
            if (response.status != 200) {
                throw new RuntimeException("Broker returned status " + response.status);
            }
            return gson.fromJson(response.body, BrokerResponse.class);
        } else {
            var resp = new BrokerResponse();
            resp.id = "custom";
            resp.host = Config.INSTANCE.relayHost.value();
            resp.port = Config.INSTANCE.relayPort.value();
            return resp;
        }
    }

    public static synchronized String[] getRelayMap() {
        return resolveRelayMap(QuiclimeSession::fetchRelayMap, System.currentTimeMillis());
    }

    public static String[] getDefaultRelayMap() {
        return DEFAULT_RELAY_MAP;
    }

    static synchronized String[] resolveRelayMap(java.util.function.Supplier<String[]> fetcher, long nowMs) {
        if (cachedRelayMap != null && nowMs < cachedRelayMapExpiresAtMs) {
            return cachedRelayMap;
        }
        String[] fetched = fetcher.get();
        if (fetched != null && fetched.length > 0) {
            cachedRelayMap = fetched;
            cachedRelayMapExpiresAtMs = nowMs + RELAY_MAP_CACHE_TTL_MS;
            return fetched;
        }
        // Fallback is never cached as fresh so transient network failures recover on the next attempt
        return cachedRelayMap != null ? cachedRelayMap : DEFAULT_RELAY_MAP;
    }

    private static String[] fetchRelayMap() {
        try {
            var url = new URI(Config.INSTANCE.dialtoneRelayMap.value());
            var response = httpFetch(url);
            if (response.status == 200) {
                String[] parsed = gson.fromJson(response.body, String[].class);
                if (parsed != null && parsed.length > 0) {
                    return parsed;
                }
            }
        } catch (Throwable t) {
            LOGGER.warn("Failed to fetch dynamic relay map, using default relay list", t);
        }
        return null;
    }

    static NetDns.Response httpFetch(URI uri) throws Exception {
        return NetDns.httpFetch(uri);
    }

    public void start() {
        try {
            BrokerResponse relayInfo = getRelay();
            LOGGER.info("using relay {}", relayInfo.id);
            ChannelHandler codec = buildQuicCodec(relayInfo);
            Class<? extends DatagramChannel> channelClass = resolveDatagramChannelClass(group);

            new Bootstrap()
                    .group(group)
                    .channel(channelClass)
                    .handler(codec)
                    .bind(0)
                    .addListener(future -> onDatagramBound((ChannelFuture) future, relayInfo));
        } catch (Throwable e) {
            failWithDiagnostics(e);
        }
    }

    private static ChannelHandler buildQuicCodec(BrokerResponse relayInfo) {
        QuicSslContext context = QuicSslContextBuilder
                .forClient()
                .applicationProtocols("quiclime")
                .build();
        return new QuicClientCodecBuilder()
                .sslContext(context)
                .sslEngineProvider(it -> context.newEngine(it.alloc(), relayInfo.host, relayInfo.port))
                .initialMaxStreamsBidirectional(512)
                .maxIdleTimeout(MAX_IDLE_TIMEOUT_SECONDS, TimeUnit.SECONDS)
                .initialMaxData(4611686018427387903L)
                .initialMaxStreamDataBidirectionalRemote(1250000)
                .initialMaxStreamDataBidirectionalLocal(1250000)
                .initialMaxStreamDataUnidirectional(1250000)
                .build();
    }

    private static Class<? extends DatagramChannel> resolveDatagramChannelClass(EventLoopGroup group) {
        if (group instanceof EpollEventLoopGroup) {
            return EpollDatagramChannel.class;
        } else if (group instanceof NioEventLoopGroup) {
            return NioDatagramChannel.class;
        } else if (group instanceof KQueueEventLoopGroup) {
            return KQueueDatagramChannel.class;
        } else if (group instanceof MultiThreadIoEventLoopGroup mig) {
            if (mig.isIoType(EpollIoHandler.class)) {
                return EpollDatagramChannel.class;
            } else if (mig.isIoType(NioIoHandler.class)) {
                return NioDatagramChannel.class;
            } else if (mig.isIoType(KQueueIoHandler.class)) {
                return KQueueDatagramChannel.class;
            }
            throw new RuntimeException("Unknown IoHandler type in MultiThreadIoEventLoopGroup: " + mig);
        }
        throw new RuntimeException("Unknown EventLoopGroup " + group.getClass().getName());
    }

    private void onDatagramBound(ChannelFuture datagramChannelFuture, BrokerResponse relayInfo) {
        if (!datagramChannelFuture.isSuccess()) {
            fail(datagramChannelFuture.cause());
            return;
        }
        if (state == State.STOPPING || state == State.STOPPED) {
            datagramChannelFuture.channel().close();
            return;
        }
        DatagramChannel dc = (DatagramChannel) datagramChannelFuture.channel();
        datagramChannel = dc;
        startConnectWatchdog(dc.eventLoop());

        try {
            InetSocketAddress remote = new InetSocketAddress(resolvePreferIpv4(relayInfo.host), relayInfo.port);
            QuicChannel.newBootstrap(dc)
                    .streamOption(ChannelOption.ALLOW_HALF_CLOSURE, false)
                    .streamHandler(createRelayStreamInitializer())
                    .handler(createQuicChannelHandler())
                    .remoteAddress(remote)
                    .connect()
                    .addListener(this::onQuicConnected);
        } catch (Throwable t) {
            cancelConnectWatchdog();
            fail(t);
        }
    }

    private ChannelInitializer<QuicStreamChannel> createRelayStreamInitializer() {
        return new ChannelInitializer<>() {
            @Override
            protected void initChannel(QuicStreamChannel ch) {
                ch.config().setAllowHalfClosure(false);
                State current = state;
                if (current == State.STOPPING || current == State.STOPPED || current == State.UNHEALTHY) {
                    LOGGER.info("e4all: closing relay stream, session is {}", current);
                    ch.close();
                    return;
                }
                ch.pipeline().addLast("e4all$halfClosureHandler", new ChannelInboundHandlerAdapter() {
                    @Override
                    public void userEventTriggered(ChannelHandlerContext ctx, Object evt) throws Exception {
                        if (evt instanceof ChannelInputShutdownEvent) {
                            ctx.close();
                            return;
                        }
                        super.userEventTriggered(ctx, evt);
                    }
                });
                // relay streams carry game traffic only, voice moved to direct transports (2.1.0)
                ch.pipeline().addLast(handler);
            }
        };
    }

    private ChannelInboundHandler createQuicChannelHandler() {
        return new ChannelInboundHandlerAdapter() {
            @Override
            public void exceptionCaught(ChannelHandlerContext ctx, Throwable cause) throws Exception {
                super.exceptionCaught(ctx, cause);
                LOGGER.warn("QUIC channel exception", cause);
                fail(cause);
            }

            @Override
            public void channelInactive(ChannelHandlerContext ctx) throws Exception {
                super.channelInactive(ctx);
                LOGGER.warn("QUIC channel became inactive (relay connection lost)");
                cancelKeepalive();
                stopWithRelayLostMessage();
            }
        };
    }

    private void onQuicConnected(io.netty.util.concurrent.Future<? super QuicChannel> quicChannelFuture) {
        cancelConnectWatchdog();
        if (!quicChannelFuture.isSuccess()) {
            fail(quicChannelFuture.cause());
            return;
        }
        if (state == State.STOPPING || state == State.STOPPED) {
            return;
        }
        QuicChannel qc = (QuicChannel) quicChannelFuture.getNow();
        quicChannel = qc;
        startKeepalive(qc);

        qc.createStream(QuicStreamType.BIDIRECTIONAL, createControlStreamInitializer())
                .addListener(it -> onControlStreamCreated(it, qc));
    }

    private ChannelInitializer<QuicStreamChannel> createControlStreamInitializer() {
        return new ChannelInitializer<>() {
            @Override
            protected void initChannel(QuicStreamChannel ch) {
                ch.pipeline().addLast(new QuiclimeControlCodec(), new SimpleChannelInboundHandler<QuiclimeControlCodec.ControlMessage>() {
                    @Override
                    protected void channelRead0(ChannelHandlerContext ctx, QuiclimeControlCodec.ControlMessage msg) {
                        handleControlMessage(ctx, msg);
                    }
                });
            }
        };
    }

    private void onControlStreamCreated(io.netty.util.concurrent.Future<? super QuicStreamChannel> it, QuicChannel qc) {
        if (!it.isSuccess()) {
            fail(it.cause());
            return;
        }
        QuicStreamChannel streamChannel = (QuicStreamChannel) it.getNow();
        controlStreamChannel = streamChannel;
        LOGGER.info("control channel open: {}", streamChannel);
        streamChannel
                .writeAndFlush(new QuiclimeControlCodec.ProbeCapabilitiesMessageServerbound())
                .addListener(f -> {
                    if (!f.isSuccess()) {
                        LOGGER.warn("ProbeCapabilities write failed", f.cause());
                        fail(f.cause());
                    } else {
                        LOGGER.info("probing capabilities");
                    }
                });
        streamChannel
                .writeAndFlush(new QuiclimeControlCodec.RequestDomainAssignmentMessageServerbound())
                .addListener(f -> {
                    if (!f.isSuccess()) {
                        LOGGER.warn("RequestDomainAssignment write failed", f.cause());
                        fail(f.cause());
                    } else {
                        LOGGER.info("control channel write complete");
                    }
                });
        DatagramChannel dc = datagramChannel;
        if (dc != null) {
            qc.closeFuture().addListener(ignored -> dc.close());
        }
    }

    private void handleControlMessage(ChannelHandlerContext ctx, QuiclimeControlCodec.ControlMessage msg) {
        // any inbound message proves liveness; has_capabilities alone is unreliable here
        missedKeepaliveCount.set(0);

        if (msg instanceof QuiclimeControlCodec.DomainAssignmentCompleteMessageClientbound dac) {
            handleDomainAssigned(dac.domain);
        } else if (msg instanceof QuiclimeControlCodec.RequestMessageBroadcastMessageClientbound broadcast) {
            if (Agnos.isClient()) {
                Mirror.addMessage(Mirror.literal(broadcast.message));
            }
        } else if (msg instanceof QuiclimeControlCodec.UnknownMessageMessageClientbound) {
            LOGGER.debug("Relay replied unknown_message to a control message (expected after domain assignment)");
        } else if (msg instanceof QuiclimeControlCodec.HasCapabilitiesMessageClientbound hasCaps) {
            handleCapabilities(ctx.channel(), hasCaps.caps);
        }
    }

    private void handleDomainAssigned(String domain) {
        state = State.STARTED;

        if (!Agnos.isClient()) {
            LOGGER.warn("e4all running on Dedicated Server; This works, but isn't recommended as e4all is designed for short-lived LAN servers");
        }
        boolean isReassignment = assignedDomain != null;
        String oldDomain = assignedDomain;
        assignedDomain = domain;
        if (isReassignment) {
            LOGGER.info("Domain reassigned: {} (was: {})", domain, oldDomain);
        } else {
            LOGGER.info("Domain assigned: {}", domain);
        }
        if (!Agnos.isClient()) {
            return;
        }
        try {
            int port = localPort();
            if (port <= 0) {
                port = 25565;
            }
            String cleanDomain = domain;
            if (domain.contains(":")) {
                int idx = domain.lastIndexOf(':');
                try {
                    port = Integer.parseInt(domain.substring(idx + 1));
                    cleanDomain = domain.substring(0, idx);
                } catch (NumberFormatException ignored) {}
            }

            boolean isOffline = Config.INSTANCE.offlineMode.value();
            boolean isUuidFix = Config.INSTANCE.uuidFixer.value();
            boolean hideDomain = Config.INSTANCE.hideDomainInChat.value();

            Component box = HostedWorldChatBox.create(cleanDomain, port, isOffline, isUuidFix, hideDomain);
            Mirror.addMessage(box);

            if (isReassignment) {
                LOGGER.info("Domain reassigned: {} (was: {})", domain, oldDomain);
            }
            if (!isReassignment && isOffline) {
                Config.INSTANCE.offlineWarningShown.setValue(true, true);
                LOGGER.warn("e4all: Offline mode enabled, mojang auth is disabled for this session.");
                if (!E4allClient.isWhitelistEnabled(ownerServer)) {
                    Mirror.addMessage(Mirror.translatable("text.e4all_minecraft.offlineModeWhitelistHint"));
                }
            }
            if (!isReassignment && !Config.INSTANCE.welcomeShown.value()) {
                Config.INSTANCE.welcomeShown.setValue(true, true);
                Mirror.addMessage(Mirror.append(
                        E4allClient.welcomeHeader(),
                        Mirror.append(Mirror.literal("\n"),
                                Mirror.translatable("text.e4all_minecraft.welcome.hint"))));
            }
        } catch (Throwable t) {
            LOGGER.error("Failed to format or send domain assigned message", t);
            Mirror.addMessage(Mirror.literal("e4all: Domain assigned: " + domain));
        }
    }

    private void handleCapabilities(Channel streamChannel, String[] caps) {
        boolean hasDialtoneSidecar = false;
        if (caps != null) {
            for (String cap : caps) {
                if ("dialtone_sidecar".equals(cap)) {
                    hasDialtoneSidecar = true;
                    break;
                }
            }
        }
        boolean nativeReady = AndroidDetector.isAndroid()
                ? AndroidNatives.hasIrohNative()
                : link.e4all.natives.DesktopNatives.isLoaded();
        if (!hasDialtoneSidecar || !Config.INSTANCE.dialtoneHostEnabled.value() || !nativeReady) {
            return;
        }
        // endpoint alive: re-register ticket instead of re-binding
        if (dialtoneChannel != null && dialtoneChannel.isActive()) {
            LOGGER.info("Dialtone endpoint still alive, re-registering ticket");
            String ticket = cachedTicket;
            if (ticket != null) {
                streamChannel
                        .writeAndFlush(new QuiclimeControlCodec.DialtoneRegisterTicketMessageServerbound(ticket))
                        .addListener(ignored -> LOGGER.info("notified server of our ticket (re-registered)"));
            } else {
                LOGGER.warn("Dialtone endpoint alive but no cached ticket to re-register");
            }
            return;
        }
        if (dialtoneChannel != null) {
            LOGGER.info("Dialtone endpoint was unhealthy, recreating");
            try { dialtoneChannel.close(); } catch (Throwable ignored) {}
            dialtoneChannel = null;
        }
        bindDialtoneServer(streamChannel);
    }

    private void bindDialtoneServer(Channel streamChannel) {
        LOGGER.info("Binding new Dialtone endpoint");
        new ServerBootstrap()
                .channel(DialtoneServerChannel.class)
                .handler(new ChannelInboundHandlerAdapter() {
                    @Override
                    public void userEventTriggered(ChannelHandlerContext ctx, Object evt) throws Exception {
                        super.userEventTriggered(ctx, evt);
                        if (evt instanceof DialtoneAddress addr) {
                            String ticket = addr.actualAddress;
                            if (Config.INSTANCE.dialtoneSanitizeTicket.value()) {
                                ticket = Endpoint.sanitizeTicket(ticket);
                            }
                            String fullTicket = "v1_" + ticket;
                            cachedTicket = fullTicket;
                            streamChannel
                                    .writeAndFlush(new QuiclimeControlCodec.DialtoneRegisterTicketMessageServerbound(fullTicket))
                                    .addListener(ignored -> LOGGER.info("notified server of our ticket"));
                        }
                    }
                })
                .childHandler(new ChannelInitializer<>() {
                    @Override
                    protected void initChannel(Channel ch) {
                        ch.pipeline().addLast("voiceRouter",
                                new link.e4all.voice.VoiceStreamRouter(handler));
                    }
                })
                .group(group)
                .localAddress(new DialtoneAddress(""))
                .bind()
                .addListener(dialtoneChannelFuture -> {
                    if (!dialtoneChannelFuture.isSuccess()) {
                        fail(dialtoneChannelFuture.cause());
                        return;
                    }
                    dialtoneChannel = (DialtoneServerChannel) dialtoneChannelFuture.get();
                });
    }

    private void startKeepalive(QuicChannel channel) {
        cancelKeepalive();
        int interval = getKeepaliveInterval();
        keepaliveFuture = channel.eventLoop().scheduleAtFixedRate(() -> {
            if (!channel.isActive()) {
                cancelKeepalive();
                return;
            }
            QuicStreamChannel ctrlStream = controlStreamChannel;
            if (ctrlStream == null || !ctrlStream.isActive()) {
                LOGGER.debug("Keepalive skipped: control stream not available");
                return;
            }
            try {
                ctrlStream.writeAndFlush(new QuiclimeControlCodec.ProbeCapabilitiesMessageServerbound())
                        .addListener(f -> {
                            if (!f.isSuccess()) {
                                LOGGER.warn("Keepalive probe_capabilities write failed", f.cause());
                            }
                        });
                int missed = missedKeepaliveCount.incrementAndGet();
                if (missed >= 3) {
                    LOGGER.warn("Relay link unhealthy: {} consecutive keepalive probes unanswered; recycling the relay connection", missed);
                    if (missed == 3) {
                        try {
                            channel.close();
                        } catch (Throwable t) {
                            LOGGER.debug("e4all: error closing unhealthy relay channel", t);
                        }
                    }
                }
            } catch (Throwable t) {
                LOGGER.warn("Keepalive probe failed", t);
            }
        }, interval, interval, TimeUnit.SECONDS);
    }

    private void cancelKeepalive() {
        ScheduledFuture<?> future = keepaliveFuture;
        if (future != null && !future.isCancelled()) {
            future.cancel(false);
        }
        keepaliveFuture = null;
    }

    private void cancelConnectWatchdog() {
        ScheduledFuture<?> future = connectWatchdogFuture;
        if (future != null && !future.isCancelled()) {
            future.cancel(false);
        }
        connectWatchdogFuture = null;
    }

    private void cancelScheduledTasks() {
        cancelKeepalive();
        cancelConnectWatchdog();
    }

    private void closeVoiceStreams() {
        link.e4all.voice.VoiceConnectionManager.INSTANCE.closeAll();
    }

    private void startConnectWatchdog(EventLoop loop) {
        cancelConnectWatchdog();
        int timeoutMs = getRelayConnectTimeoutMs();
        connectWatchdogFuture = loop.schedule(() -> {
            connectWatchdogFuture = null;
            if (quicChannel != null) {
                return;
            }
            State current = state;
            if (current == State.STOPPING || current == State.STOPPED) {
                return;
            }
            LOGGER.warn("Relay connect did not complete within {} ms, treating it as failed", timeoutMs);
            DatagramChannel dc = datagramChannel;
            datagramChannel = null;
            if (dc != null) {
                try {
                    dc.close();
                } catch (Throwable t) {
                    LOGGER.debug("e4all: error closing datagram channel after connect timeout", t);
                }
            }
            fail(new java.util.concurrent.TimeoutException("relay connect timed out after " + timeoutMs + " ms"));
        }, timeoutMs, TimeUnit.MILLISECONDS);
    }

    private static UnsatisfiedLinkError findNativeLoadError(Throwable t) {
        Throwable cursor = t;
        while (cursor != null) {
            if (cursor instanceof UnsatisfiedLinkError error) return error;
            cursor = cursor.getCause();
        }
        return null;
    }

    private static Component withDiscordHelp(Component message) {
        Component discordLink = Mirror.style(
                Mirror.literal(E4allClient.DISCORD_URL),
                ChatFormatting.AQUA,
                true,
                Mirror.openUrlEvent(E4allClient.DISCORD_URL),
                null
        );
        return Mirror.append(
                Mirror.append(message, Mirror.translatable("text.e4all_minecraft.help.discordSuffix")),
                discordLink
        );
    }

    private void stopWithRelayLostMessage() {
        State current = state;
        if (current == State.STOPPING || current == State.STOPPED) return;
        state = State.STOPPED;
        failureCause = null;
        cancelScheduledTasks();
        cleanupChannels();
        closeVoiceStreams();
        stopFuture.complete(null);
        LOGGER.warn("e4all: relay connection lost, session stopped");
        if (Agnos.isClient()) {
            Mirror.addMessage(withDiscordHelp(
                    Mirror.translatable("text.e4all_minecraft.relayLostShort")));
        }
    }

    private void fail(Throwable e) {
        State current = state;
        if (current == State.STOPPING || current == State.STOPPED) return;
        state = State.STOPPED;
        failureCause = e;
        cancelScheduledTasks();
        cleanupChannels();
        closeVoiceStreams();
        stopFuture.complete(null);

        boolean nativeError = findNativeLoadError(e) != null;
        E4allClient.LOGGER.error("e4all: relay session failed" + (nativeError ? " (native library load failure)" : ""), e);

        if (Agnos.isClient()) {
            String reason = e.getClass().getSimpleName();
            String message = e.getMessage();
            if (message != null && !message.isBlank()) {
                reason = reason + ": " + message;
            }
            Component text = Mirror.translatable("text.e4all_minecraft.hostFailed", reason);
            if (nativeError) {
                text = Mirror.append(text, Mirror.translatable("text.e4all_minecraft.hostFailed.nativeHint"));
            }

            Mirror.addMessage(withDiscordHelp(text));
        }
    }

    private void failWithDiagnostics(Throwable e) {
        UnsatisfiedLinkError linkError = findNativeLoadError(e);

        if (linkError != null) {
            AndroidDetector.DetectionResult androidCheck = AndroidDetector.detect();
            if (androidCheck.isAndroid()) {
                E4allClient.LOGGER.error("e4all: Failed to load the QUIC native library on Android. " +
                        "Make sure the Android native download completed and the verified cache is readable. " +
                        "Detection: {}. Linker error: {}", androidCheck.reason(), linkError.getMessage(), e);
            } else {
                E4allClient.LOGGER.error("e4all: Failed to load native QUIC library. " +
                        "Platform: os.name={}, os.arch={}, java.vm.name={}. Linker error: {}",
                        System.getProperty("os.name", "unknown"),
                        System.getProperty("os.arch", "unknown"),
                        System.getProperty("java.vm.name", "unknown"),
                        linkError.getMessage(), e);
            }
        }
        fail(e);
    }

    private static void afterCloseIfPresent(Channel channel, Consumer<Boolean> callback) {
        if (channel == null) {
            callback.accept(false);
        } else {
            channel.close().addListener(it -> callback.accept(true));
        }
    }

    public CompletableFuture<Void> stop() {
        if (state == State.STOPPED) {
            stopFuture.complete(null);
            return stopFuture;
        }
        if (!stopInitiated.compareAndSet(false, true)) {
            return stopFuture;
        }
        state = State.STOPPING;
        cancelScheduledTasks();
        controlStreamChannel = null;
        closeVoiceStreams();
        // async, a stuck native close would freeze the game here
        afterCloseIfPresent(dialtoneChannel, q -> afterCloseIfPresent(quicChannel, a -> afterCloseIfPresent(datagramChannel, b -> markStopped())));
        scheduleStopWatchdog();
        return stopFuture;
    }

    public void stopSync() {
        CompletableFuture<Void> future = stop();
        try {
            future.get(STOP_WATCHDOG_MS + 500L, TimeUnit.MILLISECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            markStopped();
        } catch (Throwable t) {
            LOGGER.warn("e4all: timed out waiting for relay stop; forcing stopped", t);
            markStopped();
        }
    }

    private void markStopped() {
        if (state != State.STOPPED) {
            state = State.STOPPED;
            LOGGER.info("e4all: relay session stopped");
        }
        stopFuture.complete(null);
    }

    // a stuck native close must not leave the session in STOPPING forever
    private void scheduleStopWatchdog() {
        CompletableFuture.delayedExecutor(STOP_WATCHDOG_MS, TimeUnit.MILLISECONDS).execute(() -> {
            if (state == State.STOPPING) {
                LOGGER.warn("e4all: relay teardown stuck for {} ms, forcing stopped", STOP_WATCHDOG_MS);
                markStopped();
            }
        });
    }

    private void cleanupChannels() {
        controlStreamChannel = null;
        try {
            if (dialtoneChannel != null && dialtoneChannel.isOpen()) {
                dialtoneChannel.close();
            }
        } catch (Throwable e) {
            LOGGER.warn("Error closing dialtone channel during cleanup", e);
        }
        dialtoneChannel = null;
        try {
            if (quicChannel != null && quicChannel.isOpen()) {
                quicChannel.close();
            }
        } catch (Throwable e) {
            LOGGER.warn("Error closing QUIC channel during cleanup", e);
        }
        quicChannel = null;
        try {
            if (datagramChannel != null && datagramChannel.isOpen()) {
                datagramChannel.close();
            }
        } catch (Throwable e) {
            LOGGER.warn("Error closing datagram channel during cleanup", e);
        }
        datagramChannel = null;
    }

    private static InetAddress resolvePreferIpv4(String host) throws java.net.UnknownHostException {
        if (AndroidDetector.isAndroid()) {
            try {
                return NetDns.resolve(host);
            } catch (Throwable t) {
                LOGGER.warn("e4all: Android DNS lookup for {} failed, retrying system resolver", host);
            }
        }
        InetAddress[] all = InetAddress.getAllByName(host);
        for (InetAddress addr : all) {
            if (addr instanceof Inet4Address) {
                return addr;
            }
        }
        return all[0];
    }
}
