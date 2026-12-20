package link.e4all.voice;

import io.netty.bootstrap.Bootstrap;
import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;
import io.netty.channel.ChannelFuture;
import io.netty.channel.ChannelInboundHandlerAdapter;
import io.netty.handler.codec.LengthFieldBasedFrameDecoder;
import io.netty.handler.codec.LengthFieldPrepender;
import io.netty.util.ReferenceCountUtil;
import link.e4all.AndroidDetector;
import link.e4all.E4allClient;
import link.e4all.Mirror;
import link.e4all.dialtone.DialtoneAddress;
import link.e4all.dialtone.DialtoneChannel;
import net.minecraft.client.Minecraft;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

public final class ClientVoiceNegotiator {
    public static final ClientVoiceNegotiator INSTANCE = new ClientVoiceNegotiator();

    private static final long CONNECT_TIMEOUT_MS = 20_000;
    private static final int MAX_QUEUED_PACKETS = 256;
    private static final long HELLO_TIMEOUT_MS = 10_000;
    private static final int MAX_HELLO_RETRIES = 3;

    private static final ScheduledExecutorService WATCHDOG =
            Executors.newSingleThreadScheduledExecutor(r -> {
                Thread t = new Thread(r, "e4all-voice-hello-watchdog");
                t.setDaemon(true);
                return t;
            });

    private static final ExecutorService DIAL_EXECUTOR =
            Executors.newCachedThreadPool(r -> {
                Thread t = new Thread(r, "e4all-voice-dial");
                t.setDaemon(true);
                return t;
            });

    private static final long LATE_RECOVERY_WINDOW_MS = 120_000L;
    private static final long RTT_PING_TIMEOUT_MS = 5_000L;
    private static final int MAX_AUTO_RECONNECTS = 2;
    private static final long AUTO_RECONNECT_DELAY_MS = 3_000L;
    private static final long STABLE_CONNECTION_RESET_MS = 30_000L;
    private static final int VOICE_STUN_TIMEOUT_MS = 1500;
    private static final int VOICE_PUNCH_DURATION_MS = 3500;
    private static final int VOICE_PUNCH_INTERVAL_MS = 40;
    private static final int VOICE_PUNCH_DELAY_MS = 150;

    private record PendingVoicePunch(String ticket, String[] hostAddrs, long createdAtMs) {}
    private static final AtomicReference<PendingVoicePunch> PENDING_VOICE_HOST = new AtomicReference<>();

    public static void stashPendingHostAddrs(String ticket, String[] hostAddrs) {
        if (ticket == null || ticket.isBlank() || hostAddrs == null || hostAddrs.length == 0) {
            PENDING_VOICE_HOST.set(null);
            return;
        }
        PENDING_VOICE_HOST.set(new PendingVoicePunch(ticket, hostAddrs, System.currentTimeMillis()));
    }

    public static String[] consumePendingHostAddrs(String ticket) {
        PendingVoicePunch pending = PENDING_VOICE_HOST.getAndSet(null);
        if (pending == null) {
            return new String[0];
        }
        if (System.currentTimeMillis() - pending.createdAtMs() > 30_000L) {
            return new String[0];
        }
        if (ticket != null && pending.ticket() != null && !pending.ticket().equals(ticket)) {
            return new String[0];
        }
        return pending.hostAddrs();
    }

    private volatile DialtoneChannel voiceChannel;
    private volatile ChannelFuture activeDialFuture;
    private volatile ScheduledFuture<?> activeDialTimeout;
    private volatile ScheduledFuture<?> lateDialCutoffTimeout;
    private final AtomicReference<ScheduledFuture<?>> activeAutoReconnect = new AtomicReference<>();
    private final AtomicInteger autoReconnectAttempts = new AtomicInteger(0);
    private volatile boolean autoReconnectPending = false;
    private volatile long connectedAtMs = 0L;
    private volatile boolean negotiating = false;
    private volatile boolean connectedMessageShown = false;
    private final AtomicBoolean failureMessageShown = new AtomicBoolean(false);
    private final AtomicReference<LinkedBlockingQueue<VoiceDataPacket>> receiveQueue = new AtomicReference<>();
    private final java.util.concurrent.atomic.AtomicLong helloGeneration = new java.util.concurrent.atomic.AtomicLong();
    private final java.util.concurrent.atomic.AtomicLong dialGeneration = new java.util.concurrent.atomic.AtomicLong();
    private volatile boolean stopped = false;
    private volatile long offerAcceptedAtMs = 0L;
    private volatile boolean offerSeen = false;
    private volatile int helloRetries = 0;
    private volatile boolean negotiationFailed = false;

