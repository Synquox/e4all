package link.e4all.p2p;

import com.google.gson.Gson;
import com.google.gson.JsonArray;
import com.google.gson.JsonObject;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URI;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

public final class BackendClients {
    private static final Gson GSON = new Gson();
    private static final int DEFAULT_CONNECT_TIMEOUT_MS = 4000;
    private static final int DEFAULT_READ_TIMEOUT_MS = 5000;
    private static final int DEFAULT_MAX_RETRIES = 1;

    private BackendClients() {}

    public record HttpResponse(int status, String body) {
        public boolean ok() {
            return status >= 200 && status < 300;
        }
    }

    public record ServerMetadata(
            String motd,
            String protocolVersion,
            boolean passwordRequired
    ) {
        public static ServerMetadata empty() {
            return new ServerMetadata("", "", false);
        }
    }

    public record CreatedInvite(
            String code,
            String sessionId,
            long expiresAtMs,
            String deleteToken,
            String mode,
            long leaseExpiresAtMs
    ) {
        public CreatedInvite(String code, String sessionId, long expiresAtMs, String deleteToken) {
            this(code, sessionId, expiresAtMs, deleteToken, "session", 0L);
        }

        public CreatedInvite(String code, String sessionId, long expiresAtMs, String deleteToken, String mode) {
            this(code, sessionId, expiresAtMs, deleteToken, mode, 0L);
        }
    }

    public record ResolvedInvite(
            String code,
            String invite,
            String sessionId,
            long expiresAtMs,
            long createdAtMs,
            boolean active,
            boolean offline,
            String mode,
            ServerMetadata metadata,
            Long leaseExpiresAtMs
    ) {
        public boolean usable() {
            return active && invite != null && !invite.isBlank();
        }
    }

    public record DeactivateResult(boolean deactivated, boolean mismatch, int httpStatus) {}

    public record PeerSignal(String peerId, long punchAtMs, long readyAtMs) {}

    public record ReadySignal(long punchAtMs, long serverNowMs) {}

    public record SignalingSnapshot(
            String sessionId,
            String role,
            List<DirectCandidate> candidates,
            Long punchAtMs,
            long serverNowMs,
            List<PeerSignal> signals
    ) {
        public SignalingSnapshot(String sessionId, String role, List<DirectCandidate> candidates, Long punchAtMs) {
            this(sessionId, role, candidates, punchAtMs, 0L, List.of());
        }
    }

    public static final class BackendException extends RuntimeException {
        private final int httpStatus;
        private final String errorCode;

        public BackendException(int httpStatus, String errorCode, String message) {
            super(message);
            this.httpStatus = httpStatus;
            this.errorCode = errorCode;
        }

        public int httpStatus() {
            return httpStatus;
        }

        public String errorCode() {
            return errorCode;
        }
    }

    public static final class InviteCodeClient {
        private final String baseUrl;
        private final int timeoutMs;
        private final int maxRetries;

        public InviteCodeClient(String baseUrl) {
            this(baseUrl, DEFAULT_READ_TIMEOUT_MS, DEFAULT_MAX_RETRIES);
        }

        public InviteCodeClient(String baseUrl, int timeoutMs, int maxRetries) {
            this.baseUrl = normalizeBaseUrl(baseUrl);
            this.timeoutMs = clampTimeout(timeoutMs);
            this.maxRetries = Math.max(0, Math.min(maxRetries, 5));
        }

        public boolean isConfigured() {
            return baseUrl != null;
        }

        public String createInvite(String longConnectionCode, int ttlSeconds) throws Exception {
            return createInviteRecord(longConnectionCode, null, ttlSeconds).code();
        }

        public CreatedInvite createInviteRecord(String longConnectionCode, String sessionId, int ttlSeconds) throws Exception {
            return createInviteRecord(longConnectionCode, sessionId, ttlSeconds, "session", ServerMetadata.empty(), 180);
        }

        public CreatedInvite createInviteRecord(
                String longConnectionCode,
                String sessionId,
                int ttlSeconds,
                String mode,
                ServerMetadata metadata,
                int leaseSeconds
        ) throws Exception {
            return createInviteRecord(longConnectionCode, sessionId, ttlSeconds, mode, metadata, leaseSeconds,
                    null, null, null);
        }

