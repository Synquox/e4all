package link.e4all.p2p;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import link.e4mc.iroh.Endpoint;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.WebSocket;
import java.net.http.WebSocketHandshakeException;
import java.nio.ByteBuffer;
import java.security.SecureRandom;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

public final class HolePunchCoordinator {
    private static final Logger LOGGER = LoggerFactory.getLogger("e4all");
    private static final SecureRandom RNG = new SecureRandom();
    private static final long MAX_PUNCH_DELAY_MS = 2000L;
    private static final int DEFAULT_PUNCH_DURATION_MS = 28000;
    private static final int DEFAULT_PUNCH_INTERVAL_MS = 60;
    private static final int DEFAULT_STUN_TIMEOUT_MS = 1500;
    private static final long WS_PING_INTERVAL_MS = 20_000L;
    private static final long WS_RECONNECT_BASE_MS = 500L;
    private static final long WS_RECONNECT_MAX_MS = 30_000L;
    private static final int WS_MAX_CONSECUTIVE_FAILURES = 8;
    private static final long GUEST_WS_TIMEOUT_MS = 2500L;
    public static final long INVITE_WS_TIMEOUT_MS = 3000L;

    public static final class InviteFrameException extends Exception {
        private final int status;
        private final String errorCode;
        private final JsonObject response;

        public InviteFrameException(int status, String errorCode, String message, JsonObject response) {
            super(message == null || message.isBlank() ? errorCode : message);
            this.status = status;
            this.errorCode = errorCode == null ? "" : errorCode;
            this.response = response;
        }

        public int status() {
            return status;
        }

        public String errorCode() {
            return errorCode;
        }

        public JsonObject response() {
            return response;
        }
    }

    public static final class InviteFramesUnsupportedException extends Exception {
        private final boolean permanentlyUnsupported;

        public InviteFramesUnsupportedException(String message, boolean permanentlyUnsupported) {
            super(message);
            this.permanentlyUnsupported = permanentlyUnsupported;
        }

        public InviteFramesUnsupportedException(String message) {
            this(message, false);
        }

        public boolean permanentlyUnsupported() {
            return permanentlyUnsupported;
        }
    }

    private record PendingInviteFrame(String type, CompletableFuture<JsonObject> future) {}

    private record GuestWsResult(List<DirectCandidate> hostCandidates, long punchAtMs, long serverNowMs) {}