    private ClientVoiceNegotiator() {}

    public void sendHello() {
        sendHello(true);
    }

    private void sendHello(boolean resetAutoReconnect) {
        if (resetAutoReconnect) {
            cancelAutoReconnect();
            autoReconnectAttempts.set(0);
        }
        boolean hasVoiceClient = VoiceBridge.hasSvc();
        stopped = false;
        negotiationFailed = false;
        connectedMessageShown = false;
        failureMessageShown.set(false);
        offerSeen = false;
        helloRetries = 0;
        E4allClient.LOGGER.info("e4all voice: sending HELLO (hasVoiceClient={})", hasVoiceClient);
        VoiceControl.sendToServer(VoiceControl.encodeHello(hasVoiceClient));
        scheduleHelloWatchdog();
        if (hasVoiceClient && !AndroidDetector.isAndroid()) {
            CompletableFuture.runAsync(() -> {
                try {
                    VoiceEndpointStack.INSTANCE.getOrCreate();
                } catch (Throwable t) {
                    E4allClient.LOGGER.debug("e4all voice: pre-warming voice endpoint failed", t);
                }
            }, DIAL_EXECUTOR);
        }
    }

    private void scheduleHelloWatchdog() {
        final long generation = helloGeneration.incrementAndGet();
        long delayMs = HELLO_TIMEOUT_MS * (helloRetries + 1);
        WATCHDOG.schedule(() -> {
            if (helloGeneration.get() != generation) return;
            onHelloTimeout();
        }, delayMs, TimeUnit.MILLISECONDS);
    }

    private void onHelloTimeout() {
        DialtoneChannel ch = voiceChannel;
        if (ch != null && ch.isActive()) return;
        E4allClient.LOGGER.warn(
                "e4all voice: no OFFER from the host {} ms after HELLO (offerSeen={}, retries={}) - the e4all:voice control channel is not getting through; "
                        + "check that both players run the same e4all build for this Minecraft version",
                HELLO_TIMEOUT_MS * (helloRetries + 1), offerSeen, helloRetries);
        if (helloRetries >= MAX_HELLO_RETRIES) {
            negotiationFailed = true;
            E4allClient.LOGGER.error(
                    "e4all voice: voice negotiation failed permanently - {} HELLO attempts produced no OFFER",
                    helloRetries + 1);
            reportFailure(VoiceFailure.NEGOTIATION_TIMEOUT);
            return;
        }
        helloRetries++;
        E4allClient.LOGGER.info("e4all voice: re-sending HELLO (retry {} of {})", helloRetries, MAX_HELLO_RETRIES);
        VoiceControl.sendToServer(VoiceControl.encodeHello(VoiceBridge.hasSvc()));
        scheduleHelloWatchdog();
    }

    public void onOffer(byte transport, String ticket, List<String> candidates,
                        VoiceFailure failure) {
        offerSeen = true;
        negotiationFailed = false;
        helloGeneration.incrementAndGet();
        E4allClient.LOGGER.info("e4all voice: OFFER received (transport={}, ticket={}, candidates={}, failure={})",
                transport, ticket.isEmpty() ? "<none>" : ticket.substring(0, Math.min(20, ticket.length())) + "...",
                candidates.size(), failure != null ? failure.logTag : "none");

        if (failure != null) {
            E4allClient.LOGGER.warn("e4all voice: host reported voice failure: {}", failure.logTag);
            reportFailure(failure);
            return;
        }

        if (transport == VoiceControl.TRANSPORT_NONE) {
            E4allClient.LOGGER.info("e4all voice: host offered TRANSPORT_NONE, voice disabled");
            reportFailure(VoiceFailure.TRANSPORT_UNAVAILABLE);
            return;
        }

        if (transport == VoiceControl.TRANSPORT_DIALTONE) {
            if (AndroidDetector.isAndroid()) {
                E4allClient.LOGGER.info("e4all voice: Android client cannot use Dialtone, reporting back");
                VoiceControl.sendToServer(VoiceControl.encodeResult(
                        false, VoiceControl.TRANSPORT_DIALTONE, 0,
                        VoiceFailure.TRANSPORT_UNAVAILABLE, List.of()));
                reportFailure(VoiceFailure.TRANSPORT_UNAVAILABLE);
                return;
            }
            if (voiceChannel != null && voiceChannel.isActive()) {
                E4allClient.LOGGER.debug("e4all voice: OFFER received while voice channel is already active; ignoring");
                return;
            }
            if (negotiating) {
                E4allClient.LOGGER.warn("e4all voice: OFFER received while already negotiating; ignoring duplicate");
                return;
            }
            negotiating = true;
            dialGeneration.incrementAndGet();
            offerAcceptedAtMs = System.currentTimeMillis();
            dialDialtone(ticket, candidates, dialGeneration.get());
        } else if (transport == VoiceControl.TRANSPORT_UDP) {
            E4allClient.LOGGER.info("e4all voice: UDP transport offered but not implemented yet");
            VoiceControl.sendToServer(VoiceControl.encodeResult(
                    false, VoiceControl.TRANSPORT_UDP, 0,
                    VoiceFailure.TRANSPORT_UNAVAILABLE, List.of()));
            reportFailure(VoiceFailure.TRANSPORT_UNAVAILABLE);
        } else {
            E4allClient.LOGGER.warn("e4all voice: unknown transport {} offered; reporting failure", transport);
            VoiceControl.sendToServer(VoiceControl.encodeResult(
                    false, transport, 0,
                    VoiceFailure.TRANSPORT_UNAVAILABLE, List.of()));
            reportFailure(VoiceFailure.TRANSPORT_UNAVAILABLE);
        }
    }