        public static JsonObject buildCreatePayload(
                String longConnectionCode,
                String sessionId,
                int ttlSeconds,
                String mode,
                ServerMetadata metadata,
                int leaseSeconds,
                String requestedCode,
                String requestedDeleteToken,
                String requestId
        ) {
            if (longConnectionCode == null || !longConnectionCode.trim().startsWith(ConnectionCode.PREFIX_V1)) {
                throw new IllegalArgumentException("Long connection code must start with 'v1_'.");
            }
            String normalizedMode = "saved".equalsIgnoreCase(mode) ? "saved" : "session";
            int maxTtl = "saved".equals(normalizedMode) ? 30 * 86_400 : 86_400;
            JsonObject payload = new JsonObject();
            payload.addProperty("invite", longConnectionCode.trim());
            payload.addProperty("ttlSeconds", Math.max(60, Math.min(ttlSeconds, maxTtl)));
            payload.addProperty("mode", normalizedMode);
            payload.addProperty("leaseSeconds", clampLeaseSeconds(leaseSeconds));
            payload.add("metadata", metadataToJson(metadata));
            if (sessionId != null && !sessionId.isBlank()) {
                payload.addProperty("sessionId", sessionId.trim());
            }
            if (requestedCode != null && !requestedCode.isBlank()) {
                payload.addProperty("code", requestedCode.trim());
            }
            if (requestedDeleteToken != null && !requestedDeleteToken.isBlank()) {
                payload.addProperty("deleteToken", requestedDeleteToken);
            }
            if (requestId != null && !requestId.isBlank()) {
                payload.addProperty("requestId", requestId.trim());
            }
            return payload;
        }

        public static JsonObject buildBindPayload(
                String longConnectionCode,
                String sessionId,
                ServerMetadata metadata,
                int leaseSeconds
        ) {
            if (longConnectionCode == null || !longConnectionCode.trim().startsWith(ConnectionCode.PREFIX_V1)) {
                throw new IllegalArgumentException("Long connection code must start with 'v1_'.");
            }
            JsonObject payload = new JsonObject();
            payload.addProperty("invite", longConnectionCode.trim());
            if (sessionId != null && !sessionId.isBlank()) {
                payload.addProperty("sessionId", sessionId.trim());
            }
            payload.addProperty("leaseSeconds", clampLeaseSeconds(leaseSeconds));
            payload.add("metadata", metadataToJson(metadata));
            return payload;
        }

        public static JsonObject buildHeartbeatPayload(String sessionId, int leaseSeconds) {
            JsonObject payload = new JsonObject();
            if (sessionId != null && !sessionId.isBlank()) {
                payload.addProperty("sessionId", sessionId.trim());
            }
            payload.addProperty("leaseSeconds", clampLeaseSeconds(leaseSeconds));
            return payload;
        }

        public static JsonObject buildMetadataPayload(ServerMetadata metadata) {
            JsonObject payload = new JsonObject();
            payload.add("metadata", metadataToJson(metadata));
            return payload;
        }

        public static JsonObject buildDeactivatePayload(String expectedSessionId) {
            JsonObject payload = new JsonObject();
            if (expectedSessionId != null && !expectedSessionId.isBlank()) {
                payload.addProperty("expectedSessionId", expectedSessionId.trim());
            }
            return payload;
        }

        public static JsonObject buildSessionEndPayload(String code, String deleteToken, String action,
                                                        String expectedSessionId, String mode) {
            JsonObject payload = new JsonObject();
            if (code != null && !code.isBlank()) {
                payload.addProperty("code", code.trim());
            }
            if (deleteToken != null && !deleteToken.isBlank()) {
                payload.addProperty("deleteToken", deleteToken);
            }
            if (action != null && !action.isBlank()) {
                payload.addProperty("action", action);
            }
            if (expectedSessionId != null && !expectedSessionId.isBlank()) {
                payload.addProperty("expectedSessionId", expectedSessionId.trim());
            }
            if (mode != null && !mode.isBlank()) {
                payload.addProperty("mode", mode);
            }
            return payload;
        }

        public static CreatedInvite parseCreated(JsonObject json, String fallbackSessionId,
                                                 String fallbackMode, String fallbackDeleteToken) {
            if (json == null || !json.has("code") || json.get("code").isJsonNull()) {
                throw new IllegalStateException("Invite-Code server returned invalid response.");
            }
            return new CreatedInvite(
                    json.get("code").getAsString(),
                    json.has("sessionId") && !json.get("sessionId").isJsonNull()
                            ? json.get("sessionId").getAsString() : fallbackSessionId,
                    json.has("expiresAt") && !json.get("expiresAt").isJsonNull()
                            ? json.get("expiresAt").getAsLong() : 0L,
                    json.has("deleteToken") && !json.get("deleteToken").isJsonNull()
                            ? json.get("deleteToken").getAsString() : fallbackDeleteToken,
                    json.has("mode") && !json.get("mode").isJsonNull()
                            ? json.get("mode").getAsString() : fallbackMode,
                    json.has("leaseExpiresAt") && !json.get("leaseExpiresAt").isJsonNull()
                            ? json.get("leaseExpiresAt").getAsLong() : 0L
            );
        }

