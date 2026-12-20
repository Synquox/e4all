package link.e4all.voice;

import io.netty.bootstrap.ServerBootstrap;
import io.netty.channel.Channel;
import io.netty.channel.ChannelFuture;
import io.netty.channel.ChannelFutureListener;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelInboundHandlerAdapter;
import io.netty.channel.ChannelInitializer;
import io.netty.channel.EventLoopGroup;
import io.netty.channel.local.LocalEventLoopGroup;
import io.netty.util.concurrent.DefaultThreadFactory;
import link.e4all.dialtone.DialtoneAddress;
import link.e4all.dialtone.DialtoneServerChannel;
import org.tinylog.Logger;
import org.tinylog.TaggedLogger;

import java.util.Collections;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;

public final class HostVoiceNegotiator {
    private static final TaggedLogger LOGGER = Logger.tag("e4all_legacy");
    public static final HostVoiceNegotiator INSTANCE = new HostVoiceNegotiator();

    private final EventLoopGroup voiceGroup = new LocalEventLoopGroup(1,
            new DefaultThreadFactory("e4all-voice-host", true));
    private volatile DialtoneServerChannel voiceServerChannel;
    private volatile String voiceTicket;
    private volatile List<String> voiceCandidates = Collections.emptyList();
    private final ConcurrentHashMap<UUID, NegotiationState> negotiations = new ConcurrentHashMap<UUID, NegotiationState>();

    private enum Phase { OFFERED, RESULT_RECEIVED }

    private static final class NegotiationState {
        final Phase phase;
        final byte transport;
        final long createdAtMs;

        NegotiationState(Phase phase, byte transport, long createdAtMs) {
            this.phase = phase;
            this.transport = transport;
            this.createdAtMs = createdAtMs;
        }
    }

    private static final long NEGOTIATION_TTL_MS = 60000L;
    private static final int MAX_TICKET_POLL_ATTEMPTS = 10;
    private static final int VOICE_STUN_TIMEOUT_MS = 1500;
    private static final int VOICE_PUNCH_DURATION_MS = 3500;
    private static final int VOICE_PUNCH_INTERVAL_MS = 40;
    static final String[] DEFAULT_STUN_SERVERS = new String[]{
            "stun.l.google.com:19302",
            "stun.cloudflare.com:3478"
    };

    private HostVoiceNegotiator() {}

    private void sweepExpired() {
        long now = System.currentTimeMillis();
        negotiations.values().removeIf(state -> now - state.createdAtMs > NEGOTIATION_TTL_MS);
    }

    public void clearPlayer(UUID uuid) {
        if (uuid != null) {
            negotiations.remove(uuid);
        }
    }

    public boolean retryForPlayer(UUID playerUuid) {
        if (playerUuid == null) {
            return false;
        }
        clearPlayer(playerUuid);
        if (VoiceBridge.hasSvc()) {
            ensureVoiceEndpointAsync();
        }
        VoiceControl.sendToPlayer(playerUuid, VoiceControl.encodeRetryRequest());
        return true;
    }

    public int retryForAll() {
        int count = 0;
        try {
            List<VoicePlatform.RemotePlayerInfo> players = VoicePlatform.get().getRemotePlayers();
            for (VoicePlatform.RemotePlayerInfo player : players) {
                clearPlayer(player.uuid);
                VoiceControl.sendToPlayer(player.uuid, VoiceControl.encodeRetryRequest());
                count++;
            }
        } catch (Throwable t) {
            LOGGER.debug(t, "e4all voice: failed broadcasting voice retry");
        }
        if (count > 0 && VoiceBridge.hasSvc()) {
            ensureVoiceEndpointAsync();
        }
        return count;
    }

    public void ensureVoiceEndpointAsync() {
        if (VoicePlatform.get().isDialtoneHostEnabled()) {
            if (voiceServerChannel != null && voiceServerChannel.isActive()) {
                return;
            }
            CompletableFuture.runAsync(this::ensureVoiceEndpoint);
        }
    }