    private void dialDialtone(String ticket, List<String> hostCandidates, long gen) {
        cancelActiveDial(false);
        String[] hostAddrs = hostCandidates == null ? new String[0] : hostCandidates.stream()
                .filter(c -> c != null && !c.isBlank())
                .map(String::trim)
                .distinct()
                .toArray(String[]::new);

        if (hostAddrs.length == 0) {
            stashPendingHostAddrs(null, null);
            startDialtoneBootstrap(ticket, gen);
            return;
        }

        CompletableFuture.runAsync(() -> {
            if (stopped || dialGeneration.get() != gen || !isSessionAlive()) {
                return;
            }
            try {
                link.e4mc.iroh.Endpoint ep = VoiceEndpointStack.INSTANCE.getOrCreate();
                if (ep != null && ep.supportsHolePunch()) {
                    String[] stunServers = link.e4all.p2p.HolePunchCoordinator.toStunServerStrings(
                            link.e4all.Config.INSTANCE.stunServers.value());
                    if (stunServers.length > 0) {
                        try {
                            String reflexiveRaw = ep.discoverReflexive(stunServers, VOICE_STUN_TIMEOUT_MS)
                                    .get(VOICE_STUN_TIMEOUT_MS + 500L, TimeUnit.MILLISECONDS);
                            link.e4all.p2p.DirectCandidate reflexive = link.e4all.p2p.HolePunchCoordinator
                                    .parseReflexiveAddr(reflexiveRaw, System.currentTimeMillis());
                            if (reflexive != null) {
                                String[] guestAddrs = link.e4all.p2p.HolePunchCoordinator
                                        .toSocketAddrStrings(List.of(reflexive));
                                if (guestAddrs.length > 0) {
                                    E4allClient.LOGGER.info("e4all voice: guest voice STUN candidate discovered: {}",
                                            reflexive.formatCompact());
                                    VoiceControl.sendToServer(VoiceControl.encodePunch(
                                            List.of(guestAddrs), VOICE_PUNCH_DELAY_MS));
                                }
                            }
                        } catch (Throwable stunErr) {
                            E4allClient.LOGGER.debug("e4all voice: guest voice STUN discovery skipped: {}",
                                    stunErr.getMessage());
                        }
                    }
                    if (stopped || dialGeneration.get() != gen || !isSessionAlive()) {
                        return;
                    }
                    long punchAtMs = System.currentTimeMillis() + VOICE_PUNCH_DELAY_MS;
                    ep.punchPeers(hostAddrs, punchAtMs, VOICE_PUNCH_DURATION_MS, VOICE_PUNCH_INTERVAL_MS)
                            .exceptionally(err -> {
                                E4allClient.LOGGER.debug("e4all voice: guest punchPeers failed: {}", err.getMessage());
                                return 0;
                            });
                    E4allClient.LOGGER.info(
                            "e4all voice: guest scheduled UDP hole-punch burst to {} host voice candidate(s) (delay={}ms)",
                            hostAddrs.length, VOICE_PUNCH_DELAY_MS);
                }
            } catch (Throwable t) {
                E4allClient.LOGGER.debug("e4all voice: voice hole-punch preparation skipped: {}", t.getMessage());
            }
            if (stopped || dialGeneration.get() != gen || !isSessionAlive()) {
                return;
            }
            stashPendingHostAddrs(ticket, hostAddrs);
            startDialtoneBootstrap(ticket, gen);
        }, DIAL_EXECUTOR);
    }