        public static long parseLeaseExpiresAt(JsonObject json, long fallbackMs) {
            return json != null && json.has("leaseExpiresAt") && !json.get("leaseExpiresAt").isJsonNull()
                    ? json.get("leaseExpiresAt").getAsLong()
                    : fallbackMs;
        }

        public CreatedInvite createInviteRecord(
                String longConnectionCode,
                String sessionId,
                int ttlSeconds,
                String mode,
                ServerMetadata metadata,
                int leaseSeconds,
                String requestedCode,
                String requestedDeleteToken,
                String requestId
        ) throws Exception {
            if (!isConfigured()) {
                throw new IllegalStateException("Invite-Code server is not configured (use Long Connection Code directly).");
            }
            String normalizedMode = "saved".equalsIgnoreCase(mode) ? "saved" : "session";
            JsonObject payload = buildCreatePayload(longConnectionCode, sessionId, ttlSeconds, normalizedMode,
                    metadata, leaseSeconds, requestedCode, requestedDeleteToken, requestId);
            HttpResponse resp = requestWithRetry("POST", baseUrl + "/api/v1/codes", GSON.toJson(payload), null, timeoutMs, maxRetries);
            if (resp.status() == 429 || resp.status() == 503) {
                throw new BackendException(resp.status(), "rate_limited", inviteError(
                        "text.e4all_minecraft.servers.invite.error.rateLimitRetry",
                        "The free invite-code server reached its limit. Use a Long Connection Code (v1_...) directly, or try again later."));
            }
            if (!resp.ok()) {
                throw new BackendException(resp.status(), extractErrorCode(resp.body()), inviteError(
                        "text.e4all_minecraft.servers.invite.error.http",
                        "Invite-Code server returned HTTP %s: %s",
                        resp.status(), extractErrorMessage(resp.body())));
            }
            JsonObject json = GSON.fromJson(resp.body(), JsonObject.class);
            return parseCreated(json, sessionId, normalizedMode, requestedDeleteToken);
        }

        public ResolvedInvite bindSession(
                String shortCode,
                String deleteToken,
                String longConnectionCode,
                String sessionId,
                ServerMetadata metadata,
                int leaseSeconds
        ) throws Exception {
            if (!isConfigured()) {
                throw new IllegalStateException("Invite-Code server is not configured.");
            }
            if (deleteToken == null || deleteToken.isBlank()) {
                throw new IllegalArgumentException("Owner token is required to rebind a saved code.");
            }
            if (longConnectionCode == null || !longConnectionCode.trim().startsWith(ConnectionCode.PREFIX_V1)) {
                throw new IllegalArgumentException("Long connection code must start with 'v1_'.");
            }
            String normalized = requireNormalizedCode(shortCode);
            JsonObject payload = new JsonObject();
            payload.addProperty("invite", longConnectionCode.trim());
            if (sessionId != null && !sessionId.isBlank()) {
                payload.addProperty("sessionId", sessionId.trim());
            }
            payload.addProperty("leaseSeconds", clampLeaseSeconds(leaseSeconds));
            payload.add("metadata", metadataToJson(metadata));
            HttpResponse resp = requestWithRetry(
                    "POST",
                    baseUrl + "/api/v1/codes/" + normalized + "/session",
                    GSON.toJson(payload),
                    deleteToken,
                    timeoutMs,
                    maxRetries
            );
            if (resp.status() == 410) {
                throw new BackendException(410, "code_expired", inviteError(
                        "text.e4all_minecraft.servers.invite.error.savedExpired",
                        "Saved invite code '%s' has expired.", normalized));
            }
            if (resp.status() == 404) {
                throw new BackendException(404, "not_found", inviteError(
                        "text.e4all_minecraft.servers.invite.error.savedNotFound",
                        "Saved invite code '%s' was not found.", normalized));
            }
            if (!resp.ok()) {
                throw new BackendException(resp.status(), extractErrorCode(resp.body()), inviteError(
                        "text.e4all_minecraft.servers.invite.error.http",
                        "Invite-Code server returned HTTP %s: %s",
                        resp.status(), extractErrorMessage(resp.body())));
            }
            return parseResolved(normalized, GSON.fromJson(resp.body(), JsonObject.class));
        }

