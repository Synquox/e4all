package link.e4all.p2p;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import link.e4mc.iroh.Endpoint;
import org.tinylog.Logger;
import org.tinylog.TaggedLogger;

import java.net.URI;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

public final class LegacyHolePunchCoordinator {
    private static final TaggedLogger LOGGER = Logger.tag("e4all_legacy");
    private static final SecureRandom RNG = new SecureRandom();
    private static final JsonParser JSON_PARSER = new JsonParser();

    private static final long MAX_PUNCH_DELAY_MS = 2_000L;
    private static final int DEFAULT_PUNCH_DURATION_MS = 12_000;
    private static final int DEFAULT_PUNCH_INTERVAL_MS = 60;
    private static final int DEFAULT_STUN_TIMEOUT_MS = 1_500;
    private static final long PENDING_GUEST_TTL_MS = 30_000L;
    private static final long WS_PING_INTERVAL_MS = 20_000L;
    private static final long WS_RECONNECT_BASE_MS = 500L;
    private static final long WS_RECONNECT_MAX_MS = 30_000L;
    private static final int WS_MAX_CONSECUTIVE_FAILURES = 8;

    private static final AtomicReference<PendingGuestPunch> PENDING_GUEST = new AtomicReference<PendingGuestPunch>();

    private LegacyHolePunchCoordinator() {
    }

    public static final class PendingGuestPunch {
        public final String ticket;
        public final String[] hostAddrs;
        public final long punchAtEpochMs;
        public final long createdAtMs;

        public PendingGuestPunch(String ticket, String[] hostAddrs, long punchAtEpochMs, long createdAtMs) {
            this.ticket = ticket;
            this.hostAddrs = hostAddrs;
            this.punchAtEpochMs = punchAtEpochMs;
            this.createdAtMs = createdAtMs;
        }
    }

    public static final class GuestPreparationResult {
        public final String peerId;
        public final List<DirectCandidate> hostCandidates;
        public final String[] hostAddrs;
        public final long punchAtEpochMs;
        public final boolean holePunchScheduled;
        public final boolean ok;
        public final boolean incompatible;