    private void startDialtoneBootstrap(String ticket, long gen) {
        final AtomicBoolean resultSent = new AtomicBoolean(false);
        try {
            E4allClient.LOGGER.info("e4all voice: dialing Dialtone voice endpoint");

            Bootstrap bs = new Bootstrap()
                    .group(VoiceEndpointStack.INSTANCE.group())
                    .channel(DialtoneChannel.class)
                    .handler(new ChannelInboundHandlerAdapter());

            ChannelFuture connectFuture = bs.connect(new DialtoneAddress(ticket, DialtoneAddress.VOICE_ALPN));
            activeDialFuture = connectFuture;

            activeDialTimeout = WATCHDOG.schedule(() -> {
                if (stopped || dialGeneration.get() != gen) return;
                if (resultSent.compareAndSet(false, true)) {
                    E4allClient.LOGGER.warn("e4all voice: dial timed out after {}ms; waiting for late connection", CONNECT_TIMEOUT_MS);
                    negotiating = false;
                    VoiceControl.sendToServer(VoiceControl.encodeResult(
                            false, VoiceControl.TRANSPORT_DIALTONE, 0,
                            VoiceFailure.TIMEOUT, List.of()));
                    reportFailure(VoiceFailure.TIMEOUT);
                }
            }, CONNECT_TIMEOUT_MS, TimeUnit.MILLISECONDS);

            lateDialCutoffTimeout = WATCHDOG.schedule(() -> {
                if (!connectFuture.isDone()) {
                    E4allClient.LOGGER.warn("e4all voice: cancelling stalled Dialtone dial after {}ms recovery window", LATE_RECOVERY_WINDOW_MS);
                    connectFuture.cancel(false);
                    try { connectFuture.channel().close(); } catch (Throwable ignored) {}
                }
            }, LATE_RECOVERY_WINDOW_MS, TimeUnit.MILLISECONDS);

            connectFuture.addListener((ChannelFuture future) -> onDialConnectComplete(future, gen, resultSent));
        } catch (Throwable t) {
            onDialFailure(null, gen, resultSent, t);
        }
    }

    private void onDialConnectComplete(ChannelFuture future, long gen, AtomicBoolean resultSent) {
        if (activeDialFuture == future) {
            activeDialFuture = null;
        }
        cancelScheduled(lateDialCutoffTimeout);
        lateDialCutoffTimeout = null;

        if (!future.isSuccess()) {
            onDialFailure((DialtoneChannel) future.channel(), gen, resultSent, future.cause());
            return;
        }

        DialtoneChannel ch = (DialtoneChannel) future.channel();
        if (stopped || dialGeneration.get() != gen || !isSessionAlive()) {
            E4allClient.LOGGER.debug("e4all voice: negotiation ended before the dial completed; closing the channel");
            cancelScheduled(activeDialTimeout);
            negotiating = false;
            ch.close();
            return;
        }

        try {
            ByteBuf header = ch.alloc().buffer(VoiceFraming.HEADER_LEN);
            try {
                header.writeBytes(VoiceFraming.MAGIC);
                header.writeByte(VoiceFraming.VERSION);
            } catch (Throwable t) {
                ReferenceCountUtil.safeRelease(header);
                throw t;
            }
            ch.writeAndFlush(header).addListener((ChannelFuture headerFuture) -> {
                if (!headerFuture.isSuccess()) {
                    onDialFailure(ch, gen, resultSent, headerFuture.cause());
                    return;
                }
                if (stopped || dialGeneration.get() != gen || !isSessionAlive()) {
                    ch.close();
                    negotiating = false;
                    return;
                }
                try {
                    ch.pipeline().addLast("voiceFrameDecoder",
                            new LengthFieldBasedFrameDecoder(65535, 0, 2, 0, 2));
                    ch.pipeline().addLast("voiceFrameEncoder",
                            new LengthFieldPrepender(2));
                    ch.pipeline().addLast("voiceHandler",
                            new VoiceClientStreamHandler(() -> enqueuePoisonPill(receiveQueue.get())));

                    byte[] handshake = VoiceFraming.createHandshake(getPlayerUuid());
                    ByteBuf handshakeBuf = ch.alloc().buffer(handshake.length);
                    try {
                        handshakeBuf.writeBytes(handshake);
                    } catch (Throwable t) {
                        ReferenceCountUtil.safeRelease(handshakeBuf);
                        throw t;
                    }
                    ch.writeAndFlush(handshakeBuf).addListener((ChannelFuture hsFuture) -> {
                        if (!hsFuture.isSuccess()) {
                            onDialFailure(ch, gen, resultSent, hsFuture.cause());
                            return;
                        }
                        measureRttAsync(ch).whenComplete((rttMs, rttErr) ->
                                completeDialtoneDial(ch, gen, rttMs != null ? rttMs : 0, resultSent));
                    });
                } catch (Throwable t) {
                    onDialFailure(ch, gen, resultSent, t);
                }
            });
        } catch (Throwable t) {
            onDialFailure(ch, gen, resultSent, t);
        }
    }

