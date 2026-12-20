package link.e4all.voice;

import io.netty.bootstrap.ServerBootstrap;
import io.netty.channel.Channel;
import io.netty.channel.ChannelInitializer;
import io.netty.channel.DefaultEventLoopGroup;
import io.netty.channel.EventLoopGroup;
import io.netty.util.concurrent.DefaultThreadFactory;
import link.e4all.AndroidDetector;
import link.e4all.Config;
import link.e4all.E4allClient;
import link.e4all.dialtone.DialtoneAddress;
import link.e4all.dialtone.DialtoneServerChannel;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerPlayer;

import java.util.List;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;

public final class HostVoiceNegotiator {
    public static final HostVoiceNegotiator INSTANCE = new HostVoiceNegotiator();

    private final EventLoopGroup voiceGroup = new DefaultEventLoopGroup(1,
            new DefaultThreadFactory("e4all-voice-host", true));
    private volatile DialtoneServerChannel voiceServerChannel;
    private volatile String voiceTicket;
    private volatile List<String> voiceCandidates = List.of();
    private final ConcurrentHashMap<String, NegotiationState> negotiations = new ConcurrentHashMap<>();

    private enum Phase { OFFERED, RESULT_RECEIVED }
    private record NegotiationState(Phase phase, byte transport, long createdAtMs) {}

    private static final long NEGOTIATION_TTL_MS = 60_000;
    private static final int MAX_TICKET_POLL_ATTEMPTS = 10;
    private static final int VOICE_STUN_TIMEOUT_MS = 1500;
    private static final int VOICE_PUNCH_DURATION_MS = 3500;
    private static final int VOICE_PUNCH_INTERVAL_MS = 40;

    private HostVoiceNegotiator() {}

    private void sweepExpired() {
        long now = System.currentTimeMillis();
        negotiations.values().removeIf(state -> now - state.createdAtMs() > NEGOTIATION_TTL_MS);
    }

    public void clearPlayer(java.util.UUID uuid) {
        if (uuid != null) {
            negotiations.remove(uuid.toString());
        }
    }

    private static boolean isLocalHostPlayer(ServerPlayer player) {
        if (player == null) return true;
        MinecraftServer server = VoiceControl.extractServer(player);
        if (server != null && link.e4all.Mirror.isSingleplayerOwner(server, player)) {
            return true;
        }
        if (player.connection instanceof link.e4all.mixin.ServerCommonPacketListenerImplAccessor accessor) {
            var conn = accessor.getConnection();
            if (conn instanceof link.e4all.DialtoneConnectionExtensions ext
                    && ext.e4mc$channel() instanceof io.netty.channel.local.LocalChannel) {
                return true;
            }
        }
        return false;
    }

    public boolean retryForPlayer(ServerPlayer player) {
        if (player == null || isLocalHostPlayer(player)) {
            return false;
        }
        clearPlayer(link.e4all.Mirror.getEntityUuid(player));
        if (VoiceBridge.hasSvc()) {
            ensureVoiceEndpointAsync();
        }
        VoiceControl.sendToPlayer(player, VoiceControl.encodeRetryRequest());
        return true;
    }

    public int retryForAll(MinecraftServer server) {
        if (server == null) return 0;
        int count = 0;
        try {
            for (ServerPlayer player : server.getPlayerList().getPlayers()) {
                if (isLocalHostPlayer(player)) continue;
                clearPlayer(link.e4all.Mirror.getEntityUuid(player));
                VoiceControl.sendToPlayer(player, VoiceControl.encodeRetryRequest());
                count++;
            }
        } catch (Throwable t) {
            E4allClient.LOGGER.debug("e4all voice: failed broadcasting voice retry", t);
        }
        if (count > 0 && VoiceBridge.hasSvc()) {
            ensureVoiceEndpointAsync();
        }
        return count;
    }

    public void ensureVoiceEndpointAsync() {
        if (!AndroidDetector.isAndroid() && Config.INSTANCE.dialtoneHostEnabled.value()) {
            if (voiceServerChannel != null && voiceServerChannel.isActive()) return;
            java.util.concurrent.CompletableFuture.runAsync(this::ensureVoiceEndpoint);
        }
    }