    public synchronized void ensureVoiceEndpoint() {
        if (voiceServerChannel != null && voiceServerChannel.isActive()) {
            return;
        }
        try {
            LOGGER.info("e4all voice: starting voice endpoint");
            ServerBootstrap bootstrap = new ServerBootstrap()
                    .channel(DialtoneServerChannel.class)
                    .option(DialtoneServerChannel.VOICE_MODE, true)
                    .handler(new ChannelInboundHandlerAdapter() {
                        @Override
                        public void userEventTriggered(ChannelHandlerContext ctx, Object evt) throws Exception {
                            super.userEventTriggered(ctx, evt);
                            if (evt instanceof DialtoneAddress) {
                                DialtoneAddress addr = (DialtoneAddress) evt;
                                if (addr.actualAddress != null && !addr.actualAddress.isEmpty()) {
                                    voiceTicket = addr.actualAddress;
                                    LOGGER.info("e4all voice: updated voice ticket from watchAddress, length={}", voiceTicket.length());
                                }
                            }
                        }
                    })
                    .childHandler(new ChannelInitializer<Channel>() {
                        @Override
                        protected void initChannel(Channel ch) {
                            ch.pipeline().addLast("voiceRouter",
                                    new VoiceStreamRouter(new ChannelInboundHandlerAdapter()));
                        }
                    })
                    .group(voiceGroup)
                    .localAddress(new DialtoneAddress(""));

            ChannelFuture future = bootstrap.bind().syncUninterruptibly();
            voiceServerChannel = (DialtoneServerChannel) future.channel();
            // Direct addresses only (not sanitizeTicket which strips them)
            voiceTicket = voiceServerChannel.getEndpoint().address();
            voiceCandidates = discoverVoiceCandidates(voiceServerChannel.getEndpoint());
            LOGGER.info("e4all voice: voice endpoint bound, ticket length={}, candidates={}",
                    voiceTicket != null ? voiceTicket.length() : 0, voiceCandidates.size());
        } catch (Throwable t) {
            LOGGER.error(t, "e4all voice: failed to start voice endpoint");
            voiceServerChannel = null;
            voiceTicket = null;
            voiceCandidates = Collections.emptyList();
        }
    }

    private static List<String> discoverVoiceCandidates(link.e4mc.iroh.Endpoint endpoint) {
        if (endpoint == null || !endpoint.supportsHolePunch()) {
            return Collections.emptyList();
        }
        try {
            String reflexiveRaw = endpoint.discoverReflexive(DEFAULT_STUN_SERVERS, VOICE_STUN_TIMEOUT_MS)
                    .get(VOICE_STUN_TIMEOUT_MS + 500L, TimeUnit.MILLISECONDS);
            if (reflexiveRaw != null) {
                String trimmed = reflexiveRaw.trim();
                if (!trimmed.isEmpty()) {
                    LOGGER.info("e4all voice: host voice STUN candidate discovered: {}", trimmed);
                    return Collections.singletonList(trimmed);
                }
            }
        } catch (Throwable t) {
            LOGGER.debug("e4all voice: host voice STUN discovery skipped: {}", t.getMessage());
        }
        return Collections.emptyList();
    }

    public void onPunch(UUID playerUuid, String playerName, List<String> candidates, int delayMs) {
        if (candidates == null || candidates.isEmpty()) {
            return;
        }
        DialtoneServerChannel ch = voiceServerChannel;
        if (ch == null || !ch.isActive() || ch.getEndpoint() == null || !ch.getEndpoint().supportsHolePunch()) {
            return;
        }
        java.util.LinkedHashSet<String> cleaned = new java.util.LinkedHashSet<String>();
        for (String c : candidates) {
            if (c != null) {
                String t = c.trim();
                if (!t.isEmpty()) {
                    cleaned.add(t);
                }
            }
        }
        if (cleaned.isEmpty()) {
            return;
        }
        String[] guestAddrs = cleaned.toArray(new String[0]);
        ch.getEndpoint().punchPeers(guestAddrs, System.currentTimeMillis(), VOICE_PUNCH_DURATION_MS, VOICE_PUNCH_INTERVAL_MS)
                .exceptionally(err -> {
                    LOGGER.debug("e4all voice: host punchPeers failed: {}", err.getMessage());
                    return 0;
                });
        LOGGER.info("e4all voice: host scheduled UDP hole-punch burst to {} guest voice candidate(s) (clientDelay={}ms)",
                guestAddrs.length, Math.max(0, delayMs));
    }

    public void onHello(final UUID playerUuid, final String playerName, boolean hasVoiceClient) {
        sweepExpired();
        LOGGER.info("e4all voice: HELLO from {} (hasVoiceClient={})", playerName, hasVoiceClient);

        if (!VoicePlatform.get().isVoiceP2PEnabled()) {
            LOGGER.info("e4all voice: P2P voice disabled in config, declining");
            VoiceControl.sendToPlayer(playerUuid, VoiceControl.encodeOffer(
                    VoiceControl.TRANSPORT_NONE, "", Collections.emptyList(),
                    VoiceFailure.TRANSPORT_UNAVAILABLE));
            return;
        }

        if (!hasVoiceClient) {
            VoiceControl.sendToPlayer(playerUuid, VoiceControl.encodeOffer(
                    VoiceControl.TRANSPORT_NONE, "", Collections.emptyList(),
                    VoiceFailure.PEER_LACKS_SVC));
            return;
        }

        if (!VoiceBridge.hasSvc()) {
            LOGGER.info("e4all voice: host lacks SVC, cannot offer voice to {}", playerName);
            VoiceControl.sendToPlayer(playerUuid, VoiceControl.encodeOffer(
                    VoiceControl.TRANSPORT_NONE, "", Collections.emptyList(),
                    VoiceFailure.HOST_LACKS_SVC));
            return;
        }

        if (!VoicePlatform.get().isDialtoneHostEnabled()) {
            sendOffer(playerUuid, playerName, VoiceControl.TRANSPORT_NONE, "", VoiceFailure.TRANSPORT_UNAVAILABLE);
            return;
        }

        CompletableFuture.runAsync(() -> {
            ensureVoiceEndpoint();
            voiceGroup.execute(() -> pollTicketAndSendOffer(playerUuid, playerName, 0));
        });
    }