        public DeactivateResult deactivate(String shortCode, String deleteToken, String expectedSessionId) throws Exception {
            if (!isConfigured() || deleteToken == null || deleteToken.isBlank()) {
                return new DeactivateResult(false, false, 0);
            }
            String normalized = requireNormalizedCode(shortCode);
            JsonObject payload = new JsonObject();
            if (expectedSessionId != null && !expectedSessionId.isBlank()) {
                payload.addProperty("expectedSessionId", expectedSessionId.trim());
            }
            HttpResponse resp = requestWithRetry(
                    "POST",
                    baseUrl + "/api/v1/codes/" + normalized + "/deactivate",
                    GSON.toJson(payload),
                    deleteToken,
                    timeoutMs,
                    0
            );
            if (resp.status() == 409) {
                return new DeactivateResult(false, true, 409);
            }
            return new DeactivateResult(resp.ok(), false, resp.status());
        }

        public long heartbeat(String shortCode, String deleteToken, String sessionId, int leaseSeconds) throws Exception {
            if (!isConfigured()) {
                throw new IllegalStateException("Invite-Code server is not configured.");
            }
            if (deleteToken == null || deleteToken.isBlank()) {
                throw new IllegalArgumentException("Owner token is required for heartbeat.");
            }
            String normalized = requireNormalizedCode(shortCode);
            JsonObject payload = new JsonObject();
            if (sessionId != null && !sessionId.isBlank()) {
                payload.addProperty("sessionId", sessionId.trim());
            }
            payload.addProperty("leaseSeconds", clampLeaseSeconds(leaseSeconds));
            HttpResponse resp = requestWithRetry(
                    "POST",
                    baseUrl + "/api/v1/codes/" + normalized + "/heartbeat",
                    GSON.toJson(payload),
                    deleteToken,
                    timeoutMs,
                    0
            );
            if (!resp.ok()) {
                throw new BackendException(resp.status(), extractErrorCode(resp.body()), inviteError(
                        "text.e4all_minecraft.servers.invite.error.heartbeatHttp",
                        "Invite-Code heartbeat failed with HTTP %s: %s",
                        resp.status(), extractErrorMessage(resp.body())));
            }
            JsonObject json = GSON.fromJson(resp.body(), JsonObject.class);
            return json != null && json.has("leaseExpiresAt") && !json.get("leaseExpiresAt").isJsonNull()
                    ? json.get("leaseExpiresAt").getAsLong()
                    : System.currentTimeMillis() + 60_000L;
        }

        public ServerMetadata updateMetadata(String shortCode, String deleteToken, ServerMetadata metadata) throws Exception {
            if (!isConfigured() || deleteToken == null || deleteToken.isBlank()) {
                throw new IllegalStateException("Invite-Code server is not configured.");
            }
            String normalized = requireNormalizedCode(shortCode);
            JsonObject payload = new JsonObject();
            payload.add("metadata", metadataToJson(metadata));
            HttpResponse resp = requestWithRetry(
                    "POST",
                    baseUrl + "/api/v1/codes/" + normalized + "/metadata",
                    GSON.toJson(payload),
                    deleteToken,
                    timeoutMs,
                    0
            );
            if (!resp.ok()) {
                throw new BackendException(resp.status(), extractErrorCode(resp.body()), inviteError(
                        "text.e4all_minecraft.servers.invite.error.metadataHttp",
                        "Invite metadata update failed with HTTP %s: %s",
                        resp.status(), extractErrorMessage(resp.body())));
            }
            JsonObject json = GSON.fromJson(resp.body(), JsonObject.class);
            return parseMetadata(json != null && json.has("metadata") ? json.getAsJsonObject("metadata") : null);
        }

        public String resolveInvite(String shortCode) throws Exception {
            ResolvedInvite resolved = resolveInviteRecord(shortCode);
            if (!resolved.active() || resolved.invite() == null || resolved.invite().isBlank()) {
                throw new BackendException(409, "host_offline", inviteError(
                        "text.e4all_minecraft.servers.invite.error.hostOffline",
                        "Oops, this server is already closed!"));
            }
            return resolved.invite();
        }

