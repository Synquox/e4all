package link.e4all.p2p;

import link.e4mc.iroh.Endpoint;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

public final class HolePunchCoordinator {
    private static final Logger LOGGER = LoggerFactory.getLogger("e4all");
    private static final SecureRandom RNG = new SecureRandom();
    private static final long MAX_PUNCH_DELAY_MS = 2000L;
    private static final int DEFAULT_PUNCH_DURATION_MS = 3500;
    private static final int DEFAULT_PUNCH_INTERVAL_MS = 40;
    private static final int DEFAULT_POLL_INTERVAL_MS = 1000;
    private static final int DEFAULT_STUN_TIMEOUT_MS = 1500;

    private static final AtomicReference<PendingGuestPunch> PENDING_GUEST = new AtomicReference<>();

    private HolePunchCoordinator() {}

    public record PendingGuestPunch(String ticket, String[] hostAddrs, long punchAtEpochMs, long createdAtMs) {}

    public record GuestPreparationResult(
            String peerId,
            List<DirectCandidate> hostCandidates,
            String[] hostAddrs,
            long punchAtEpochMs,
            boolean holePunchScheduled
    ) {}

    public static long computePunchDelayMs(long punchAtMs, long serverNowMs, long clientNowMs) {
        if (punchAtMs <= 0L) {
            return 0L;
        }
        long referenceNow = serverNowMs > 0L ? serverNowMs : clientNowMs;
        long raw = punchAtMs - referenceNow;
        if (raw < 0L) {
            return 0L;
        }
        return Math.min(raw, MAX_PUNCH_DELAY_MS);
    }

    public static long localPunchAtEpochMs(long punchAtMs, long serverNowMs, long clientNowMs) {
        return clientNowMs + computePunchDelayMs(punchAtMs, serverNowMs, clientNowMs);
    }

    public static String generatePeerId() {
        byte[] bytes = new byte[9];
        RNG.nextBytes(bytes);
        return "p_" + Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
    }

    public static String[] toSocketAddrStrings(List<DirectCandidate> candidates) {
        if (candidates == null || candidates.isEmpty()) {
            return new String[0];
        }
        Set<String> out = new LinkedHashSet<>();
        for (DirectCandidate c : candidates) {
            if (c == null || c.isTicket() || c.host() == null || c.host().isBlank() || c.port() <= 0 || c.port() > 65535) {
                continue;
            }
            String host = c.host().trim();
            if (host.contains(":") && !host.startsWith("[")) {
                out.add("[" + host + "]:" + c.port());
            } else {
                out.add(host + ":" + c.port());
            }
        }
        return out.toArray(new String[0]);
    }