    private void pollTicketAndSendOffer(final UUID playerUuid, final String playerName, final int attempt) {
        String ticket = refreshVoiceTicket();
        // Wait for the endpoint address before sending the offer.
        if (ticket != null && !ticket.isEmpty()) {
            dispatchOffer(playerUuid, playerName, VoiceControl.TRANSPORT_DIALTONE, ticket, null);
            return;
        }
        if (attempt >= MAX_TICKET_POLL_ATTEMPTS) {
            dispatchOffer(playerUuid, playerName, VoiceControl.TRANSPORT_NONE, "", VoiceFailure.TRANSPORT_UNAVAILABLE);
            return;
        }
        voiceGroup.schedule(() -> pollTicketAndSendOffer(playerUuid, playerName, attempt + 1), 200L, TimeUnit.MILLISECONDS);
    }

    private String refreshVoiceTicket() {
        // Use the current address so fresh offers include available relay routes.
        DialtoneServerChannel ch = voiceServerChannel;
        if (ch != null && ch.isActive() && ch.getEndpoint() != null) {
            String addr = ch.getEndpoint().address();
            if (addr != null && !addr.isEmpty()) {
                voiceTicket = addr;
                return addr;
            }
        }
        String current = voiceTicket;
        return (current != null && !current.isEmpty()) ? current : null;
    }

    public boolean hasOpenVoiceSession() {
        if (!negotiations.isEmpty()) {
            return true;
        }
        return VoiceConnectionManager.INSTANCE.activeStreamCount() > 0;
    }

    private void dispatchOffer(final UUID playerUuid, final String playerName,
                               final byte transport, final String ticket, final VoiceFailure failure) {
        VoicePlatform.get().runOnServer(() -> sendOffer(playerUuid, playerName, transport, ticket, failure));
    }

    private void sendOffer(UUID playerUuid, String playerName, byte transport, String ticket, VoiceFailure failure) {
        negotiations.put(playerUuid, new NegotiationState(Phase.OFFERED, transport, System.currentTimeMillis()));

        List<String> candidates = voiceCandidates != null ? voiceCandidates : Collections.emptyList();
        LOGGER.info("e4all voice: OFFER to {} (transport={}, ticket={}, candidates={})",
                playerName, transport,
                ticket.isEmpty() ? "<none>" : ticket.substring(0, Math.min(20, ticket.length())) + "...",
                candidates.size());

        VoiceControl.sendToPlayer(playerUuid, VoiceControl.encodeOffer(
                transport, ticket, candidates, failure));
    }

    public void onResult(UUID playerUuid, String playerName, boolean ok, byte transport,
                         int rttMs, VoiceFailure failure, List<String> candidates) {
        sweepExpired();
        LOGGER.info("e4all voice: RESULT from {} (ok={}, transport={}, rttMs={}, failure={})",
                playerName, ok, transport, rttMs,
                failure != null ? failure.logTag : "none");

        NegotiationState state = negotiations.remove(playerUuid);
        if (state == null) {
            if (ok && transport == VoiceControl.TRANSPORT_DIALTONE) {
                LOGGER.info(
                        "e4all voice: late RESULT(ok) from {} - accepting as relay recovery (voice stream handshake already complete)",
                        playerName);
                VoiceControl.sendToPlayer(playerUuid, VoiceControl.encodeReady(
                        true, transport, rttMs, null));
                return;
            }
            LOGGER.warn("e4all voice: received RESULT from {} without prior OFFER", playerName);
        }

        VoiceControl.sendToPlayer(playerUuid, VoiceControl.encodeReady(
                ok, transport, rttMs, failure));

        if (ok) {
            LOGGER.info("e4all voice: voice connected with {} via {} (RTT {}ms)",
                    playerName,
                    transport == VoiceControl.TRANSPORT_DIALTONE ? "Dialtone" : "UDP",
                    rttMs);
        } else {
            LOGGER.warn("e4all voice: voice failed with {} ({})",
                    playerName,
                    failure != null ? failure.logTag : "unknown");
        }
    }

    public void stop() {
        negotiations.clear();
        DialtoneServerChannel ch = voiceServerChannel;
        voiceServerChannel = null;
        voiceTicket = null;
        voiceCandidates = Collections.emptyList();
        if (ch != null && ch.isActive()) {
            try {
                ch.close().addListener((ChannelFutureListener) f -> {
                    if (!f.isSuccess()) {
                        LOGGER.debug(f.cause(), "e4all voice: voice server channel close failed");
                    }
                });
            } catch (Throwable t) {
                LOGGER.debug(t, "e4all voice: error closing voice server channel");
            }
        }
    }
}