        public ResolvedInvite resolveInviteRecord(String shortCode) throws Exception {
            if (!isConfigured()) {
                throw new IllegalStateException("Invite-Code server is not configured. Use a Long Connection Code (v1_...) instead.");
            }
            String normalized = ConnectionCode.normalizeShortCode(shortCode);
            if (normalized == null) {
                throw new IllegalArgumentException("Invalid short invite code format (expected XXXX-XXXX).");
            }
            HttpResponse resp = requestWithRetry("GET", baseUrl + "/api/v1/codes/" + normalized, null, null, timeoutMs, maxRetries);
            if (resp.status() == 410) {
                throw new BackendException(410, "code_expired", inviteError(
                        "text.e4all_minecraft.servers.invite.error.expiredAskHost",
                        "Invite code '%s' has expired. Ask the host for a fresh code.", normalized));
            }
            if (resp.status() == 404) {
                throw new BackendException(404, "not_found", inviteError(
                        "text.e4all_minecraft.servers.invite.error.notFoundOrExpired",
                        "Invite code '%s' was not found or has expired.", normalized));
            }
            if (resp.status() == 429 || resp.status() == 503) {
                throw new BackendException(resp.status(), "rate_limited", inviteError(
                        "text.e4all_minecraft.servers.invite.error.tooManyLookups",
                        "The free invite-code server reached its limit. Use a Long Connection Code (v1_...) directly, or try again later."));
            }
            if (!resp.ok()) {
                throw new BackendException(resp.status(), extractErrorCode(resp.body()), inviteError(
                        "text.e4all_minecraft.servers.invite.error.http",
                        "Invite-Code server returned HTTP %s: %s",
                        resp.status(), extractErrorMessage(resp.body())));
            }
            JsonObject json = GSON.fromJson(resp.body(), JsonObject.class);
            if (json == null || !json.has("code")) {
                throw new IllegalStateException("Invite-Code server returned an invalid response.");
            }
            return parseResolved(normalized, json);
        }

        private static String inviteError(String key, String fallback, Object... args) {
            return link.e4all.Mirror.translatedStringOrDefault(key, fallback, args);
        }

        public boolean deleteInvite(String shortCode, String deleteToken) throws Exception {
            if (!isConfigured() || deleteToken == null || deleteToken.isBlank()) {
                return false;
            }
            String normalized = ConnectionCode.normalizeShortCode(shortCode);
            if (normalized == null) {
                return false;
            }
            HttpResponse resp = requestWithRetry(
                    "DELETE",
                    baseUrl + "/api/v1/codes/" + normalized,
                    null,
                    deleteToken,
                    timeoutMs,
                    0
            );
            return resp.ok();
        }

        private String requireNormalizedCode(String shortCode) {
            String normalized = ConnectionCode.normalizeShortCode(shortCode);
            if (normalized == null) {
                throw new IllegalArgumentException("Invalid short invite code format (expected XXXX-XXXX).");
            }
            return normalized;
        }

        private static int clampLeaseSeconds(int leaseSeconds) {
            return Math.max(30, Math.min(leaseSeconds, 43_200));
        }

        public static JsonObject metadataToJson(ServerMetadata metadata) {
            JsonObject obj = new JsonObject();
            ServerMetadata m = metadata == null ? ServerMetadata.empty() : metadata;
            String motd = m.motd() == null ? "" : m.motd();
            String protocol = m.protocolVersion() == null ? "" : m.protocolVersion();
            obj.addProperty("motd", motd);
            obj.addProperty("protocolVersion", protocol);
            obj.addProperty("passwordRequired", m.passwordRequired());
            return obj;
        }

        public static ServerMetadata parseMetadata(JsonObject obj) {
            if (obj == null) {
                return ServerMetadata.empty();
            }
            String motd = obj.has("motd") && !obj.get("motd").isJsonNull() ? obj.get("motd").getAsString() : "";
            String protocol = obj.has("protocolVersion") && !obj.get("protocolVersion").isJsonNull()
                    ? obj.get("protocolVersion").getAsString() : "";
            boolean passwordRequired = obj.has("passwordRequired") && !obj.get("passwordRequired").isJsonNull()
                    && obj.get("passwordRequired").getAsBoolean();
            return new ServerMetadata(motd, protocol, passwordRequired);
        }

