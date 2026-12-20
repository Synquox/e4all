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

    public record CreatedInvite(String code, String sessionId, long expiresAtMs, String deleteToken) {}

    public record ResolvedInvite(String code, String invite, String sessionId, long expiresAtMs) {}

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
            if (!isConfigured()) {
                throw new IllegalStateException("Invite-Code server is not configured (use Long Connection Code directly).");
            }
            if (longConnectionCode == null || !longConnectionCode.trim().startsWith(ConnectionCode.PREFIX_V1)) {
                throw new IllegalArgumentException("Long connection code must start with 'v1_'.");
            }
            JsonObject payload = new JsonObject();
            payload.addProperty("invite", longConnectionCode.trim());
            payload.addProperty("ttlSeconds", Math.max(60, Math.min(ttlSeconds, 86_400)));
            if (sessionId != null && !sessionId.isBlank()) {
                payload.addProperty("sessionId", sessionId.trim());
            }
            HttpResponse resp = requestWithRetry("POST", baseUrl + "/api/v1/codes", GSON.toJson(payload), null, timeoutMs, maxRetries);
            if (resp.status() == 429) {
                throw new BackendException(429, "rate_limited", "Invite-Code server rate limit reached. Please wait and retry.");
            }
            if (!resp.ok()) {
                throw new BackendException(resp.status(), extractErrorCode(resp.body()),
                        "Invite-Code server returned HTTP " + resp.status() + ": " + extractErrorMessage(resp.body()));
            }
            JsonObject json = GSON.fromJson(resp.body(), JsonObject.class);
            if (json == null || !json.has("code")) {
                throw new IllegalStateException("Invite-Code server returned invalid response.");
            }
            return new CreatedInvite(
                    json.get("code").getAsString(),
                    json.has("sessionId") && !json.get("sessionId").isJsonNull() ? json.get("sessionId").getAsString() : sessionId,
                    json.has("expiresAt") && !json.get("expiresAt").isJsonNull() ? json.get("expiresAt").getAsLong() : 0L,
                    json.has("deleteToken") && !json.get("deleteToken").isJsonNull() ? json.get("deleteToken").getAsString() : null
            );
        }

        public String resolveInvite(String shortCode) throws Exception {
            return resolveInviteRecord(shortCode).invite();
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
                throw new BackendException(410, "code_expired",
                        "Invite code '" + normalized + "' has expired. Ask the host for a fresh code.");
            }
            if (resp.status() == 404) {
                throw new BackendException(404, "not_found",
                        "Invite code '" + normalized + "' was not found or has expired.");
            }
            if (resp.status() == 429) {
                throw new BackendException(429, "rate_limited",
                        "Too many invite lookups. Please wait a moment and try again.");
            }
            if (!resp.ok()) {
                throw new BackendException(resp.status(), extractErrorCode(resp.body()),
                        "Invite-Code server returned HTTP " + resp.status() + ": " + extractErrorMessage(resp.body()));
            }
            JsonObject json = GSON.fromJson(resp.body(), JsonObject.class);
            if (json == null || !json.has("invite")) {
                throw new IllegalStateException("Invite-Code server returned an empty invite.");
            }
            return new ResolvedInvite(
                    normalized,
                    json.get("invite").getAsString(),
                    json.has("sessionId") && !json.get("sessionId").isJsonNull() ? json.get("sessionId").getAsString() : null,
                    json.has("expiresAt") && !json.get("expiresAt").isJsonNull() ? json.get("expiresAt").getAsLong() : 0L
            );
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