    public static DirectCandidate parseReflexiveAddr(String raw, long nowMs) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        String s = raw.trim();
        String host;
        String portStr;
        if (s.startsWith("[")) {
            int close = s.indexOf("]:");
            if (close < 0) return null;
            host = s.substring(1, close).trim();
            portStr = s.substring(close + 2).trim();
        } else {
            int colon = s.lastIndexOf(':');
            if (colon <= 0) return null;
            host = s.substring(0, colon).trim();
            portStr = s.substring(colon + 1).trim();
        }
        try {
            int port = Integer.parseInt(portStr);
            if (port < 1 || port > 65535 || host.isEmpty()) {
                return null;
            }
            DirectCandidate.CandidateType type = host.contains(":")
                    ? DirectCandidate.CandidateType.IPV6_GLOBAL
                    : DirectCandidate.CandidateType.IPV4_STUN;
            return DirectCandidate.address(type, host, port, nowMs);
        } catch (NumberFormatException ignored) {
            return null;
        }
    }

    public static boolean isLikelySymmetricNat(DirectCandidate first, DirectCandidate second) {
        if (first == null || second == null) {
            return false;
        }
        return first.port() != second.port();
    }

    public static void stashPendingGuestPunch(String ticket, String[] hostAddrs, long punchAtEpochMs) {
        if (ticket == null || ticket.isBlank() || hostAddrs == null || hostAddrs.length == 0) {
            PENDING_GUEST.set(null);
            return;
        }
        PENDING_GUEST.set(new PendingGuestPunch(ticket, hostAddrs, punchAtEpochMs, System.currentTimeMillis()));
    }

    public static String[] consumePendingHostAddrs(String ticket) {
        PendingGuestPunch pending = PENDING_GUEST.getAndSet(null);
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

    public static String[] toStunServerStrings(String rawConfig) {
        List<StunClient.StunServer> parsed = StunClient.parseServerList(rawConfig);
        if (parsed.isEmpty()) {
            return new String[0];
        }
        String[] arr = new String[parsed.size()];
        for (int i = 0; i < parsed.size(); i++) {
            StunClient.StunServer s = parsed.get(i);
            arr[i] = s.host() + ":" + s.port();
        }
        return arr;
    }

    public static HostHandle startHost(
            BackendClients.SignalingClient signaling,
            String sessionId,
            Endpoint endpoint,
            List<DirectCandidate> baseCandidates,
            String[] stunServers
    ) {
        HostHandle handle = new HostHandle(signaling, sessionId, endpoint, baseCandidates, stunServers);
        handle.start();
        return handle;
    }

    public static GuestPreparationResult prepareGuestJoin(
            BackendClients.SignalingClient signaling,
            String sessionId,
            String targetTicket,
            Endpoint endpoint,
            String[] stunServers
    ) {
        String peerId = generatePeerId();
        List<DirectCandidate> guestCandidates = new ArrayList<>();
        boolean nativeSupported = endpoint != null && endpoint.supportsHolePunch();

        if (endpoint != null && nativeSupported && stunServers != null && stunServers.length > 0) {
            try {
                String reflexiveRaw = endpoint.discoverReflexive(stunServers, DEFAULT_STUN_TIMEOUT_MS)
                        .get(DEFAULT_STUN_TIMEOUT_MS + 500L, TimeUnit.MILLISECONDS);
                DirectCandidate reflexive = parseReflexiveAddr(reflexiveRaw, System.currentTimeMillis());
                if (reflexive != null) {
                    guestCandidates.add(reflexive);
                    LOGGER.info("e4all: guest iroh socket STUN candidate discovered: {}", reflexive.formatCompact());
                }
            } catch (Throwable t) {
                LOGGER.debug("e4all: guest in-socket STUN skipped: {}", t.getMessage());
            }
        } else if (endpoint != null && !nativeSupported) {
            LOGGER.info("e4all: bundled native does not expose v5 hole-punch hooks yet; signaling-only candidate exchange active.");
        }

        try {
            if (!guestCandidates.isEmpty()) {
                signaling.publishCandidates(sessionId, "guest", peerId, guestCandidates);
            }
            BackendClients.ReadySignal ready = signaling.signalReadyRecord(sessionId, "guest", peerId);
            BackendClients.SignalingSnapshot hostSnap = signaling.fetchSnapshot(sessionId, "host");
            long now = System.currentTimeMillis();
            long refServerNow = ready.serverNowMs() > 0L ? ready.serverNowMs() : hostSnap.serverNowMs();
            long punchAtEpochMs = localPunchAtEpochMs(ready.punchAtMs(), refServerNow, now);
            String[] hostAddrs = toSocketAddrStrings(hostSnap.candidates());

            boolean scheduled = false;
            if (endpoint != null && endpoint.supportsHolePunch() && hostAddrs.length > 0) {
                endpoint.punchPeers(hostAddrs, punchAtEpochMs, DEFAULT_PUNCH_DURATION_MS, DEFAULT_PUNCH_INTERVAL_MS)
                        .exceptionally(err -> {
                            LOGGER.debug("e4all: guest punchPeers failed: {}", err.getMessage());
                            return 0;
                        });
                scheduled = true;
                LOGGER.info("e4all: guest scheduled UDP hole-punch burst to {} host candidate(s) (delay={}ms)",
                        hostAddrs.length, Math.max(0L, punchAtEpochMs - now));
            }

            if (targetTicket != null && hostAddrs.length > 0) {
                stashPendingGuestPunch(targetTicket, hostAddrs, punchAtEpochMs);
            }
            return new GuestPreparationResult(peerId, hostSnap.candidates(), hostAddrs, punchAtEpochMs, scheduled);
        } catch (Throwable t) {
            LOGGER.warn("e4all: P2P-Signaling unavailable ({}); continuing with resolved direct ticket.", t.getMessage());
            return new GuestPreparationResult(peerId, List.of(), new String[0], 0L, false);
        }
    }

    public static final class HostHandle implements AutoCloseable {
        private final BackendClients.SignalingClient signaling;
        private final String sessionId;
        private final Endpoint endpoint;
        private final List<DirectCandidate> baseCandidates;
        private final String[] stunServers;
        private final AtomicBoolean closed = new AtomicBoolean(false);
        private final Set<String> punchedSignals = Collections.newSetFromMap(new ConcurrentHashMap<>());
        private final ScheduledExecutorService scheduler;
        private volatile boolean published = false;

        HostHandle(
                BackendClients.SignalingClient signaling,
                String sessionId,
                Endpoint endpoint,
                List<DirectCandidate> baseCandidates,
                String[] stunServers
        ) {
            this.signaling = signaling;
            this.sessionId = sessionId;
            this.endpoint = endpoint;
            this.baseCandidates = baseCandidates == null ? List.of() : List.copyOf(baseCandidates);
            this.stunServers = stunServers == null ? new String[0] : stunServers.clone();
            this.scheduler = Executors.newSingleThreadScheduledExecutor(r -> {
                Thread t = new Thread(r, "e4all-hole-punch-host");
                t.setDaemon(true);
                return t;
            });
        }

        void start() {
            scheduler.execute(this::publishHostCandidates);
            scheduler.scheduleWithFixedDelay(this::pollGuests, DEFAULT_POLL_INTERVAL_MS, DEFAULT_POLL_INTERVAL_MS, TimeUnit.MILLISECONDS);
        }

        private void publishHostCandidates() {
            if (closed.get() || published) {
                return;
            }
            List<DirectCandidate> toPublish = new ArrayList<>(baseCandidates);
            if (endpoint != null && endpoint.supportsHolePunch() && stunServers.length > 0) {
                try {
                    String reflexiveRaw = endpoint.discoverReflexive(stunServers, DEFAULT_STUN_TIMEOUT_MS)
                            .get(DEFAULT_STUN_TIMEOUT_MS + 500L, TimeUnit.MILLISECONDS);
                    DirectCandidate reflexive = parseReflexiveAddr(reflexiveRaw, System.currentTimeMillis());
                    if (reflexive != null) {
                        toPublish.add(reflexive);
                        LOGGER.info("e4all: host iroh socket STUN candidate discovered: {}", reflexive.formatCompact());
                        if (stunServers.length >= 2) {
                            String secondRaw = endpoint.discoverReflexive(new String[]{stunServers[1]}, DEFAULT_STUN_TIMEOUT_MS)
                                    .get(DEFAULT_STUN_TIMEOUT_MS + 500L, TimeUnit.MILLISECONDS);
                            DirectCandidate second = parseReflexiveAddr(secondRaw, System.currentTimeMillis());
                            if (isLikelySymmetricNat(reflexive, second)) {
                                LOGGER.warn("e4all: host NAT appears Symmetric ({} vs {}); direct hole punching may fail without a relay.",
                                        reflexive.formatCompact(), second.formatCompact());
                            }
                        }
                    }
                } catch (Throwable t) {
                    LOGGER.debug("e4all: host in-socket STUN skipped: {}", t.getMessage());
                }
            }
            if (toPublish.isEmpty()) {
                published = true;
                return;
            }
            try {
                signaling.publishCandidates(sessionId, "host", toPublish);
                published = true;
                LOGGER.info("e4all: published {} direct host candidate(s) to P2P-Signaling server (no game data)", toPublish.size());
            } catch (Throwable t) {
                LOGGER.warn("e4all: optional P2P-Signaling server unavailable ({}); direct IPv6/Long Code still works.", t.getMessage());
            }
        }

        private void pollGuests() {
            if (closed.get()) {
                return;
            }
            if (!published) {
                publishHostCandidates();
            }
            try {
                BackendClients.SignalingSnapshot guestSnap = signaling.fetchSnapshot(sessionId, "guest");
                if (guestSnap.candidates().isEmpty()) {
                    return;
                }
                String[] guestAddrs = toSocketAddrStrings(guestSnap.candidates());
                if (guestAddrs.length == 0) {
                    return;
                }
                long now = System.currentTimeMillis();
                List<BackendClients.PeerSignal> signals = guestSnap.signals();
                if (!signals.isEmpty()) {
                    for (BackendClients.PeerSignal sig : signals) {
                        triggerPunchIfNew(sig.peerId() + "@" + sig.punchAtMs(), guestAddrs, sig.punchAtMs(), guestSnap.serverNowMs(), now);
                    }
                } else if (guestSnap.punchAtMs() != null) {
                    triggerPunchIfNew("default@" + guestSnap.punchAtMs(), guestAddrs, guestSnap.punchAtMs(), guestSnap.serverNowMs(), now);
                }
            } catch (Throwable t) {
                LOGGER.debug("e4all: guest signaling poll failed: {}", t.getMessage());
            }
        }

        private void triggerPunchIfNew(String key, String[] guestAddrs, long punchAtMs, long serverNowMs, long now) {
            if (!punchedSignals.add(key)) {
                return;
            }
            if (endpoint == null || !endpoint.supportsHolePunch()) {
                LOGGER.debug("e4all: received guest ready signal ({}), waiting for e4all-native-5 hole-punch hooks", key);
                return;
            }
            long punchAtEpochMs = localPunchAtEpochMs(punchAtMs, serverNowMs, now);
            endpoint.punchPeers(guestAddrs, punchAtEpochMs, DEFAULT_PUNCH_DURATION_MS, DEFAULT_PUNCH_INTERVAL_MS)
                    .exceptionally(err -> {
                        LOGGER.debug("e4all: host punchPeers failed: {}", err.getMessage());
                        return 0;
                    });
            LOGGER.info("e4all: host scheduled UDP hole-punch burst to {} guest candidate(s) (delay={}ms)",
                    guestAddrs.length, Math.max(0L, punchAtEpochMs - now));
        }

        @Override
        public void close() {
            if (closed.compareAndSet(false, true)) {
                scheduler.shutdownNow();
            }
        }
    }
}