        public static ResolvedInvite parseResolved(String normalizedCode, JsonObject json) {
            if (json == null) {
                throw new IllegalStateException("Invite-Code server returned an empty response.");
            }
            String invite = json.has("invite") && !json.get("invite").isJsonNull()
                    ? json.get("invite").getAsString() : null;
            if (invite != null && invite.isBlank()) {
                invite = null;
            }
            // Older Worker responses did not include an explicit "active" flag; infer it from
            // the presence of an invite payload in that case.
            boolean active = json.has("active") && !json.get("active").isJsonNull()
                    ? json.get("active").getAsBoolean()
                    : invite != null;
            boolean offline = json.has("offline") && !json.get("offline").isJsonNull()
                    ? json.get("offline").getAsBoolean() : !active;
            String sessionId = json.has("sessionId") && !json.get("sessionId").isJsonNull()
                    ? json.get("sessionId").getAsString() : null;
            long createdAt = json.has("createdAt") && !json.get("createdAt").isJsonNull()
                    ? json.get("createdAt").getAsLong() : 0L;
            long expiresAt = json.has("expiresAt") && !json.get("expiresAt").isJsonNull()
                    ? json.get("expiresAt").getAsLong() : 0L;
            String mode = json.has("mode") && !json.get("mode").isJsonNull()
                    ? json.get("mode").getAsString() : "session";
            JsonObject metaObj = json.has("metadata") && !json.get("metadata").isJsonNull()
                    && json.get("metadata").isJsonObject() ? json.getAsJsonObject("metadata") : null;
            ServerMetadata metadata = parseMetadata(metaObj);
            Long leaseExpiresAt = json.has("leaseExpiresAt") && !json.get("leaseExpiresAt").isJsonNull()
                    ? json.get("leaseExpiresAt").getAsLong() : null;
            String code = json.has("code") && !json.get("code").isJsonNull()
                    ? json.get("code").getAsString() : normalizedCode;
            if (!active) {
                invite = null;
                sessionId = null;
            }
            return new ResolvedInvite(code, invite, sessionId, expiresAt, createdAt, active, offline, mode, metadata, leaseExpiresAt);
        }
    }

    public static final class SignalingClient {
        private final String baseUrl;
        private final int timeoutMs;
        private final int maxRetries;

        public SignalingClient(String baseUrl) {
            this(baseUrl, DEFAULT_READ_TIMEOUT_MS, DEFAULT_MAX_RETRIES);
        }

        public SignalingClient(String baseUrl, int timeoutMs, int maxRetries) {
            this.baseUrl = normalizeBaseUrl(baseUrl);
            this.timeoutMs = clampTimeout(timeoutMs);
            this.maxRetries = Math.max(0, Math.min(maxRetries, 5));
        }

        public boolean isConfigured() {
            return baseUrl != null;
        }

        public int timeoutMs() {
            return timeoutMs;
        }

        /** WebSocket URL for host/guest signaling, or null when signaling is disabled. */
        public URI webSocketUri(String sessionId, String role, String peerId) {
            if (!isConfigured() || sessionId == null || sessionId.isBlank() || role == null || role.isBlank()) {
                return null;
            }
            String wsBase;
            if (baseUrl.startsWith("https://")) {
                wsBase = "wss://" + baseUrl.substring("https://".length());
            } else if (baseUrl.startsWith("http://")) {
                wsBase = "ws://" + baseUrl.substring("http://".length());
            } else {
                return null;
            }
            StringBuilder sb = new StringBuilder(wsBase)
                    .append("/api/v1/sessions/")
                    .append(sessionId)
                    .append("/ws?role=")
                    .append(role);
            if (peerId != null && !peerId.isBlank()) {
                sb.append("&peerId=")
                        .append(java.net.URLEncoder.encode(peerId.trim(), StandardCharsets.UTF_8));
            }
            return URI.create(sb.toString());
        }

        public void publishCandidates(String sessionId, String role, List<DirectCandidate> candidates) throws Exception {
            publishCandidates(sessionId, role, null, candidates);
        }

        public void publishCandidates(String sessionId, String role, String peerId, List<DirectCandidate> candidates) throws Exception {
            if (!isConfigured()) {
                throw new IllegalStateException("P2P-Signaling server is not configured.");
            }
            JsonObject payload = new JsonObject();
            payload.addProperty("role", role);
            if (peerId != null && !peerId.isBlank()) {
                payload.addProperty("peerId", peerId.trim());
            }
            JsonArray arr = new JsonArray();
            for (DirectCandidate c : candidates) {
                if (c.isTicket()) continue;
                JsonObject obj = new JsonObject();
                obj.addProperty("type", c.type().name());
                obj.addProperty("host", c.host());
                obj.addProperty("port", c.port());
                obj.addProperty("ts", c.createdAtMs());
                arr.add(obj);
            }
            payload.add("candidates", arr);
            JoinMetrics.INSTANCE.workerRequest();
            HttpResponse resp = requestWithRetry(
                    "POST",
                    baseUrl + "/api/v1/sessions/" + sessionId + "/candidates",
                    GSON.toJson(payload),
                    null,
                    timeoutMs,
                    maxRetries
            );
            if (resp.status() == 429) {
                throw new BackendException(429, "rate_limited", "P2P-Signaling server rate limit reached.");
            }
            if (!resp.ok()) {
                throw new BackendException(resp.status(), extractErrorCode(resp.body()),
                        "P2P-Signaling server returned HTTP " + resp.status());
            }
        }