    private void completeDialtoneDial(DialtoneChannel ch, long gen, int rttMs, AtomicBoolean resultSent) {
        cancelScheduled(activeDialTimeout);
        activeDialTimeout = null;
        negotiating = false;

        if (!ch.isActive()) {
            onDialFailure(ch, gen, resultSent, new IllegalStateException("Dialtone voice channel closed during handshake"));
            return;
        }
        if (stopped || dialGeneration.get() != gen || !isSessionAlive()) {
            E4allClient.LOGGER.debug("e4all voice: negotiation ended before the dial completed; closing the channel");
            ch.close();
            return;
        }

        if (resultSent.compareAndSet(false, true)) {
            voiceChannel = ch;
            reportSuccess(VoiceControl.TRANSPORT_DIALTONE, rttMs);
            E4allClient.LOGGER.info("e4all voice: Dialtone voice connected (RTT {}ms)", rttMs);
            DialtoneClientVoicechatSocket activeSocket = DialtoneClientVoicechatSocket.getActiveInstance();
            if (activeSocket != null) {
                activeSocket.flushPending(ch);
            }
            VoiceControl.sendToServer(VoiceControl.encodeResult(
                    true, VoiceControl.TRANSPORT_DIALTONE, rttMs,
                    null, List.of()));
            return;
        }

        DialtoneChannel current = voiceChannel;
        boolean newerChannelActive = current != null && current.isActive() && current != ch;
        long elapsedMs = System.currentTimeMillis() - offerAcceptedAtMs;
        if (newerChannelActive) {
            E4allClient.LOGGER.warn("e4all voice: late dial superseded by a newer voice channel");
            ch.close();
        } else if (elapsedMs > LATE_RECOVERY_WINDOW_MS) {
            E4allClient.LOGGER.warn("e4all voice: late dial finished {}ms after the OFFER, beyond recovery window", elapsedMs);
            ch.close();
        } else {
            E4allClient.LOGGER.info("e4all voice: adopting late Dialtone connection ({}ms after OFFER)", elapsedMs);
            voiceChannel = ch;
            negotiationFailed = false;
            reportSuccess(VoiceControl.TRANSPORT_DIALTONE, rttMs);
            DialtoneClientVoicechatSocket lateSocket = DialtoneClientVoicechatSocket.getActiveInstance();
            if (lateSocket != null) {
                lateSocket.flushPending(ch);
            }
            VoiceControl.sendToServer(VoiceControl.encodeResult(
                    true, VoiceControl.TRANSPORT_DIALTONE, rttMs,
                    null, List.of()));
        }
    }