    public synchronized void ensureVoiceEndpoint() {
        if (voiceServerChannel != null && voiceServerChannel.isActive()) return;
        if (AndroidDetector.isAndroid()) {
            E4allClient.LOGGER.info("e4all voice: Android host - skipping Dialtone voice endpoint");
            return;
        }
        try {
            E4allClient.LOGGER.info("e4all voice: starting voice endpoint");
            var bootstrap = new ServerBootstrap()
                    .channel(DialtoneServerChannel.class)
                    .option(DialtoneServerChannel.VOICE_MODE, true)
                    .handler(new io.netty.channel.ChannelInboundHandlerAdapter() {
                        @Override
                        public void userEventTriggered(io.netty.channel.ChannelHandlerContext ctx, Object evt) throws Exception {
                            super.userEventTriggered(ctx, evt);
                            if (evt instanceof DialtoneAddress addr && addr.actualAddress != null && !addr.actualAddress.isEmpty()) {
                                voiceTicket = addr.actualAddress;
                                E4allClient.LOGGER.info("e4all voice: updated voice ticket from watchAddress, length={}", voiceTicket.length());
                            }
                        }
                    })
                    .childHandler(new ChannelInitializer<Channel>() {
                        @Override
                        protected void initChannel(Channel ch) {
                            ch.pipeline().addLast("voiceRouter",
                                    new VoiceStreamRouter(new io.netty.channel.ChannelInboundHandlerAdapter()));
                        }
                    })
                    .group(voiceGroup)
                    .localAddress(new DialtoneAddress(""));

            var future = bootstrap.bind().syncUninterruptibly();
            voiceServerChannel = (DialtoneServerChannel) future.channel();
            String rawTicket = voiceServerChannel.getEndpoint().address();
            try {
                String sanitized = link.e4mc.iroh.Endpoint.sanitizeTicket(rawTicket);
                voiceTicket = (sanitized != null && !sanitized.isBlank()) ? sanitized : rawTicket;
            } catch (Throwable sanitizeErr) {
                E4allClient.LOGGER.debug("e4all voice: sanitizeTicket fallback to direct raw ticket", sanitizeErr);
                voiceTicket = rawTicket;
            }
            voiceCandidates = discoverVoiceCandidates(voiceServerChannel.getEndpoint());
            E4allClient.LOGGER.info("e4all voice: direct-only voice endpoint bound, ticket length={}, candidates={}",
                    voiceTicket != null ? voiceTicket.length() : 0, voiceCandidates.size());
        } catch (Throwable t) {
            E4allClient.LOGGER.error("e4all voice: failed to start voice endpoint", t);
            voiceServerChannel = null;
            voiceTicket = null;
            voiceCandidates = List.of();
        }
    }

    private static List<String> discoverVoiceCandidates(link.e4mc.iroh.Endpoint endpoint) {
        if (endpoint == null || !endpoint.supportsHolePunch()) {
            return List.of();
        }
        String[] stunServers = link.e4all.p2p.HolePunchCoordinator.toStunServerStrings(
                Config.INSTANCE.stunServers.value());
        if (stunServers.length == 0) {
            return List.of();
        }
        try {
            String reflexiveRaw = endpoint.discoverReflexive(stunServers, VOICE_STUN_TIMEOUT_MS)
                    .get(VOICE_STUN_TIMEOUT_MS + 500L, TimeUnit.MILLISECONDS);
            link.e4all.p2p.DirectCandidate reflexive = link.e4all.p2p.HolePunchCoordinator
                    .parseReflexiveAddr(reflexiveRaw, System.currentTimeMillis());
            if (reflexive != null) {
                String[] addrs = link.e4all.p2p.HolePunchCoordinator.toSocketAddrStrings(List.of(reflexive));
                if (addrs.length > 0) {
                    E4allClient.LOGGER.info("e4all voice: host voice STUN candidate discovered: {}", reflexive.formatCompact());
                    return List.of(addrs);
                }
            }
        } catch (Throwable t) {
            E4allClient.LOGGER.debug("e4all voice: host voice STUN discovery skipped: {}", t.getMessage());
        }
        return List.of();
    }