        public long signalReady(String sessionId, String role) throws Exception {
            return signalReadyRecord(sessionId, role, null).punchAtMs();
        }

        public ReadySignal signalReadyRecord(String sessionId, String role, String peerId) throws Exception {
            if (!isConfigured()) {
                throw new IllegalStateException("P2P-Signaling server is not configured.");
            }
            JsonObject payload = new JsonObject();
            payload.addProperty("role", role);
            if (peerId != null && !peerId.isBlank()) {
                payload.addProperty("peerId", peerId.trim());
            }
            JoinMetrics.INSTANCE.workerRequest();
            HttpResponse resp = requestWithRetry(
                    "POST",
                    baseUrl + "/api/v1/sessions/" + sessionId + "/ready",
                    GSON.toJson(payload),
                    null,
                    timeoutMs,
                    maxRetries
            );
            if (!resp.ok()) {
                throw new BackendException(resp.status(), extractErrorCode(resp.body()),
                        "P2P-Signaling ready signal failed with HTTP " + resp.status());
            }
            JsonObject json = GSON.fromJson(resp.body(), JsonObject.class);
            long now = System.currentTimeMillis();
            long punchAtMs = json != null && json.has("punchAtMs") ? json.get("punchAtMs").getAsLong() : now;
            long serverNowMs = json != null && json.has("serverNowMs") && !json.get("serverNowMs").isJsonNull()
                    ? json.get("serverNowMs").getAsLong()
                    : 0L;
            return new ReadySignal(punchAtMs, serverNowMs);
        }

        public List<DirectCandidate> fetchCandidates(String sessionId, String peerRole) throws Exception {
            return fetchSnapshot(sessionId, peerRole, null).candidates();
        }

        public SignalingSnapshot fetchSnapshot(String sessionId, String peerRole) throws Exception {
            return fetchSnapshot(sessionId, peerRole, null);
        }

        public SignalingSnapshot fetchSnapshot(String sessionId, String peerRole, String peerId) throws Exception {
            if (!isConfigured()) {
                throw new IllegalStateException("P2P-Signaling server is not configured.");
            }
            String query = "role=" + peerRole;
            if (peerId != null && !peerId.isBlank()) {
                query += "&peerId=" + java.net.URLEncoder.encode(peerId.trim(), StandardCharsets.UTF_8);
            }
            JoinMetrics.INSTANCE.workerRequest();
            HttpResponse resp = requestWithRetry(
                    "GET",
                    baseUrl + "/api/v1/sessions/" + sessionId + "/candidates?" + query,
                    null,
                    null,
                    timeoutMs,
                    maxRetries
            );
            if (resp.status() == 429) {
                throw new BackendException(429, "rate_limited", "P2P-Signaling server rate limit reached.");
            }
            if (!resp.ok()) {
                throw new BackendException(resp.status(), extractErrorCode(resp.body()),
                        "P2P-Signaling server returned HTTP " + resp.status());
            }
            JsonObject json = GSON.fromJson(resp.body(), JsonObject.class);
            List<DirectCandidate> result = new ArrayList<>();
            if (json != null && json.has("candidates") && json.get("candidates").isJsonArray()) {
                for (var el : json.getAsJsonArray("candidates")) {
                    try {
                        JsonObject obj = el.getAsJsonObject();
                        DirectCandidate.CandidateType type = DirectCandidate.CandidateType.valueOf(obj.get("type").getAsString());
                        String host = obj.get("host").getAsString();
                        int port = obj.get("port").getAsInt();
                        long ts = obj.has("ts") ? obj.get("ts").getAsLong() : System.currentTimeMillis();
                        result.add(DirectCandidate.address(type, host, port, ts));
                    } catch (Throwable ignored) {
                    }
                }
            }
            Long punchAtMs = (json != null && json.has("punchAtMs") && !json.get("punchAtMs").isJsonNull())
                    ? json.get("punchAtMs").getAsLong()
                    : null;
            long serverNowMs = (json != null && json.has("serverNowMs") && !json.get("serverNowMs").isJsonNull())
                    ? json.get("serverNowMs").getAsLong()
                    : 0L;
            List<PeerSignal> signals = new ArrayList<>();
            if (json != null && json.has("signals") && json.get("signals").isJsonArray()) {
                for (var el : json.getAsJsonArray("signals")) {
                    try {
                        JsonObject obj = el.getAsJsonObject();
                        String pid = obj.has("peerId") && !obj.get("peerId").isJsonNull() ? obj.get("peerId").getAsString() : "";
                        long pAt = obj.get("punchAtMs").getAsLong();
                        long rAt = obj.has("readyAtMs") && !obj.get("readyAtMs").isJsonNull() ? obj.get("readyAtMs").getAsLong() : 0L;
                        signals.add(new PeerSignal(pid, pAt, rAt));
                    } catch (Throwable ignored) {}
                }
            }
            return new SignalingSnapshot(sessionId, peerRole, result, punchAtMs, serverNowMs, signals);
        }