    private void onDialFailure(DialtoneChannel ch, long gen, AtomicBoolean resultSent, Throwable t) {
        cancelScheduled(activeDialTimeout);
        activeDialTimeout = null;
        cancelScheduled(lateDialCutoffTimeout);
        lateDialCutoffTimeout = null;
        negotiating = false;

        if (!stopped && dialGeneration.get() == gen) {
            E4allClient.LOGGER.error("e4all voice: Dialtone voice dial failed", t);
            // Retry with a fresh host ticket after a dial failure.
            int attempt = autoReconnectAttempts.incrementAndGet();
            if (attempt <= MAX_AUTO_RECONNECTS && VoiceBridge.hasSvc()
                    && !AndroidDetector.isAndroid() && isSessionAlive()) {
                autoReconnectPending = true;
                long delayMs = AUTO_RECONNECT_DELAY_MS * attempt;
                long expectedGen = dialGeneration.get();
                E4allClient.LOGGER.warn(
                        "e4all voice: renegotiating voice after dial failure (attempt {}/{}) in {}ms; "
                                + "requesting a fresh ticket from the host",
                        attempt, MAX_AUTO_RECONNECTS, delayMs);
                cancelAutoReconnect();
                ScheduledFuture<?> scheduled = WATCHDOG.schedule(() -> {
                    if (stopped || dialGeneration.get() != expectedGen || !isSessionAlive()) return;
                    if (negotiating || (voiceChannel != null && voiceChannel.isActive())) return;
                    executeRetry(false);
                }, delayMs, TimeUnit.MILLISECONDS);
                activeAutoReconnect.set(scheduled);
            } else {
                autoReconnectPending = false;
                E4allClient.LOGGER.warn("e4all voice: Dialtone voice dial failed (renegotiation exhausted)");
                reportFailure(VoiceFailure.TRANSPORT_UNAVAILABLE);
            }
            if (resultSent.compareAndSet(false, true)) {
                VoiceControl.sendToServer(VoiceControl.encodeResult(
                        false, VoiceControl.TRANSPORT_DIALTONE, 0,
                        VoiceFailure.TRANSPORT_UNAVAILABLE, List.of()));
            }
        }
        if (ch != null) {
            try { ch.close(); } catch (Throwable ignored) {}
        }
    }

    private CompletableFuture<Integer> measureRttAsync(DialtoneChannel ch) {
        CompletableFuture<Integer> result = new CompletableFuture<>();
        try {
            CompletableFuture<Long> pongFuture = new CompletableFuture<>();
            ch.attr(VoiceStreamHandler.PONG_FUTURE).set(pongFuture);

            byte[] ping = VoiceFraming.createPing(System.nanoTime());
            ByteBuf pingBuf = ch.alloc().buffer(ping.length);
            try {
                pingBuf.writeBytes(ping);
            } catch (Throwable t) {
                ReferenceCountUtil.safeRelease(pingBuf);
                throw t;
            }

            ScheduledFuture<?> pingTimeout = WATCHDOG.schedule(
                    () -> pongFuture.complete(0L), RTT_PING_TIMEOUT_MS, TimeUnit.MILLISECONDS);

            pongFuture.whenComplete((rttNanos, err) -> {
                pingTimeout.cancel(false);
                ch.attr(VoiceStreamHandler.PONG_FUTURE).set(null);
                if (err != null || rttNanos == null || rttNanos < 0L) {
                    result.complete(0);
                } else {
                    result.complete((int) (rttNanos / 1_000_000L));
                }
            });

            ch.writeAndFlush(pingBuf).addListener(f -> {
                if (!f.isSuccess()) {
                    pongFuture.complete(0L);
                }
            });
        } catch (Throwable t) {
            E4allClient.LOGGER.debug("e4all voice: RTT measurement failed, defaulting to 0", t);
            ch.attr(VoiceStreamHandler.PONG_FUTURE).set(null);
            result.complete(0);
        }
        return result;
    }

    private void cancelActiveDial(boolean closeChannel) {
        cancelScheduled(activeDialTimeout);
        activeDialTimeout = null;
        cancelScheduled(lateDialCutoffTimeout);
        lateDialCutoffTimeout = null;
        ChannelFuture pending = activeDialFuture;
        activeDialFuture = null;
        if (pending != null) {
            pending.cancel(false);
            if (closeChannel && pending.channel() != null) {
                try { pending.channel().close(); } catch (Throwable ignored) {}
            }
        }
    }

    private void cancelAutoReconnect() {
        cancelScheduled(activeAutoReconnect.getAndSet(null));
    }

    private static void cancelScheduled(ScheduledFuture<?> future) {
        if (future != null) {
            future.cancel(false);
        }
    }

    public void onReady(boolean ok, byte transport, int rttMs, VoiceFailure failure) {
        if (ok) {
            E4allClient.LOGGER.info("e4all voice: READY - voice connected via {} (RTT {}ms)",
                    transportName(transport), rttMs);
            DialtoneChannel current = voiceChannel;
            if (current != null && current.isActive()) {
                reportSuccess(transport, rttMs);
            } else {
                E4allClient.LOGGER.debug("e4all voice: ignoring stale READY success without an active voice stream");
            }
        } else {
            E4allClient.LOGGER.warn("e4all voice: READY - voice failed (failure={})",
                    failure != null ? failure.logTag : "unknown");
            if (autoReconnectPending) return;
            if (voiceChannel == null || !voiceChannel.isActive()) {
                reportFailure(failure);
            } else {
                E4allClient.LOGGER.debug("e4all voice: ignoring stale READY failure after the voice stream connected");
            }
        }
    }