    public void onPunch(ServerPlayer player, List<String> candidates, int delayMs) {
        if (isLocalHostPlayer(player) || candidates == null || candidates.isEmpty()) {
            return;
        }
        DialtoneServerChannel ch = voiceServerChannel;
        if (ch == null || !ch.isActive() || ch.getEndpoint() == null || !ch.getEndpoint().supportsHolePunch()) {
            return;
        }
        String[] guestAddrs = candidates.stream()
                .filter(c -> c != null && !c.isBlank())
                .map(String::trim)
                .distinct()
                .toArray(String[]::new);
        if (guestAddrs.length == 0) {
            return;
        }
        long now = System.currentTimeMillis();
        ch.getEndpoint().punchPeers(guestAddrs, now, VOICE_PUNCH_DURATION_MS, VOICE_PUNCH_INTERVAL_MS)
                .exceptionally(err -> {
                    E4allClient.LOGGER.debug("e4all voice: host punchPeers failed: {}", err.getMessage());
                    return 0;
                });
        E4allClient.LOGGER.info("e4all voice: host scheduled UDP hole-punch burst to {} guest voice candidate(s) (clientDelay={}ms)",
                guestAddrs.length, Math.max(0, delayMs));
    }

    public void onHello(ServerPlayer player, boolean hasVoiceClient) {
        sweepExpired();
        E4allClient.LOGGER.info("e4all voice: HELLO from {} (hasVoiceClient={})",
                player.getScoreboardName(), hasVoiceClient);

        if (isLocalHostPlayer(player)) {
            // The integrated host must not negotiate with itself.
            E4allClient.LOGGER.debug("e4all voice: ignoring HELLO from the local host player {}",
                    player.getScoreboardName());
            return;
        }

        if (!Config.INSTANCE.voiceP2PEnabled.value()) {
            E4allClient.LOGGER.info("e4all voice: P2P voice disabled in config, declining");
            VoiceControl.sendToPlayer(player, VoiceControl.encodeOffer(
                    VoiceControl.TRANSPORT_NONE, "", List.of(),
                    VoiceFailure.TRANSPORT_UNAVAILABLE));
            return;
        }

        if (!hasVoiceClient) {
            // Guest has e4all but no SVC; voice requires SVC on both sides
            VoiceControl.sendToPlayer(player, VoiceControl.encodeOffer(
                    VoiceControl.TRANSPORT_NONE, "", List.of(),
                    VoiceFailure.PEER_LACKS_SVC));
            return;
        }

        if (!VoiceBridge.hasSvc()) {
            E4allClient.LOGGER.info("e4all voice: host lacks SVC, cannot offer voice to {}",
                    player.getScoreboardName());
            VoiceControl.sendToPlayer(player, VoiceControl.encodeOffer(
                    VoiceControl.TRANSPORT_NONE, "", List.of(),
                    VoiceFailure.HOST_LACKS_SVC));
            return;
        }

        if (AndroidDetector.isAndroid() || !Config.INSTANCE.dialtoneHostEnabled.value()) {
            sendOffer(player, VoiceControl.TRANSPORT_NONE, "", VoiceFailure.TRANSPORT_UNAVAILABLE);
            return;
        }

        // Bind endpoint off the server tick thread and off the single-thread voiceGroup event loop
        java.util.concurrent.CompletableFuture.runAsync(() -> {
            ensureVoiceEndpoint();
            voiceGroup.execute(() -> pollTicketAndSendOffer(player, 0));
        });
    }

    private void pollTicketAndSendOffer(ServerPlayer player, int attempt) {
        String ticket = refreshVoiceTicket();
        if (ticket != null && !ticket.isEmpty()) {
            dispatchOffer(player, VoiceControl.TRANSPORT_DIALTONE, ticket, null);
            return;
        }
        if (attempt >= MAX_TICKET_POLL_ATTEMPTS) {
            dispatchOffer(player, VoiceControl.TRANSPORT_NONE, "", VoiceFailure.TRANSPORT_UNAVAILABLE);
            return;
        }
        voiceGroup.schedule(() -> pollTicketAndSendOffer(player, attempt + 1), 200, TimeUnit.MILLISECONDS);
    }