        public void clearSession(String sessionId) throws Exception {
            if (!isConfigured() || sessionId == null || sessionId.isBlank()) {
                return;
            }
            JoinMetrics.INSTANCE.hostWorkerRequest();
            requestWithRetry("DELETE", baseUrl + "/api/v1/sessions/" + sessionId + "/candidates", null, null, timeoutMs, 0);
        }
    }

    private static int clampTimeout(int timeoutMs) {
        if (timeoutMs <= 0) return DEFAULT_READ_TIMEOUT_MS;
        return Math.max(500, Math.min(timeoutMs, 30_000));
    }

    private static String normalizeBaseUrl(String raw) {
        if (raw == null || raw.isBlank()) return null;
        String s = raw.trim().replaceAll("/+$", "");
        return s.isEmpty() ? null : s;
    }

    private static String extractErrorCode(String body) {
        try {
            JsonObject obj = GSON.fromJson(body, JsonObject.class);
            if (obj != null && obj.has("error") && !obj.get("error").isJsonNull()) {
                return obj.get("error").getAsString();
            }
        } catch (Throwable ignored) {}
        return "http_error";
    }

    private static String extractErrorMessage(String body) {
        try {
            JsonObject obj = GSON.fromJson(body, JsonObject.class);
            if (obj != null && obj.has("message") && !obj.get("message").isJsonNull()) {
                return obj.get("message").getAsString();
            }
            if (obj != null && obj.has("error") && !obj.get("error").isJsonNull()) {
                return obj.get("error").getAsString();
            }
        } catch (Throwable ignored) {}
        return body == null ? "" : (body.length() > 160 ? body.substring(0, 160) : body);
    }

    private static HttpResponse requestWithRetry(
            String method,
            String urlString,
            String jsonBody,
            String bearerToken,
            int timeoutMs,
            int maxRetries
    ) throws Exception {
        Exception lastErr = null;
        for (int attempt = 0; attempt <= maxRetries; attempt++) {
            try {
                HttpResponse resp = request(method, urlString, jsonBody, bearerToken, timeoutMs);
                // don't retry 4xx
                if (resp.status() < 500 || attempt == maxRetries) {
                    return resp;
                }
            } catch (IOException io) {
                lastErr = io;
                if (attempt == maxRetries) {
                    throw io;
                }
            }
            try {
                Thread.sleep(200L * (attempt + 1));
            } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
                throw lastErr != null ? lastErr : ie;
            }
        }
        throw lastErr != null ? lastErr : new IOException("Backend request failed");
    }

    private static HttpResponse request(
            String method,
            String urlString,
            String jsonBody,
            String bearerToken,
            int timeoutMs
    ) throws IOException {
        HttpURLConnection conn = (HttpURLConnection) new URL(urlString).openConnection();
        conn.setRequestMethod(method);
        conn.setConnectTimeout(Math.min(DEFAULT_CONNECT_TIMEOUT_MS, timeoutMs));
        conn.setReadTimeout(timeoutMs);
        conn.setRequestProperty("Accept", "application/json");
        if (bearerToken != null && !bearerToken.isBlank()) {
            conn.setRequestProperty("Authorization", "Bearer " + bearerToken);
        }
        if (jsonBody != null) {
            conn.setDoOutput(true);
            conn.setRequestProperty("Content-Type", "application/json; charset=utf-8");
            byte[] bytes = jsonBody.getBytes(StandardCharsets.UTF_8);
            try (OutputStream out = conn.getOutputStream()) {
                out.write(bytes);
            }
        }
        try {
            int status = conn.getResponseCode();
            InputStream stream = status >= 200 && status < 400 ? conn.getInputStream() : conn.getErrorStream();
            StringBuilder sb = new StringBuilder();
            if (stream != null) {
                try (BufferedReader reader = new BufferedReader(new InputStreamReader(stream, StandardCharsets.UTF_8))) {
                    String line;
                    while ((line = reader.readLine()) != null) {
                        sb.append(line);
                    }
                }
            }
            return new HttpResponse(status, sb.toString());
        } finally {
            conn.disconnect();
        }
    }
}