        public GuestPreparationResult(
                String peerId,
                List<DirectCandidate> hostCandidates,
                String[] hostAddrs,
                long punchAtEpochMs,
                boolean holePunchScheduled,
                boolean ok,
                boolean incompatible
        ) {
            this.peerId = peerId;
            this.hostCandidates = hostCandidates == null ? Collections.<DirectCandidate>emptyList() : hostCandidates;
            this.hostAddrs = hostAddrs == null ? new String[0] : hostAddrs;
            this.punchAtEpochMs = punchAtEpochMs;
            this.holePunchScheduled = holePunchScheduled;
            this.ok = ok;
            this.incompatible = incompatible;
        }
    }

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
        Set<String> out = new LinkedHashSet<String>();
        for (int i = 0; i < candidates.size(); i++) {
            DirectCandidate c = candidates.get(i);
            if (c == null || c.isTicket() || c.host() == null || c.host().trim().isEmpty() || c.port() <= 0 || c.port() > 65535) {
                continue;
            }
            String host = c.host().trim();
            if (host.indexOf(':') >= 0 && !host.startsWith("[")) {
                out.add("[" + host + "]:" + c.port());
            } else {
                out.add(host + ":" + c.port());
            }
        }
        return out.toArray(new String[out.size()]);
    }

    public static DirectCandidate parseReflexiveAddr(String raw, long nowMs) {
        if (raw == null || raw.trim().isEmpty()) {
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
            DirectCandidate.CandidateType type = host.indexOf(':') >= 0
                    ? DirectCandidate.CandidateType.IPV6_GLOBAL
                    : DirectCandidate.CandidateType.IPV4_STUN;
            return DirectCandidate.address(type, host, port, nowMs);
        } catch (NumberFormatException ignored) {
            return null;
        }
    }

    public static void stashPendingGuestPunch(String ticket, String[] hostAddrs, long punchAtEpochMs) {
        if (ticket == null || ticket.trim().isEmpty() || hostAddrs == null || hostAddrs.length == 0) {
            return;
        }
        PENDING_GUEST.set(new PendingGuestPunch(ticket, hostAddrs, punchAtEpochMs, System.currentTimeMillis()));
    }

    public static String[] consumePendingHostAddrs(String ticket) {
        PendingGuestPunch pending = PENDING_GUEST.getAndSet(null);
        if (pending == null) {
            return new String[0];
        }
        if (System.currentTimeMillis() - pending.createdAtMs > PENDING_GUEST_TTL_MS) {
            return new String[0];
        }
        if (ticket != null && pending.ticket != null && !pending.ticket.equals(ticket)) {
            return new String[0];
        }
        return pending.hostAddrs;
    }

    public static void clearPendingGuestPunch(String ticket) {
        if (ticket == null) {
            return;
        }
        PendingGuestPunch current = PENDING_GUEST.get();
        if (current != null && ticket.equals(current.ticket)) {
            PENDING_GUEST.compareAndSet(current, null);
        }
    }

    public static boolean isIncompatibleWorkerStatus(int httpStatus) {
        return httpStatus == 200 || httpStatus == 400 || httpStatus == 401 || httpStatus == 403
                || httpStatus == 404 || httpStatus == 405 || httpStatus == 410 || httpStatus == 426
                || httpStatus == 501;
    }

    public static HostHandle startHost(
            LegacySignalingClient signaling,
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
            LegacySignalingClient signaling,
            String sessionId,
            String targetTicket,
            Endpoint endpoint,
            String[] stunServers
    ) {
        String peerId = generatePeerId();
        List<DirectCandidate> guestCandidates = new ArrayList<DirectCandidate>();
        if (endpoint != null && endpoint.supportsHolePunch() && stunServers != null && stunServers.length > 0) {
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
        }
        try {
            if (!guestCandidates.isEmpty()) {
                signaling.publishCandidates(sessionId, "guest", peerId, guestCandidates);
            }
            LegacySignalingClient.ReadySignal ready = signaling.signalReadyRecord(sessionId, "guest", peerId);
            LegacySignalingClient.SignalingSnapshot hostSnap = signaling.fetchSnapshot(sessionId, "host", null);
            long now = System.currentTimeMillis();
            long refServerNow = ready.serverNowMs > 0L ? ready.serverNowMs : hostSnap.serverNowMs;
            long punchAtEpochMs = localPunchAtEpochMs(ready.punchAtMs, refServerNow, now);
            String[] hostAddrs = toSocketAddrStrings(hostSnap.candidates);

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
            return new GuestPreparationResult(peerId, hostSnap.candidates, hostAddrs, punchAtEpochMs,
                    scheduled, hostAddrs.length > 0, false);
        } catch (LegacySignalingClient.BackendException be) {
            boolean incompatible = isIncompatibleWorkerStatus(be.httpStatus);
            LOGGER.warn("e4all: P2P-Signaling unavailable (HTTP {}, incompatible={}); continuing direct connection.",
                    be.httpStatus, incompatible);
            return new GuestPreparationResult(peerId, Collections.<DirectCandidate>emptyList(), new String[0], 0L,
                    false, false, incompatible);
        } catch (Throwable t) {
            LOGGER.warn("e4all: P2P-Signaling unavailable ({}); continuing direct connection.", t.getMessage());
            return new GuestPreparationResult(peerId, Collections.<DirectCandidate>emptyList(), new String[0], 0L,
                    false, false, false);
        }
    }

    public static final class HostHandle implements AutoCloseable {
        private final LegacySignalingClient signaling;
        private final String sessionId;
        private final Endpoint endpoint;
        private final List<DirectCandidate> baseCandidates;
        private final String[] stunServers;
        private final String peerId = generatePeerId();
        private final AtomicBoolean closed = new AtomicBoolean(false);
        private final AtomicInteger sequence = new AtomicInteger(0);
        private final Set<String> punchedSignals = Collections.newSetFromMap(new ConcurrentHashMap<String, Boolean>());
        private final Map<String, LinkedHashSet<String>> guestAddrsByPeer = new ConcurrentHashMap<String, LinkedHashSet<String>>();
        private final ScheduledExecutorService scheduler;
        private final Object candidateLock = new Object();

        private volatile LegacyWebSocketClient webSocket;
        private volatile boolean wsOpen;
        private volatile boolean incompatible;
        private ScheduledFuture<?> pingTask;
        private ScheduledFuture<?> reconnectTask;
        private List<DirectCandidate> hostCandidates = Collections.emptyList();
        private int reconnectAttempts = 0;
        private boolean prepared = false;

        HostHandle(
                LegacySignalingClient signaling,
                String sessionId,
                Endpoint endpoint,
                List<DirectCandidate> baseCandidates,
                String[] stunServers
        ) {
            this.signaling = signaling;
            this.sessionId = sessionId;
            this.endpoint = endpoint;
            this.baseCandidates = baseCandidates == null
                    ? Collections.<DirectCandidate>emptyList()
                    : new ArrayList<DirectCandidate>(baseCandidates);
            this.stunServers = stunServers == null ? new String[0] : stunServers.clone();
            this.scheduler = Executors.newSingleThreadScheduledExecutor(r -> {
                Thread t = new Thread(r, "e4all-legacy-signaling-host-ws");
                t.setDaemon(true);
                return t;
            });
        }

        void start() {
            scheduler.execute(this::prepareAndConnect);
        }

        public boolean isWebSocketOpen() {
            return wsOpen;
        }

        public boolean isIncompatible() {
            return incompatible;
        }

        public int reconnectAttempts() {
            return reconnectAttempts;
        }

        private void prepareAndConnect() {
            if (closed.get() || prepared) {
                return;
            }
            prepared = true;
            List<DirectCandidate> toPublish = new ArrayList<DirectCandidate>(baseCandidates);
            if (endpoint != null && endpoint.supportsHolePunch() && stunServers.length > 0) {
                try {
                    String reflexiveRaw = endpoint.discoverReflexive(stunServers, DEFAULT_STUN_TIMEOUT_MS)
                            .get(DEFAULT_STUN_TIMEOUT_MS + 500L, TimeUnit.MILLISECONDS);
                    DirectCandidate reflexive = parseReflexiveAddr(reflexiveRaw, System.currentTimeMillis());
                    if (reflexive != null) {
                        toPublish.add(reflexive);
                        LOGGER.info("e4all: host iroh socket STUN candidate discovered: {}", reflexive.formatCompact());
                    }
                } catch (Throwable t) {
                    LOGGER.debug("e4all: host in-socket STUN skipped: {}", t.getMessage());
                }
            }
            this.hostCandidates = toPublish;
            connectWebSocket();
        }

        private void connectWebSocket() {
            if (closed.get() || incompatible) {
                return;
            }
            URI uri = signaling.webSocketUri(sessionId, "host", peerId);
            if (uri == null) {
                return;
            }
            try {
                LegacyWebSocketClient.connect(uri, Math.max(1_000, signaling.timeoutMs()), signaling.useInsecureTLS(),
                        new HostWebSocketListener());
            } catch (LegacyWebSocketClient.HandshakeException he) {
                if (isIncompatibleWorkerStatus(he.httpStatus)) {
                    incompatible = true;
                    LOGGER.warn("e4all: signaling worker does not support WebSocket (HTTP {}); disabling host signaling without retrying.",
                            he.httpStatus);
                    return;
                }
                scheduleReconnect("handshake HTTP " + he.httpStatus);
            } catch (Throwable t) {
                LOGGER.debug("e4all: host signaling WebSocket connect failed ({}); retrying with backoff.",
                        t.getMessage());
                scheduleReconnect("connect failed");
            }
        }

        private void scheduleReconnect(String reason) {
            if (closed.get() || incompatible) {
                return;
            }
            if (reconnectTask != null && !reconnectTask.isDone()) {
                return;
            }
            if (reconnectAttempts >= WS_MAX_CONSECUTIVE_FAILURES) {
                LOGGER.warn("e4all: host signaling WebSocket unavailable after {} attempts; giving up for this session.",
                        reconnectAttempts);
                return;
            }
            reconnectAttempts++;
            long delay = Math.min(WS_RECONNECT_MAX_MS, WS_RECONNECT_BASE_MS << Math.min(20, reconnectAttempts - 1));
            LOGGER.debug("e4all: host signaling WebSocket reconnect #{} in {} ms ({})",
                    reconnectAttempts, delay, reason);
            try {
                reconnectTask = scheduler.schedule(() -> {
                    reconnectTask = null;
                    connectWebSocket();
                }, delay, TimeUnit.MILLISECONDS);
            } catch (Throwable ignored) {
            }
        }

        private void sendJson(JsonObject obj) {
            LegacyWebSocketClient ws = this.webSocket;
            if (ws == null || !wsOpen || closed.get()) {
                return;
            }
            try {
                ws.sendText(obj.toString());
            } catch (Throwable t) {
                handleDisconnected(ws, "send failed");
            }
        }

        private void sendHostCandidates() {
            if (hostCandidates.isEmpty()) {
                return;
            }
            JsonObject payload = new JsonObject();
            payload.addProperty("type", "candidates");
            payload.addProperty("seq", sequence.incrementAndGet());
            JsonArray arr = new JsonArray();
            for (int i = 0; i < hostCandidates.size(); i++) {
                DirectCandidate c = hostCandidates.get(i);
                if (c == null || c.isTicket()) continue;
                JsonObject obj = new JsonObject();
                obj.addProperty("type", c.type().name());
                obj.addProperty("host", c.host());
                obj.addProperty("port", c.port());
                obj.addProperty("ts", c.createdAtMs());
                arr.add(obj);
            }
            payload.add("candidates", arr);
            sendJson(payload);
            LOGGER.info("e4all: published {} direct host candidate(s) over WebSocket signaling", arr.size());
        }

        private void schedulePing() {
            cancelPing();
            try {
                pingTask = scheduler.scheduleAtFixedRate(() -> {
                    if (closed.get() || !wsOpen) {
                        return;
                    }
                    JsonObject ping = new JsonObject();
                    ping.addProperty("type", "ping");
                    ping.addProperty("seq", sequence.incrementAndGet());
                    sendJson(ping);
                }, WS_PING_INTERVAL_MS, WS_PING_INTERVAL_MS, TimeUnit.MILLISECONDS);
            } catch (Throwable ignored) {
            }
        }

        private void cancelPing() {
            ScheduledFuture<?> task = pingTask;
            pingTask = null;
            if (task != null) {
                task.cancel(false);
            }
        }

        private void handleDisconnected(LegacyWebSocketClient ws, String reason) {
            if (webSocket != ws) {
                return;
            }
            webSocket = null;
            wsOpen = false;
            cancelPing();
            if (closed.get()) {
                return;
            }
            LOGGER.debug("e4all: host signaling WebSocket disconnected ({}).", reason);
            scheduleReconnect(reason);
        }

        private void handleServerMessage(LegacyWebSocketClient ws, String text) {
            if (webSocket != ws || closed.get()) {
                return;
            }
            try {
                JsonElement parsed = JSON_PARSER.parse(text);
                if (!parsed.isJsonObject()) {
                    return;
                }
                JsonObject msg = parsed.getAsJsonObject();
                String type = optString(msg, "type");
                if ("welcome".equals(type) || "candidates".equals(type)) {
                    if (msg.has("candidates") && msg.get("candidates").isJsonArray()) {
                        mergeGuestCandidates(msg.getAsJsonArray("candidates"));
                    }
                } else if ("punch_at".equals(type)) {
                    String fromRole = optString(msg, "fromRole");
                    if (!fromRole.isEmpty() && !"guest".equals(fromRole)) {
                        return;
                    }
                    String pid = optString(msg, "peerId");
                    long punchAtMs = msg.has("punchAtMs") && !msg.get("punchAtMs").isJsonNull()
                            ? msg.get("punchAtMs").getAsLong() : 0L;
                    long serverNowMs = msg.has("serverNowMs") && !msg.get("serverNowMs").isJsonNull()
                            ? msg.get("serverNowMs").getAsLong() : 0L;
                    String[] addrs = addrsForPeer(pid);
                    if (addrs.length > 0) {
                        triggerPunchIfNew(pid + "@" + punchAtMs, addrs, punchAtMs, serverNowMs, System.currentTimeMillis());
                    }
                } else if ("error".equals(type)) {
                    LOGGER.debug("e4all: signaling WebSocket error: {}", optString(msg, "error"));
                }
            } catch (Throwable t) {
                LOGGER.debug("e4all: could not parse signaling WebSocket message: {}", t.getMessage());
            }
        }

        private void mergeGuestCandidates(JsonArray arr) {
            synchronized (candidateLock) {
                for (int i = 0; i < arr.size(); i++) {
                    JsonElement el = arr.get(i);
                    if (!el.isJsonObject()) continue;
                    JsonObject obj = el.getAsJsonObject();
                    try {
                        String role = optString(obj, "role");
                        if (!role.isEmpty() && !"guest".equals(role)) continue;
                        DirectCandidate.CandidateType candidateType = DirectCandidate.CandidateType.valueOf(optString(obj, "type"));
                        if (candidateType == DirectCandidate.CandidateType.IROH_TICKET) continue;
                        String host = optString(obj, "host");
                        int port = obj.get("port").getAsInt();
                        long ts = obj.has("ts") && !obj.get("ts").isJsonNull()
                                ? obj.get("ts").getAsLong() : System.currentTimeMillis();
                        String pid = optString(obj, "peerId");
                        if (pid.isEmpty()) {
                            pid = optString(obj, "peer_id");
                        }
                        DirectCandidate c = DirectCandidate.address(candidateType, host, port, ts);
                        String[] addrs = toSocketAddrStrings(Collections.singletonList(c));
                        LinkedHashSet<String> set = guestAddrsByPeer.get(pid);
                        if (set == null) {
                            set = new LinkedHashSet<String>();
                            guestAddrsByPeer.put(pid, set);
                        }
                        for (int j = 0; j < addrs.length; j++) {
                            set.add(addrs[j]);
                        }
                    } catch (Throwable ignored) {
                    }
                }
            }
        }

        private String[] addrsForPeer(String peerId) {
            synchronized (candidateLock) {
                LinkedHashSet<String> out = new LinkedHashSet<String>();
                if (peerId != null && !peerId.isEmpty()) {
                    LinkedHashSet<String> exact = guestAddrsByPeer.get(peerId);
                    if (exact != null) out.addAll(exact);
                }
                LinkedHashSet<String> fallback = guestAddrsByPeer.get("");
                if (fallback != null) out.addAll(fallback);
                if (out.isEmpty()) {
                    for (LinkedHashSet<String> vals : guestAddrsByPeer.values()) {
                        out.addAll(vals);
                    }
                }
                return out.toArray(new String[out.size()]);
            }
        }

        private void triggerPunchIfNew(String key, String[] guestAddrs, long punchAtMs, long serverNowMs, long now) {
            if (guestAddrs == null || guestAddrs.length == 0) {
                return;
            }
            if (!punchedSignals.add(key)) {
                return;
            }
            if (endpoint == null || !endpoint.supportsHolePunch()) {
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

        private static String optString(JsonObject obj, String key) {
            if (obj == null || !obj.has(key) || obj.get(key).isJsonNull()) {
                return "";
            }
            try {
                return obj.get(key).getAsString();
            } catch (Throwable t) {
                return "";
            }
        }

        private final class HostWebSocketListener implements LegacyWebSocketClient.Listener {
            @Override
            public void onOpen(LegacyWebSocketClient ws) {
                if (closed.get()) {
                    ws.close();
                    return;
                }
                webSocket = ws;
                wsOpen = true;
                reconnectAttempts = 0;
                scheduler.execute(() -> {
                    if (closed.get() || webSocket != ws) {
                        return;
                    }
                    sendHostCandidates();
                    schedulePing();
                });
            }

            @Override
            public void onText(LegacyWebSocketClient ws, String text) {
                scheduler.execute(() -> handleServerMessage(ws, text));
            }

            @Override
            public void onClose(LegacyWebSocketClient ws, int statusCode, String reason) {
                scheduler.execute(() -> handleDisconnected(ws, "closed " + statusCode));
            }

            @Override
            public void onError(LegacyWebSocketClient ws, Throwable error) {
                scheduler.execute(() -> handleDisconnected(ws, "error " + (error == null ? "unknown" : error.getMessage())));
            }
        }

        @Override
        public void close() {
            if (!closed.compareAndSet(false, true)) {
                return;
            }
            ScheduledFuture<?> reconnect = reconnectTask;
            reconnectTask = null;
            if (reconnect != null) {
                reconnect.cancel(false);
            }
            cancelPing();
            LegacyWebSocketClient ws = this.webSocket;
            this.webSocket = null;
            this.wsOpen = false;
            if (ws != null) {
                ws.close();
            }
            scheduler.shutdownNow();
            signaling.clearSession(sessionId);
        }
    }
}