    private static final HttpClient WS_CLIENT = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(5))
            .build();

    private static final AtomicReference<PendingGuestPunch> PENDING_GUEST = new AtomicReference<>();

    private HolePunchCoordinator() {}

    public record PendingGuestPunch(String ticket, String[] hostAddrs, long punchAtEpochMs, long createdAtMs) {}

    public record GuestPreparationResult(
            String peerId,
            List<DirectCandidate> hostCandidates,
            String[] hostAddrs,
            long punchAtEpochMs,
            boolean holePunchScheduled,
            boolean ok,
            boolean incompatible
    ) {
        public GuestPreparationResult(
                String peerId,
                List<DirectCandidate> hostCandidates,
                String[] hostAddrs,
                long punchAtEpochMs,
                boolean holePunchScheduled
        ) {
            this(peerId, hostCandidates, hostAddrs, punchAtEpochMs, holePunchScheduled,
                    hostAddrs != null && hostAddrs.length > 0, false);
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
        return first.port() != second.port() || !first.host().equals(second.host());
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

    public static void clearPendingGuestPunch(String ticket) {
        if (ticket == null) {
            return;
        }
        PendingGuestPunch current = PENDING_GUEST.get();
        if (current != null && ticket.equals(current.ticket())) {
            PENDING_GUEST.compareAndSet(current, null);
        }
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
                    if (stunServers.length >= 2) {
                        try {
                            String secondRaw = endpoint.discoverReflexive(new String[]{stunServers[1]}, DEFAULT_STUN_TIMEOUT_MS)
                                    .get(DEFAULT_STUN_TIMEOUT_MS + 500L, TimeUnit.MILLISECONDS);
                            DirectCandidate second = parseReflexiveAddr(secondRaw, System.currentTimeMillis());
                            if (isLikelySymmetricNat(reflexive, second)) {
                                ConnectionDiagnostics.recordGuestSymmetricNat(targetTicket, true);
                                LOGGER.warn("e4all: guest NAT appears Symmetric ({} vs {}); direct hole punching may fail without a relay.",
                                        reflexive.formatCompact(), second.formatCompact());
                            }
                        } catch (Throwable ignored) {}
                    }
                }
            } catch (Throwable t) {
                LOGGER.debug("e4all: guest in-socket STUN skipped: {}", t.getMessage());
            }
        } else if (endpoint != null && !nativeSupported) {
            LOGGER.info("e4all: bundled native does not expose v5 hole-punch hooks yet; signaling-only candidate exchange active.");
        }

        try {
            if (!guestCandidates.isEmpty()) {
                try {
                    GuestWsResult wsResult = tryGuestJoinOverWebSocket(signaling, sessionId, peerId, guestCandidates);
                    if (wsResult != null) {
                        return completeGuestJoin(endpoint, targetTicket, peerId,
                                wsResult.hostCandidates(), wsResult.punchAtMs(), wsResult.serverNowMs());
                    }
                } catch (Throwable t) {
                    LOGGER.debug("e4all: guest WebSocket signaling fast path unavailable ({}); falling back to HTTP signaling.",
                            t.getMessage());
                }
            }
            if (!guestCandidates.isEmpty()) {
                signaling.publishCandidates(sessionId, "guest", peerId, guestCandidates);
            }
            BackendClients.ReadySignal ready = signaling.signalReadyRecord(sessionId, "guest", peerId);
            BackendClients.SignalingSnapshot hostSnap = signaling.fetchSnapshot(sessionId, "host");
            long refServerNow = ready.serverNowMs() > 0L ? ready.serverNowMs() : hostSnap.serverNowMs();
            return completeGuestJoin(endpoint, targetTicket, peerId,
                    hostSnap.candidates(), ready.punchAtMs(), refServerNow);
        } catch (BackendClients.BackendException be) {
            boolean incompatible = isIncompatibleWorkerStatus(be.httpStatus());
            LOGGER.warn("e4all: P2P-Signaling unavailable (HTTP {}, incompatible={}); continuing direct connection.",
                    be.httpStatus(), incompatible);
            return new GuestPreparationResult(peerId, List.of(), new String[0], 0L, false, false, incompatible);
        } catch (Throwable t) {
            LOGGER.warn("e4all: P2P-Signaling unavailable ({}); continuing direct connection.", t.getMessage());
            return new GuestPreparationResult(peerId, List.of(), new String[0], 0L, false, false, false);
        }
    }

    private static GuestPreparationResult completeGuestJoin(
            Endpoint endpoint,
            String targetTicket,
            String peerId,
            List<DirectCandidate> hostCandidates,
            long punchAtMs,
            long serverNowMs
    ) {
        List<DirectCandidate> safeHostCandidates = hostCandidates == null ? List.of() : hostCandidates;
        long now = System.currentTimeMillis();
        long refServerNow = serverNowMs > 0L ? serverNowMs : now;
        long punchAtEpochMs = localPunchAtEpochMs(punchAtMs, refServerNow, now);
        String[] hostAddrs = toSocketAddrStrings(safeHostCandidates);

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

        if (targetTicket != null && !safeHostCandidates.isEmpty()) {
            ConnectionDiagnostics.recordHostCandidates(targetTicket, safeHostCandidates);
        }
        if (targetTicket != null && hostAddrs.length > 0) {
            stashPendingGuestPunch(targetTicket, hostAddrs, punchAtEpochMs);
        }
        boolean ok = hostAddrs.length > 0;
        return new GuestPreparationResult(
                peerId, safeHostCandidates, hostAddrs, punchAtEpochMs, scheduled, ok, false);
    }

    private static GuestWsResult tryGuestJoinOverWebSocket(
            BackendClients.SignalingClient signaling,
            String sessionId,
            String peerId,
            List<DirectCandidate> guestCandidates
    ) throws Exception {
        if (!signaling.isConfigured()) {
            throw new IllegalStateException("signaling not configured");
        }
        URI uri = signaling.webSocketUri(sessionId, "guest", peerId);
        if (uri == null) {
            throw new IllegalStateException("signaling WebSocket URL unavailable");
        }
        String requestId = ConnectionCode.generateRequestId();
        long deadlineNanos = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(GUEST_WS_TIMEOUT_MS);
        CompletableFuture<GuestWsResult> resultFuture = new CompletableFuture<>();
        AtomicReference<WebSocket> wsRef = new AtomicReference<>();
        WebSocket.Listener listener = new WebSocket.Listener() {
            private final StringBuilder textBuffer = new StringBuilder();

            @Override
            public void onOpen(WebSocket ws) {
                wsRef.set(ws);
                ws.request(1);
                try {
                    JsonObject frame = new JsonObject();
                    frame.addProperty("type", "guest_init");
                    frame.addProperty("requestId", requestId);
                    frame.add("candidates", candidatesToJson(guestCandidates));
                    ws.sendText(frame.toString(), true).whenComplete((v, err) -> {
                        if (err != null) {
                            resultFuture.completeExceptionally(err);
                        }
                    });
                } catch (Throwable t) {
                    resultFuture.completeExceptionally(t);
                }
            }

            @Override
            public CompletionStage<?> onText(WebSocket ws, CharSequence data, boolean last) {
                textBuffer.append(data);
                if (last) {
                    String text = textBuffer.toString();
                    textBuffer.setLength(0);
                    try {
                        JsonElement parsed = JsonParser.parseString(text);
                        if (parsed.isJsonObject()) {
                            JsonObject msg = parsed.getAsJsonObject();
                            String type = optString(msg, "type");
                            if ("guest_ready".equals(type)) {
                                long punchAtMs = msg.has("punchAtMs") && !msg.get("punchAtMs").isJsonNull()
                                        ? msg.get("punchAtMs").getAsLong() : System.currentTimeMillis();
                                long serverNowMs = msg.has("serverNowMs") && !msg.get("serverNowMs").isJsonNull()
                                        ? msg.get("serverNowMs").getAsLong() : 0L;
                                List<DirectCandidate> hostCandidates = new ArrayList<>();
                                if (msg.has("candidates") && msg.get("candidates").isJsonArray()) {
                                    hostCandidates.addAll(parseCandidates(msg.getAsJsonArray("candidates")));
                                }
                                resultFuture.complete(new GuestWsResult(hostCandidates, punchAtMs, serverNowMs));
                            } else if ("error".equals(type)) {
                                resultFuture.completeExceptionally(new IOException(
                                        optString(msg, "error").isEmpty() ? "guest_init_error" : optString(msg, "error")));
                            }
                        }
                    } catch (Throwable t) {
                        resultFuture.completeExceptionally(t);
                    }
                }
                ws.request(1);
                return null;
            }

            @Override
            public CompletionStage<?> onBinary(WebSocket ws, ByteBuffer data, boolean last) {
                ws.request(1);
                return null;
            }

            @Override
            public CompletionStage<?> onPing(WebSocket ws, ByteBuffer message) {
                ws.request(1);
                return null;
            }

            @Override
            public CompletionStage<?> onPong(WebSocket ws, ByteBuffer message) {
                ws.request(1);
                return null;
            }

            @Override
            public CompletionStage<?> onClose(WebSocket ws, int statusCode, String reason) {
                resultFuture.completeExceptionally(new IOException(
                        "guest signaling WebSocket closed before guest_ready (" + statusCode + ")"));
                return null;
            }

            @Override
            public void onError(WebSocket ws, Throwable error) {
                resultFuture.completeExceptionally(error == null ? new IOException("guest WebSocket error") : error);
            }
        };

        WebSocket ws = null;
        try {
            ws = WS_CLIENT.newWebSocketBuilder()
                    .connectTimeout(Duration.ofMillis(GUEST_WS_TIMEOUT_MS))
                    .buildAsync(uri, listener)
                    .get(remainingMillis(deadlineNanos), TimeUnit.MILLISECONDS);
            GuestWsResult result = resultFuture.get(remainingMillis(deadlineNanos), TimeUnit.MILLISECONDS);
            try {
                ws.sendClose(WebSocket.NORMAL_CLOSURE, "guest_init_complete");
            } catch (Throwable ignored) {
            }
            return result;
        } catch (Throwable t) {
            if (ws != null) {
                try { ws.abort(); } catch (Throwable ignored) {}
            } else {
                WebSocket pending = wsRef.get();
                if (pending != null) {
                    try { pending.abort(); } catch (Throwable ignored) {}
                }
            }
            resultFuture.cancel(true);
            throw t;
        }
    }

    private static long remainingMillis(long deadlineNanos) throws TimeoutException {
        long remaining = deadlineNanos - System.nanoTime();
        if (remaining <= 0L) {
            throw new TimeoutException("timed out waiting for signaling WebSocket");
        }
        return Math.max(1L, TimeUnit.NANOSECONDS.toMillis(remaining));
    }

    private static JsonArray candidatesToJson(List<DirectCandidate> candidates) {
        JsonArray arr = new JsonArray();
        for (DirectCandidate c : candidates) {
            if (c == null || c.isTicket()) continue;
            JsonObject obj = new JsonObject();
            obj.addProperty("type", c.type().name());
            obj.addProperty("host", c.host());
            obj.addProperty("port", c.port());
            obj.addProperty("ts", c.createdAtMs());
            arr.add(obj);
        }
        return arr;
    }

    private static List<DirectCandidate> parseCandidates(JsonArray arr) {
        List<DirectCandidate> result = new ArrayList<>();
        if (arr == null) {
            return result;
        }
        for (JsonElement el : arr) {
            try {
                if (!el.isJsonObject()) continue;
                JsonObject obj = el.getAsJsonObject();
                DirectCandidate.CandidateType type = DirectCandidate.CandidateType.valueOf(optString(obj, "type"));
                String host = obj.get("host").getAsString();
                int port = obj.get("port").getAsInt();
                long ts = obj.has("ts") && !obj.get("ts").isJsonNull()
                        ? obj.get("ts").getAsLong() : System.currentTimeMillis();
                result.add(DirectCandidate.address(type, host, port, ts));
            } catch (Throwable ignored) {
            }
        }
        return result;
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

    private static boolean isIncompatibleWorkerStatus(int httpStatus) {
        return httpStatus == 200 || httpStatus == 400 || httpStatus == 401 || httpStatus == 403
                || httpStatus == 404 || httpStatus == 405 || httpStatus == 410 || httpStatus == 426
                || httpStatus == 501;
    }

    public static final class HostHandle implements AutoCloseable {
        private final BackendClients.SignalingClient signaling;
        private final String sessionId;
        private final Endpoint endpoint;
        private final List<DirectCandidate> baseCandidates;
        private final String[] stunServers;
        private final String peerId = generatePeerId();
        private final AtomicBoolean closed = new AtomicBoolean(false);
        private final AtomicInteger sequence = new AtomicInteger(0);
        private final Set<String> punchedSignals = Collections.newSetFromMap(new ConcurrentHashMap<>());
        private final Map<String, LinkedHashSet<String>> guestAddrsByPeer = new ConcurrentHashMap<>();
        private final ScheduledExecutorService scheduler;
        private final Object candidateLock = new Object();

        private volatile WebSocket webSocket;
        private volatile boolean wsOpen;
        private volatile boolean incompatible;
        private volatile boolean protocolPingSupported;
        private volatile boolean inviteFramesUnsupported;
        private volatile boolean welcomeReceived;
        private volatile boolean inviteLifecycleSupported;
        private volatile boolean advertisedCapabilities;
        private ScheduledFuture<?> pingTask;
        private ScheduledFuture<?> reconnectTask;
        private List<DirectCandidate> hostCandidates = List.of();
        private int reconnectAttempts = 0;
        private boolean prepared = false;
        private final long startedNanos = System.nanoTime();
        private final AtomicBoolean sessionMetricStarted = new AtomicBoolean(false);
        private final Object connectionStateLock = new Object();
        private JsonObject welcomeMessage;
        private final Map<String, PendingInviteFrame> pendingInviteFrames = new ConcurrentHashMap<>();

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
                Thread t = new Thread(r, "e4all-signaling-host-ws");
                t.setDaemon(true);
                return t;
            });
        }

        void start() {
            if (sessionMetricStarted.compareAndSet(false, true)) {
                JoinMetrics.INSTANCE.hostSessionStarted();
            }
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

        public boolean awaitInviteReady(long timeoutMs) {
            long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(Math.max(0L, timeoutMs));
            synchronized (connectionStateLock) {
                while (true) {
                    if (closed.get() || incompatible || inviteFramesUnsupported) {
                        return false;
                    }
                    if (wsOpen && welcomeReceived) {
                        return !advertisedCapabilities || inviteLifecycleSupported;
                    }
                    long remainingNanos = deadline - System.nanoTime();
                    if (remainingNanos <= 0L) {
                        return false;
                    }
                    long millis = TimeUnit.NANOSECONDS.toMillis(remainingNanos);
                    int nanos = (int) (remainingNanos - TimeUnit.MILLISECONDS.toNanos(millis));
                    try {
                        connectionStateLock.wait(millis, nanos);
                    } catch (InterruptedException ie) {
                        Thread.currentThread().interrupt();
                        return false;
                    }
                }
            }
        }

        public BackendClients.CreatedInvite createInvite(
                String longConnectionCode,
                String sessionId,
                int ttlSeconds,
                String mode,
                BackendClients.ServerMetadata metadata,
                int leaseSeconds,
                String code,
                String deleteToken,
                String requestId
        ) throws Exception {
            JsonObject payload = BackendClients.InviteCodeClient.buildCreatePayload(
                    longConnectionCode, sessionId, ttlSeconds, mode, metadata, leaseSeconds, code, deleteToken, requestId);
            JsonObject response = sendInviteFrame("invite_create", payload);
            String normalizedMode = "saved".equalsIgnoreCase(mode) ? "saved" : "session";
            return BackendClients.InviteCodeClient.parseCreated(response, sessionId, normalizedMode, deleteToken);
        }

        public BackendClients.ResolvedInvite bindInvite(
                String code,
                String deleteToken,
                String longConnectionCode,
                String sessionId,
                BackendClients.ServerMetadata metadata,
                int leaseSeconds
        ) throws Exception {
            String normalized = ConnectionCode.normalizeShortCode(code);
            if (normalized == null) {
                throw new IllegalArgumentException("Invalid short invite code format (expected XXXX-XXXX).");
            }
            if (deleteToken == null || deleteToken.isBlank()) {
                throw new IllegalArgumentException("Owner token is required to rebind a saved code.");
            }
            JsonObject payload = BackendClients.InviteCodeClient.buildBindPayload(
                    longConnectionCode, sessionId, metadata, leaseSeconds);
            payload.addProperty("code", normalized);
            payload.addProperty("deleteToken", deleteToken);
            JsonObject response = sendInviteFrame("invite_bind", payload);
            return BackendClients.InviteCodeClient.parseResolved(normalized, response);
        }

        public BackendClients.ServerMetadata updateInviteMetadata(
                String code,
                String deleteToken,
                BackendClients.ServerMetadata metadata
        ) throws Exception {
            String normalized = ConnectionCode.normalizeShortCode(code);
            if (normalized == null) {
                throw new IllegalArgumentException("Invalid short invite code format (expected XXXX-XXXX).");
            }
            JsonObject payload = BackendClients.InviteCodeClient.buildMetadataPayload(metadata);
            payload.addProperty("code", normalized);
            payload.addProperty("deleteToken", deleteToken == null ? "" : deleteToken);
            JsonObject response = sendInviteFrame("invite_update", payload);
            JsonObject metadataObj = response.has("metadata") && response.get("metadata").isJsonObject()
                    ? response.getAsJsonObject("metadata") : null;
            return BackendClients.InviteCodeClient.parseMetadata(metadataObj);
        }

        public long heartbeatInvite(
                String code,
                String deleteToken,
                String sessionId,
                int leaseSeconds
        ) throws Exception {
            String normalized = ConnectionCode.normalizeShortCode(code);
            if (normalized == null) {
                throw new IllegalArgumentException("Invalid short invite code format (expected XXXX-XXXX).");
            }
            JsonObject payload = BackendClients.InviteCodeClient.buildHeartbeatPayload(sessionId, leaseSeconds);
            payload.addProperty("code", normalized);
            payload.addProperty("deleteToken", deleteToken == null ? "" : deleteToken);
            JsonObject response = sendInviteFrame("invite_heartbeat", payload);
            return BackendClients.InviteCodeClient.parseLeaseExpiresAt(response, System.currentTimeMillis() + 60_000L);
        }

        public JsonObject endSession(
                String code,
                String deleteToken,
                String action,
                String expectedSessionId,
                String mode
        ) throws Exception {
            JsonObject payload = BackendClients.InviteCodeClient.buildSessionEndPayload(
                    code, deleteToken, action, expectedSessionId, mode);
            return sendInviteFrame("session_end", payload);
        }

        private JsonObject sendInviteFrame(String type, JsonObject payload) throws Exception {
            if (closed.get() || inviteFramesUnsupported) {
                throw new InviteFramesUnsupportedException("invite frames are not supported", inviteFramesUnsupported);
            }
            if (!wsOpen || !welcomeReceived) {
                throw new InviteFramesUnsupportedException("host signaling WebSocket is not ready");
            }
            if (advertisedCapabilities && !inviteLifecycleSupported) {
                throw new InviteFramesUnsupportedException("worker does not advertise invite_lifecycle", true);
            }
            String requestId = optString(payload, "requestId");
            if (requestId.isEmpty()) {
                requestId = ConnectionCode.generateRequestId();
            }
            payload.addProperty("type", type);
            payload.addProperty("requestId", requestId);
            CompletableFuture<JsonObject> future = new CompletableFuture<>();
            PendingInviteFrame pending = new PendingInviteFrame(type, future);
            pendingInviteFrames.put(requestId, pending);
            try {
                if (!sendJson(payload)) {
                    throw new InviteFramesUnsupportedException("host signaling WebSocket closed before send");
                }
                return future.get(INVITE_WS_TIMEOUT_MS, TimeUnit.MILLISECONDS);
            } catch (TimeoutException te) {
                throw new InviteFramesUnsupportedException("invite WebSocket request timed out");
            } catch (java.util.concurrent.ExecutionException ee) {
                Throwable cause = ee.getCause();
                if (cause instanceof InviteFrameException ife) {
                    throw ife;
                }
                if (cause instanceof InviteFramesUnsupportedException unsupported) {
                    throw unsupported;
                }
                if (cause instanceof Exception ex) {
                    throw ex;
                }
                throw new InviteFramesUnsupportedException(
                        cause == null ? "invite WebSocket request failed" : String.valueOf(cause.getMessage()));
            } finally {
                pendingInviteFrames.remove(requestId, pending);
            }
        }

        private void completePendingInviteFrames(Throwable error) {
            for (String key : new ArrayList<>(pendingInviteFrames.keySet())) {
                PendingInviteFrame pending = pendingInviteFrames.remove(key);
                if (pending != null) {
                    pending.future().completeExceptionally(error);
                }
            }
            synchronized (connectionStateLock) {
                connectionStateLock.notifyAll();
            }
        }

        private void handleInviteResponseFrame(JsonObject msg, String type) {
            String requestId = optString(msg, "requestId");
            if (requestId.isEmpty()) {
                return;
            }
            PendingInviteFrame pending = pendingInviteFrames.remove(requestId);
            if (pending == null) {
                return;
            }
            inviteLifecycleSupported = true;
            inviteFramesUnsupported = false;
            advertisedCapabilities = true;
            if ("invite_error".equals(type)) {
                int status = 400;
                try {
                    if (msg.has("status") && !msg.get("status").isJsonNull()) {
                        status = msg.get("status").getAsInt();
                    }
                } catch (Throwable ignored) {}
                pending.future().completeExceptionally(new InviteFrameException(
                        status, optString(msg, "error"), optString(msg, "message"), msg));
            } else {
                pending.future().complete(msg);
            }
        }

        private void parseWelcomeCapabilities(JsonObject welcome) {
            if (welcome == null || !welcome.has("capabilities") || !welcome.get("capabilities").isJsonArray()) {
                return;
            }
            advertisedCapabilities = true;
            boolean invites = false;
            boolean ping = false;
            for (JsonElement el : welcome.getAsJsonArray("capabilities")) {
                try {
                    String cap = el.getAsString();
                    if ("invite_lifecycle".equals(cap)) {
                        invites = true;
                    } else if ("protocol_ping".equals(cap)) {
                        ping = true;
                    }
                } catch (Throwable ignored) {}
            }
            inviteLifecycleSupported = invites;
            inviteFramesUnsupported = !invites;
            protocolPingSupported = ping;
        }

        private void prepareAndConnect() {
            if (closed.get() || prepared) {
                return;
            }
            prepared = true;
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
                            try {
                                String secondRaw = endpoint.discoverReflexive(new String[]{stunServers[1]}, DEFAULT_STUN_TIMEOUT_MS)
                                        .get(DEFAULT_STUN_TIMEOUT_MS + 500L, TimeUnit.MILLISECONDS);
                                DirectCandidate second = parseReflexiveAddr(secondRaw, System.currentTimeMillis());
                                if (isLikelySymmetricNat(reflexive, second)) {
                                    LOGGER.warn("e4all: host NAT appears Symmetric ({} vs {}); direct hole punching may fail without a relay.",
                                            reflexive.formatCompact(), second.formatCompact());
                                }
                            } catch (Throwable ignored) {}
                        }
                    }
                } catch (Throwable t) {
                    LOGGER.debug("e4all: host in-socket STUN skipped: {}", t.getMessage());
                }
            }
            this.hostCandidates = List.copyOf(toPublish);
            connectWebSocket();
        }

        private void connectWebSocket() {
            if (closed.get() || incompatible) {
                return;
            }
            URI uri = signaling.webSocketUri(sessionId, "host", peerId);
            if (uri == null) {
                LOGGER.debug("e4all: signaling URL cannot be used for WebSocket; host signaling disabled.");
                return;
            }
            JoinMetrics.INSTANCE.wsConnectAttempt();
            JoinMetrics.INSTANCE.hostWorkerRequest();
            int timeout = Math.max(1_000, signaling.timeoutMs());
            try {
                WebSocket.Builder builder = WS_CLIENT.newWebSocketBuilder()
                        .connectTimeout(Duration.ofMillis(timeout));
                builder.buildAsync(uri, new HostWebSocketListener())
                        .whenComplete((ws, err) -> {
                            if (err != null) {
                                handleConnectFailure(err);
                            }
                        });
            } catch (Throwable t) {
                handleConnectFailure(t);
            }
        }

        private void handleConnectFailure(Throwable error) {
            if (closed.get() || incompatible) {
                return;
            }
            Throwable root = unwrap(error);
            int status = -1;
            if (root instanceof WebSocketHandshakeException handshake) {
                try {
                    status = handshake.getResponse().statusCode();
                } catch (Throwable ignored) {}
            }
            if (isIncompatibleWorkerStatus(status)) {
                incompatible = true;
                JoinMetrics.INSTANCE.wsIncompatible();
                LOGGER.warn("e4all: signaling worker at {} does not support WebSocket (HTTP {}); "
                        + "disabling host signaling without retrying (direct connections still work).",
                        uriForLog(), status);
                return;
            }
            LOGGER.debug("e4all: host signaling WebSocket connect failed ({}); will retry with bounded backoff.",
                    root == null ? "unknown" : root.getMessage());
            scheduleReconnect("connect failed");
        }

        private void scheduleReconnect(String reason) {
            if (closed.get() || incompatible) {
                return;
            }
            if (reconnectTask != null && !reconnectTask.isDone()) {
                return;
            }
            if (reconnectAttempts >= WS_MAX_CONSECUTIVE_FAILURES) {
                LOGGER.warn("e4all: host signaling WebSocket unavailable after {} attempts; giving up "
                        + "for this session (direct connections still work).", reconnectAttempts);
                return;
            }
            reconnectAttempts++;
            long delay = Math.min(WS_RECONNECT_MAX_MS, WS_RECONNECT_BASE_MS << Math.min(20, reconnectAttempts - 1));
            JoinMetrics.INSTANCE.wsReconnect(delay);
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

        private String uriForLog() {
            URI uri = signaling.webSocketUri(sessionId, "host", peerId);
            return uri == null ? "(unconfigured)" : uri.getHost();
        }

        private boolean sendJson(JsonObject obj) {
            WebSocket ws = this.webSocket;
            if (ws == null || !wsOpen || closed.get()) {
                return false;
            }
            try {
                ws.sendText(obj.toString(), true).whenComplete((v, err) -> {
                    if (err == null) {
                        return;
                    }
                    try {
                        scheduler.execute(() -> handleDisconnected(ws, "send failed"));
                    } catch (Throwable ignored) {
                    }
                });
                return true;
            } catch (Throwable ignored) {
                return false;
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
            for (DirectCandidate c : hostCandidates) {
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
            LOGGER.info("e4all: published {} direct host candidate(s) over WebSocket signaling (no game data)",
                    arr.size());
        }

        private void schedulePing() {
            cancelPing();
            try {
                pingTask = scheduler.scheduleAtFixedRate(() -> {
                    if (closed.get() || !wsOpen) {
                        return;
                    }
                    WebSocket ws = this.webSocket;
                    if (ws == null) {
                        return;
                    }
                    if (protocolPingSupported) {
                        try {
                            ByteBuffer payload = ByteBuffer.allocate(8);
                            payload.putLong(sequence.incrementAndGet());
                            payload.flip();
                            ws.sendPing(payload).whenComplete((v, err) -> {
                                if (err != null) {
                                    protocolPingSupported = false;
                                    LOGGER.debug("e4all: protocol WebSocket ping failed; falling back to JSON ping: {}",
                                            err.getMessage());
                                }
                            });
                            return;
                        } catch (Throwable t) {
                            protocolPingSupported = false;
                            LOGGER.debug("e4all: protocol WebSocket ping unavailable; falling back to JSON ping: {}",
                                    t.getMessage());
                        }
                    }
                    JsonObject ping = new JsonObject();
                    ping.addProperty("type", "ping");
                    ping.addProperty("seq", sequence.incrementAndGet());
                    sendJson(ping);
                }, WS_PING_INTERVAL_MS, WS_PING_INTERVAL_MS, TimeUnit.MILLISECONDS);
            } catch (Throwable ignored) {}
        }

        private void cancelPing() {
            ScheduledFuture<?> task = pingTask;
            pingTask = null;
            if (task != null) {
                task.cancel(false);
            }
        }

        private final class HostWebSocketListener implements WebSocket.Listener {
            private final StringBuilder textBuffer = new StringBuilder();

            @Override
            public void onOpen(WebSocket ws) {
                if (closed.get()) {
                    try { ws.abort(); } catch (Throwable ignored) {}
                    return;
                }
                webSocket = ws;
                wsOpen = true;
                reconnectAttempts = 0;
                ws.request(1);
                scheduler.execute(() -> {
                    if (closed.get() || webSocket != ws) {
                        return;
                    }
                    sendHostCandidates();
                    schedulePing();
                });
            }

            @Override
            public CompletionStage<?> onText(WebSocket ws, CharSequence data, boolean last) {
                textBuffer.append(data);
                if (last) {
                    String text = textBuffer.toString();
                    textBuffer.setLength(0);
                    scheduler.execute(() -> handleServerMessage(ws, text));
                }
                ws.request(1);
                return null;
            }

            @Override
            public CompletionStage<?> onPing(WebSocket ws, ByteBuffer message) {
                ws.request(1);
                return null;
            }

            @Override
            public CompletionStage<?> onPong(WebSocket ws, ByteBuffer message) {
                ws.request(1);
                return null;
            }

            @Override
            public CompletionStage<?> onClose(WebSocket ws, int statusCode, String reason) {
                scheduler.execute(() -> handleDisconnected(ws, "closed " + statusCode + (reason == null || reason.isBlank() ? "" : " " + reason)));
                return null;
            }

            @Override
            public void onError(WebSocket ws, Throwable error) {
                scheduler.execute(() -> handleDisconnected(ws, "error " + (error == null ? "unknown" : error.getMessage())));
            }
        }

        private void handleDisconnected(WebSocket ws, String reason) {
            if (webSocket != ws) {
                return;
            }
            webSocket = null;
            wsOpen = false;
            welcomeReceived = false;
            welcomeMessage = null;
            advertisedCapabilities = false;
            inviteLifecycleSupported = false;
            protocolPingSupported = false;
            cancelPing();
            completePendingInviteFrames(new InviteFramesUnsupportedException(
                    "host signaling WebSocket disconnected: " + reason));
            if (closed.get()) {
                return;
            }
            LOGGER.debug("e4all: host signaling WebSocket disconnected ({}).", reason);
            scheduleReconnect(reason);
        }

        private void handleServerMessage(WebSocket ws, String text) {
            if (webSocket != ws || closed.get()) {
                return;
            }
            try {
                JsonElement parsed = JsonParser.parseString(text);
                if (!parsed.isJsonObject()) {
                    return;
                }
                JsonObject msg = parsed.getAsJsonObject();
                String type = optString(msg, "type");
                switch (type) {
                    case "welcome" -> {
                        welcomeMessage = msg.deepCopy();
                        welcomeReceived = true;
                        parseWelcomeCapabilities(msg);
                        if (msg.has("candidates") && msg.get("candidates").isJsonArray()) {
                            mergeGuestCandidates(msg.getAsJsonArray("candidates"));
                        }
                        synchronized (connectionStateLock) {
                            connectionStateLock.notifyAll();
                        }
                    }
                    case "candidates" -> {
                        if (msg.has("candidates") && msg.get("candidates").isJsonArray()) {
                            mergeGuestCandidates(msg.getAsJsonArray("candidates"));
                        }
                    }
                    case "punch_at" -> {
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
                        if (addrs.length == 0) {
                            return;
                        }
                        triggerPunchIfNew(pid + "@" + punchAtMs, addrs, punchAtMs, serverNowMs, System.currentTimeMillis());
                    }
                    case "invite_created", "invite_bound", "invite_updated",
                         "invite_heartbeat_ack", "session_ended", "invite_error" ->
                            handleInviteResponseFrame(msg, type);
                    case "error" -> {
                        String errorCode = optString(msg, "error");
                        LOGGER.debug("e4all: signaling WebSocket error: {}", errorCode);
                        if (!pendingInviteFrames.isEmpty()) {
                            boolean permanent = isUnsupportedFrameError(errorCode);
                            if (permanent) {
                                inviteFramesUnsupported = true;
                            }
                            completePendingInviteFrames(new InviteFramesUnsupportedException(
                                    "signaling WebSocket rejected invite frame: " + errorCode, permanent));
                        }
                    }
                    default -> {
                    }
                }
            } catch (Throwable t) {
                LOGGER.debug("e4all: could not parse signaling WebSocket message: {}", t.getMessage());
            }
        }

        private void mergeGuestCandidates(JsonArray arr) {
            synchronized (candidateLock) {
                for (JsonElement el : arr) {
                    if (!el.isJsonObject()) continue;
                    JsonObject obj = el.getAsJsonObject();
                    try {
                        String role = optString(obj, "role");
                        if (!role.isEmpty() && !"guest".equals(role)) continue;
                        DirectCandidate.CandidateType candidateType =
                                DirectCandidate.CandidateType.valueOf(optString(obj, "type"));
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
                        for (String addr : toSocketAddrStrings(List.of(c))) {
                            guestAddrsByPeer.computeIfAbsent(pid, k -> new LinkedHashSet<>()).add(addr);
                        }
                    } catch (Throwable ignored) {}
                }
            }
        }

        private String[] addrsForPeer(String peerId) {
            synchronized (candidateLock) {
                LinkedHashSet<String> out = new LinkedHashSet<>();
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
                return out.toArray(new String[0]);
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

        private static boolean isUnsupportedFrameError(String errorCode) {
            if (errorCode == null) {
                return false;
            }
            return switch (errorCode) {
                case "unsupported_message_type", "unknown_message_type", "invalid_message_type",
                     "payload_too_large", "unsupported" -> true;
                default -> false;
            };
        }

        private static Throwable unwrap(Throwable t) {
            Throwable curr = t;
            while (curr != null && curr.getCause() != null
                    && (curr instanceof java.util.concurrent.CompletionException
                    || curr instanceof java.util.concurrent.ExecutionException)) {
                curr = curr.getCause();
            }
            return curr == null ? t : curr;
        }

        @Override
        public void close() {
            if (!closed.compareAndSet(false, true)) {
                return;
            }
            if (sessionMetricStarted.compareAndSet(true, false)) {
                long elapsedMs = Math.max(0L, (System.nanoTime() - startedNanos) / 1_000_000L);
                JoinMetrics.INSTANCE.hostSessionEnded(elapsedMs);
            }
            ScheduledFuture<?> reconnect = reconnectTask;
            reconnectTask = null;
            if (reconnect != null) {
                reconnect.cancel(false);
            }
            cancelPing();
            completePendingInviteFrames(new InviteFramesUnsupportedException("host signaling handle closed"));
            WebSocket ws = this.webSocket;
            this.webSocket = null;
            this.wsOpen = false;
            if (ws != null) {
                try {
                    ws.sendClose(WebSocket.NORMAL_CLOSURE, "session closed")
                            .whenComplete((v, e) -> {
                                try { ws.abort(); } catch (Throwable ignored) {}
                            });
                } catch (Throwable ignored) {
                    try { ws.abort(); } catch (Throwable ignored2) {}
                }
            }
            scheduler.shutdownNow();
        }
    }
}