    public void onVoiceChannelClosed(io.netty.channel.Channel closedChannel) {
        if (voiceChannel != closedChannel) return;
        voiceChannel = null;
        if (stopped || !isSessionAlive()) return;
        negotiating = false;
        long connectedDurationMs = connectedAtMs > 0L ? (System.currentTimeMillis() - connectedAtMs) : 0L;
        connectedAtMs = 0L;
        if (connectedDurationMs >= STABLE_CONNECTION_RESET_MS) {
            autoReconnectAttempts.set(0);
        }
        int attempt = autoReconnectAttempts.incrementAndGet();
        if (attempt <= MAX_AUTO_RECONNECTS && VoiceBridge.hasSvc() && !AndroidDetector.isAndroid()) {
            long delayMs = AUTO_RECONNECT_DELAY_MS * attempt;
            long gen = dialGeneration.get();
            E4allClient.LOGGER.warn(
                    "e4all voice: active Dialtone voice channel closed unexpectedly; scheduling auto-reconnect (attempt {}/{}) in {}ms",
                    attempt, MAX_AUTO_RECONNECTS, delayMs);
            cancelAutoReconnect();
            ScheduledFuture<?> scheduled = WATCHDOG.schedule(() -> {
                if (stopped || dialGeneration.get() != gen || !isSessionAlive()) return;
                if (negotiating || (voiceChannel != null && voiceChannel.isActive())) return;
                executeRetry(false);
            }, delayMs, TimeUnit.MILLISECONDS);
            activeAutoReconnect.set(scheduled);
            return;
        }
        E4allClient.LOGGER.warn("e4all voice: active Dialtone voice channel closed unexpectedly (auto-reconnect exhausted)");
        reportFailure(VoiceFailure.TRANSPORT_UNAVAILABLE);
    }

    public void onControlPayloadFailure() {
        DialtoneChannel current = voiceChannel;
        if (current != null && current.isActive()) return;
        helloGeneration.incrementAndGet();
        negotiating = false;
        E4allClient.LOGGER.warn("e4all voice: received a malformed voice control message during negotiation");
        reportFailure(VoiceFailure.TRANSPORT_UNAVAILABLE);
    }

    private void reportFailure(VoiceFailure failure) {
        autoReconnectPending = false;
        negotiationFailed = true;
        DialtoneClientVoicechatSocket.clearPending();
        if (stopped || !isSessionAlive()) return;
        if (failureMessageShown.compareAndSet(false, true)) {
            showFailure(failure);
        }
    }

    private void reportSuccess(byte transport, int rttMs) {
        autoReconnectPending = false;
        negotiationFailed = false;
        autoReconnectAttempts.set(0);
        cancelAutoReconnect();
        failureMessageShown.set(false);
        if (!connectedMessageShown) {
            connectedAtMs = System.currentTimeMillis();
            connectedMessageShown = true;
            showSuccess(transport, rttMs);
        }
    }

    public void retry() {
        executeRetry(true);
    }

    private void executeRetry(boolean resetAutoReconnect) {
        if (!VoiceBridge.hasSvc()) {
            reportFailure(VoiceFailure.PEER_LACKS_SVC);
            return;
        }
        if (AndroidDetector.isAndroid()) {
            reportFailure(VoiceFailure.TRANSPORT_UNAVAILABLE);
            return;
        }
        E4allClient.LOGGER.info("e4all voice: retrying voice negotiation on request");
        if (resetAutoReconnect) {
            autoReconnectPending = false;
            cancelAutoReconnect();
            autoReconnectAttempts.set(0);
        }
        cancelActiveDial(true);
        DialtoneChannel ch = voiceChannel;
        voiceChannel = null;
        if (ch != null) {
            try { ch.close(); } catch (Throwable ignored) {}
        }
        dialGeneration.incrementAndGet();
        helloGeneration.incrementAndGet();
        negotiating = false;
        DialtoneClientVoicechatSocket.clearPending();
        try {
            Mirror.addMessage(Mirror.translatable("text.e4all_minecraft.voice.retrying"));
        } catch (Throwable ignored) {}
        sendHello(resetAutoReconnect);
    }