    private String refreshVoiceTicket() {
        DialtoneServerChannel ch = voiceServerChannel;
        if (ch != null && ch.isActive() && ch.getEndpoint() != null) {
            String addr = ch.getEndpoint().address();
            if (addr != null && !addr.isEmpty()) {
                try {
                    String sanitized = link.e4mc.iroh.Endpoint.sanitizeTicket(addr);
                    if (sanitized != null && !sanitized.isBlank()) {
                        addr = sanitized;
                    }
                } catch (Throwable ignored) {}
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
        return link.e4all.voice.VoiceConnectionManager.INSTANCE.activeStreamCount() > 0;
    }

    private void dispatchOffer(ServerPlayer player, byte transport, String ticket, VoiceFailure failure) {
        MinecraftServer server = VoiceControl.extractServer(player);
        if (server != null) {
            server.execute(() -> sendOffer(player, transport, ticket, failure));
        } else {
            sendOffer(player, transport, ticket, failure);
        }
    }

    private void sendOffer(ServerPlayer player, byte transport, String ticket, VoiceFailure failure) {
        negotiations.put(player.getStringUUID(),
                new NegotiationState(Phase.OFFERED, transport, System.currentTimeMillis()));

        List<String> candidates = voiceCandidates != null ? voiceCandidates : List.of();
        E4allClient.LOGGER.info("e4all voice: OFFER to {} (transport={}, ticket={}, candidates={})",
                player.getScoreboardName(), transport,
                ticket.isEmpty() ? "<none>" : ticket.substring(0, Math.min(20, ticket.length())) + "...",
                candidates.size());

        VoiceControl.sendToPlayer(player, VoiceControl.encodeOffer(
                transport, ticket, candidates, failure));
    }

    public void onResult(ServerPlayer player, boolean ok, byte transport,
                         int rttMs, VoiceFailure failure, List<String> candidates) {
        sweepExpired();
        E4allClient.LOGGER.info("e4all voice: RESULT from {} (ok={}, transport={}, rttMs={}, failure={})",
                player.getScoreboardName(), ok, transport, rttMs,
                failure != null ? failure.logTag : "none");

        NegotiationState state = negotiations.remove(player.getStringUUID());
        if (state == null) {
            if (ok && transport == VoiceControl.TRANSPORT_DIALTONE) {
                E4allClient.LOGGER.info(
                        "e4all voice: late RESULT(ok) from {} - accepting late direct P2P voice handshake",
                        player.getScoreboardName());
                VoiceControl.sendToPlayer(player, VoiceControl.encodeReady(
                        true, transport, rttMs, null));
                return;
            }
            E4allClient.LOGGER.warn("e4all voice: received RESULT from {} without prior OFFER",
                player.getScoreboardName());
        }

        VoiceControl.sendToPlayer(player, VoiceControl.encodeReady(
                ok, transport, rttMs, failure));

        if (ok) {
            E4allClient.LOGGER.info("e4all voice: voice connected with {} via {} (RTT {}ms)",
                    player.getScoreboardName(),
                    transport == VoiceControl.TRANSPORT_DIALTONE ? "Dialtone" : "UDP",
                    rttMs);
        } else {
            E4allClient.LOGGER.warn("e4all voice: voice failed with {} ({})",
                    player.getScoreboardName(),
                    failure != null ? failure.logTag : "unknown");
        }
    }

    public void stop() {
        negotiations.clear();
        DialtoneServerChannel ch = voiceServerChannel;
        voiceServerChannel = null;
        voiceTicket = null;
        voiceCandidates = List.of();
        if (ch != null && ch.isActive()) {
            try {
                ch.close().addListener(f -> {
                    if (!f.isSuccess()) {
                        E4allClient.LOGGER.debug("e4all voice: voice server channel close failed", f.cause());
                    }
                });
            } catch (Throwable t) {
                E4allClient.LOGGER.debug("e4all voice: error closing voice server channel", t);
            }
        }
    }
}