    public void stop() {
        connectedMessageShown = false;
        connectedAtMs = 0L;
        negotiating = false;
        offerSeen = false;
        stopped = true;
        autoReconnectPending = false;
        autoReconnectAttempts.set(0);
        cancelAutoReconnect();
        dialGeneration.incrementAndGet();
        helloGeneration.incrementAndGet();
        cancelActiveDial(true);
        DialtoneChannel ch = voiceChannel;
        voiceChannel = null;
        if (ch != null) {
            if (ch.isActive()) {
                try {
                    ByteBuf close = ch.alloc().buffer(1);
                    close.writeByte(VoiceFraming.MSG_CLOSE);
                    ch.writeAndFlush(close);
                } catch (Throwable ignored) {}
            }
            try { ch.close(); } catch (Throwable ignored) {}
        }
        enqueuePoisonPill(receiveQueue.getAndSet(null));
    }

    public DialtoneChannel voiceChannel() {
        return voiceChannel;
    }

    public boolean isNegotiationFailed() {
        return negotiationFailed;
    }

    public LinkedBlockingQueue<VoiceDataPacket> getOrCreateReceiveQueue() {
        LinkedBlockingQueue<VoiceDataPacket> q = receiveQueue.get();
        if (q != null) {
            q.remove(VoiceDataPacket.POISON_PILL);
            return q;
        }
        var newQ = new LinkedBlockingQueue<VoiceDataPacket>(MAX_QUEUED_PACKETS);
        if (receiveQueue.compareAndSet(null, newQ)) {
            return newQ;
        }
        LinkedBlockingQueue<VoiceDataPacket> existing = receiveQueue.get();
        existing.remove(VoiceDataPacket.POISON_PILL);
        return existing;
    }

    public boolean offerReceivedPacket(byte[] data) {
        LinkedBlockingQueue<VoiceDataPacket> q = getOrCreateReceiveQueue();
        VoiceDataPacket packet = new VoiceDataPacket(data, System.currentTimeMillis());
        boolean evicted = false;
        while (!q.offer(packet)) {
            if (q.poll() == null) {
                return false;
            }
            evicted = true;
        }
        return !evicted;
    }

    public LinkedBlockingQueue<VoiceDataPacket> resetReceiveQueue() {
        var newQ = new LinkedBlockingQueue<VoiceDataPacket>(MAX_QUEUED_PACKETS);
        LinkedBlockingQueue<VoiceDataPacket> old = receiveQueue.getAndSet(newQ);
        enqueuePoisonPill(old);
        return newQ;
    }

    public void detachReceiveQueue(LinkedBlockingQueue<VoiceDataPacket> expected) {
        receiveQueue.compareAndSet(expected, null);
    }

    static void enqueuePoisonPill(LinkedBlockingQueue<VoiceDataPacket> queue) {
        if (queue == null) return;
        if (!queue.offer(VoiceDataPacket.POISON_PILL)) {
            queue.clear();
            queue.offer(VoiceDataPacket.POISON_PILL);
        }
    }

    private static boolean isSessionAlive() {
        try {
            return Minecraft.getInstance().getConnection() != null;
        } catch (Throwable t) {
            return false;
        }
    }

    private static UUID getPlayerUuid() {
        UUID resolved = Mirror.getClientUserUuid();
        if (resolved != null) {
            return resolved;
        }
        try {
            String name = Minecraft.getInstance().getUser().getName();
            return UUID.nameUUIDFromBytes(("OfflinePlayer:" + name).getBytes(StandardCharsets.UTF_8));
        } catch (Throwable t) {
            return UUID.randomUUID();
        }
    }

    private static String transportName(byte transport) {
        return switch (transport) {
            case VoiceControl.TRANSPORT_DIALTONE -> "Direct P2P";
            case VoiceControl.TRANSPORT_UDP -> "Direct UDP";
            default -> "None";
        };
    }

    private static void showSuccess(byte transport, int rttMs) {
        try {
            Mirror.addMessage(Mirror.translatable("text.e4all_minecraft.voice.connected",
                    transportName(transport), rttMs));
        } catch (Throwable t) {
            E4allClient.LOGGER.debug("e4all voice: could not display success message", t);
        }
    }

    private static void showFailure(VoiceFailure failure) {
        try {
            if (failure != null) {
                Mirror.addMessage(Mirror.translatable(failure.langKey));
            } else {
                Mirror.addMessage(Mirror.translatable(
                        VoiceFailure.TRANSPORT_UNAVAILABLE.langKey));
            }
        } catch (Throwable t) {
            E4allClient.LOGGER.debug("e4all voice: could not display failure message", t);
        }
    }
}
