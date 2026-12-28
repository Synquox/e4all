package link.e4all.p2p;

import com.google.gson.Gson;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;

import javax.net.ssl.HttpsURLConnection;
import javax.net.ssl.SSLContext;
import javax.net.ssl.TrustManager;
import javax.net.ssl.X509TrustManager;
import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URI;
import java.net.URL;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.security.cert.X509Certificate;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

public final class LegacySignalingClient {
    private static final Gson GSON = new Gson();
    private static final int CONNECT_TIMEOUT_MS = 4_000;
    private static final int READ_TIMEOUT_MS = 5_000;

    public static final class HttpResponse {
        public final int status;
        public final String body;

        public HttpResponse(int status, String body) {
            this.status = status;
            this.body = body == null ? "" : body;
        }

        public boolean ok() {
            return status >= 200 && status < 300;
        }
    }

    public static final class BackendException extends RuntimeException {
        public final int httpStatus;
        public final String errorCode;

        public BackendException(int httpStatus, String errorCode, String message) {
            super(message);
            this.httpStatus = httpStatus;
            this.errorCode = errorCode;
        }
    }

    public static final class CreatedInvite {
        public final String code;
        public final String sessionId;
        public final long expiresAtMs;
        public final String deleteToken;

        public CreatedInvite(String code, String sessionId, long expiresAtMs, String deleteToken) {
            this.code = code;
            this.sessionId = sessionId;
            this.expiresAtMs = expiresAtMs;
            this.deleteToken = deleteToken;
        }
    }

    public static final class ReadySignal {
        public final long punchAtMs;
        public final long serverNowMs;

        public ReadySignal(long punchAtMs, long serverNowMs) {
            this.punchAtMs = punchAtMs;
            this.serverNowMs = serverNowMs;
        }
    }

    public static final class SignalingSnapshot {
        public final String sessionId;
        public final String role;
        public final List<DirectCandidate> candidates;
        public final Long punchAtMs;
        public final long serverNowMs;

        public SignalingSnapshot(String sessionId, String role, List<DirectCandidate> candidates, Long punchAtMs, long serverNowMs) {
            this.sessionId = sessionId;
            this.role = role;
            this.candidates = candidates == null ? Collections.<DirectCandidate>emptyList() : candidates;
            this.punchAtMs = punchAtMs;
            this.serverNowMs = serverNowMs;
        }
    }

    private final String baseUrl;
    private final int timeoutMs;
    private final boolean useInsecureTLS;

    public LegacySignalingClient(String baseUrl) {
        this(baseUrl, READ_TIMEOUT_MS, false);
    }

    public LegacySignalingClient(String baseUrl, int timeoutMs, boolean useInsecureTLS) {
        this.baseUrl = LegacyP2PConfig.normalizeUrl(baseUrl);
        this.timeoutMs = Math.max(500, Math.min(timeoutMs > 0 ? timeoutMs : READ_TIMEOUT_MS, 30_000));
        this.useInsecureTLS = useInsecureTLS;
    }

    public boolean isConfigured() {
        return baseUrl != null;
    }

    public int timeoutMs() {
        return timeoutMs;
    }

    public boolean useInsecureTLS() {
        return useInsecureTLS;
    }

    public URI webSocketUri(String sessionId, String role, String peerId) {
        if (!isConfigured() || isBlank(sessionId) || isBlank(role)) {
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
        try {
            StringBuilder sb = new StringBuilder(wsBase)
                    .append("/api/v1/sessions/")
                    .append(URLEncoder.encode(sessionId.trim(), "UTF-8"))
                    .append("/ws?role=")
                    .append(URLEncoder.encode(role.trim(), "UTF-8"));
            if (!isBlank(peerId)) {
                sb.append("&peerId=").append(URLEncoder.encode(peerId.trim(), "UTF-8"));
            }
            return URI.create(sb.toString());
        } catch (Throwable t) {
            return null;
        }
    }

    public static JsonObject buildCreatePayload(
            String longConnectionCode,
            String sessionId,
            int ttlSeconds,
            int leaseSeconds,
            String requestedCode,
            String requestedDeleteToken,
            String requestId
    ) {
        if (longConnectionCode == null || !longConnectionCode.trim().startsWith("v1_")) {
            throw new IllegalArgumentException("Long connection code must start with 'v1_'.");
        }
        JsonObject payload = new JsonObject();
        payload.addProperty("invite", longConnectionCode.trim());
        payload.addProperty("ttlSeconds", Math.max(60, Math.min(ttlSeconds, 86_400)));
        payload.addProperty("mode", "session");
        payload.addProperty("leaseSeconds", clampLeaseSeconds(leaseSeconds));
        if (!isBlank(sessionId)) {
            payload.addProperty("sessionId", sessionId.trim());
        }
        if (!isBlank(requestedCode)) {
            payload.addProperty("code", requestedCode.trim());
        }
        if (!isBlank(requestedDeleteToken)) {
            payload.addProperty("deleteToken", requestedDeleteToken);
        }
        if (!isBlank(requestId)) {
            payload.addProperty("requestId", requestId.trim());
        }
        return payload;
    }

    public static JsonObject buildHeartbeatPayload(String sessionId, int leaseSeconds) {
        JsonObject payload = new JsonObject();
        if (!isBlank(sessionId)) {
            payload.addProperty("sessionId", sessionId.trim());
        }
        payload.addProperty("leaseSeconds", clampLeaseSeconds(leaseSeconds));
        return payload;
    }

    public static JsonObject buildSessionEndPayload(
            String code,
            String deleteToken,
            String action,
            String expectedSessionId,
            String mode
    ) {
        JsonObject payload = new JsonObject();
        if (!isBlank(code)) {
            payload.addProperty("code", code.trim());
        }
        if (!isBlank(deleteToken)) {
            payload.addProperty("deleteToken", deleteToken);
        }
        if (!isBlank(action)) {
            payload.addProperty("action", action);
        }
        if (!isBlank(expectedSessionId)) {
            payload.addProperty("expectedSessionId", expectedSessionId.trim());
        }
        if (!isBlank(mode)) {
            payload.addProperty("mode", mode);
        }
        return payload;
    }

    public static CreatedInvite parseCreated(JsonObject json, String fallbackSessionId, String fallbackDeleteToken) {
        if (json == null || !json.has("code") || json.get("code").isJsonNull()) {
            throw new IllegalStateException("Invite-Code server returned invalid response.");
        }
        String resolvedSession = json.has("sessionId") && !json.get("sessionId").isJsonNull()
                ? json.get("sessionId").getAsString()
                : fallbackSessionId;
        long expiresAt = json.has("expiresAt") && !json.get("expiresAt").isJsonNull()
                ? json.get("expiresAt").getAsLong()
                : 0L;
        String deleteToken = json.has("deleteToken") && !json.get("deleteToken").isJsonNull()
                ? json.get("deleteToken").getAsString()
                : fallbackDeleteToken;
        return new CreatedInvite(json.get("code").getAsString(), resolvedSession, expiresAt, deleteToken);
    }

    private static int clampLeaseSeconds(int leaseSeconds) {
        if (leaseSeconds <= 0) {
            return 180;
        }
        return Math.max(30, Math.min(leaseSeconds, 43_200));
    }

    public CreatedInvite createInviteCode(String longConnectionCode, String sessionId, int ttlSeconds) throws Exception {
        return createInviteCode(longConnectionCode, sessionId, ttlSeconds, 180);
    }

    public CreatedInvite createInviteCode(
            String longConnectionCode,
            String sessionId,
            int ttlSeconds,
            int leaseSeconds
    ) throws Exception {
        return createInviteCode(longConnectionCode, sessionId, ttlSeconds, leaseSeconds, null, null, null);
    }

    public CreatedInvite createInviteCode(
            String longConnectionCode,
            String sessionId,
            int ttlSeconds,
            int leaseSeconds,
            String requestedCode,
            String requestedDeleteToken,
            String requestId
    ) throws Exception {
        if (!isConfigured()) {
            throw new IllegalStateException("Invite-Code server is not configured.");
        }
        JsonObject payload = buildCreatePayload(
                longConnectionCode, sessionId, ttlSeconds, leaseSeconds,
                requestedCode, requestedDeleteToken, requestId);
        HttpResponse resp = request("POST", baseUrl + "/api/v1/codes", GSON.toJson(payload), null, 1);
        if (!resp.ok()) {
            throw new BackendException(resp.status, extractErrorCode(resp.body),
                    "Invite-Code server returned HTTP " + resp.status);
        }
        JsonObject json = GSON.fromJson(resp.body, JsonObject.class);
        return parseCreated(json, sessionId, requestedDeleteToken);
    }

    public long heartbeat(String shortCode, String deleteToken, String sessionId, int leaseSeconds) throws Exception {
        if (!isConfigured()) {
            throw new IllegalStateException("Invite-Code server is not configured.");
        }
        if (isBlank(deleteToken)) {
            throw new IllegalArgumentException("Owner token is required for heartbeat.");
        }
        String normalized = normalizeShortCodeForPath(shortCode);
        JsonObject payload = buildHeartbeatPayload(sessionId, leaseSeconds);
        HttpResponse resp = request("POST", baseUrl + "/api/v1/codes/" + normalized + "/heartbeat",
                GSON.toJson(payload), deleteToken.trim(), 0);
        if (!resp.ok()) {
            throw new BackendException(resp.status, extractErrorCode(resp.body),
                    "Invite-Code heartbeat failed with HTTP " + resp.status);
        }
        JsonObject json = GSON.fromJson(resp.body, JsonObject.class);
        if (json != null && json.has("leaseExpiresAt") && !json.get("leaseExpiresAt").isJsonNull()) {
            return json.get("leaseExpiresAt").getAsLong();
        }
        return System.currentTimeMillis() + 60_000L;
    }

    public void deleteInviteCode(String shortCode, String deleteToken) {
        if (!isConfigured() || isBlank(shortCode) || isBlank(deleteToken)) {
            return;
        }
        try {
            String normalized = normalizeShortCodeForPath(shortCode);
            request("DELETE", baseUrl + "/api/v1/codes/" + normalized,
                    null, deleteToken.trim(), 0);
        } catch (Throwable ignored) {
        }
    }

    private static String normalizeShortCodeForPath(String raw) {
        if (raw == null) {
            throw new IllegalArgumentException("Short invite code is required.");
        }
        String cleaned = raw.trim().replace("-", "").replace(" ", "").toUpperCase();
        if (cleaned.length() != 8) {
            throw new IllegalArgumentException("Invalid short invite code format (expected XXXX-XXXX).");
        }
        return URLEncoder.encode(cleaned.substring(0, 4) + "-" + cleaned.substring(4));
    }

    public void publishCandidates(String sessionId, String role, String peerId, List<DirectCandidate> candidates) throws Exception {
        if (!isConfigured()) {
            throw new IllegalStateException("P2P-Signaling server is not configured.");
        }
        JsonObject payload = new JsonObject();
        payload.addProperty("role", role);
        if (!isBlank(peerId)) {
            payload.addProperty("peerId", peerId.trim());
        }
        JsonArray arr = new JsonArray();
        for (int i = 0; i < candidates.size(); i++) {
            DirectCandidate c = candidates.get(i);
            if (c == null || c.isTicket()) {
                continue;
            }
            JsonObject obj = new JsonObject();
            obj.addProperty("type", c.type().name());
            obj.addProperty("host", c.host());
            obj.addProperty("port", c.port());
            obj.addProperty("ts", c.createdAtMs());
            arr.add(obj);
        }
        payload.add("candidates", arr);
        HttpResponse resp = request("POST",
                baseUrl + "/api/v1/sessions/" + sessionId + "/candidates",
                GSON.toJson(payload), null, 1);
        if (!resp.ok()) {
            throw new BackendException(resp.status, extractErrorCode(resp.body),
                    "P2P-Signaling server returned HTTP " + resp.status);
        }
    }

    public ReadySignal signalReadyRecord(String sessionId, String role, String peerId) throws Exception {
        if (!isConfigured()) {
            throw new IllegalStateException("P2P-Signaling server is not configured.");
        }
        JsonObject payload = new JsonObject();
        payload.addProperty("role", role);
        if (!isBlank(peerId)) {
            payload.addProperty("peerId", peerId.trim());
        }
        HttpResponse resp = request("POST",
                baseUrl + "/api/v1/sessions/" + sessionId + "/ready",
                GSON.toJson(payload), null, 1);
        if (!resp.ok()) {
            throw new BackendException(resp.status, extractErrorCode(resp.body),
                    "P2P-Signaling ready signal failed with HTTP " + resp.status);
        }
        JsonObject json = GSON.fromJson(resp.body, JsonObject.class);
        long now = System.currentTimeMillis();
        long punchAtMs = json != null && json.has("punchAtMs") && !json.get("punchAtMs").isJsonNull()
                ? json.get("punchAtMs").getAsLong() : now;
        long serverNowMs = json != null && json.has("serverNowMs") && !json.get("serverNowMs").isJsonNull()
                ? json.get("serverNowMs").getAsLong() : 0L;
        return new ReadySignal(punchAtMs, serverNowMs);
    }

    public SignalingSnapshot fetchSnapshot(String sessionId, String peerRole, String peerId) throws Exception {
        if (!isConfigured()) {
            throw new IllegalStateException("P2P-Signaling server is not configured.");
        }
        String query = "role=" + URLEncoder.encode(peerRole, "UTF-8");
        if (!isBlank(peerId)) {
            query += "&peerId=" + URLEncoder.encode(peerId.trim(), "UTF-8");
        }
        HttpResponse resp = request("GET",
                baseUrl + "/api/v1/sessions/" + sessionId + "/candidates?" + query,
                null, null, 1);
        if (!resp.ok()) {
            throw new BackendException(resp.status, extractErrorCode(resp.body),
                    "P2P-Signaling server returned HTTP " + resp.status);
        }
        JsonObject json = GSON.fromJson(resp.body, JsonObject.class);
        List<DirectCandidate> result = new ArrayList<DirectCandidate>();
        if (json != null && json.has("candidates") && json.get("candidates").isJsonArray()) {
            JsonArray arr = json.getAsJsonArray("candidates");
            for (int i = 0; i < arr.size(); i++) {
                JsonElement el = arr.get(i);
                if (!el.isJsonObject()) continue;
                try {
                    JsonObject obj = el.getAsJsonObject();
                    DirectCandidate.CandidateType type = DirectCandidate.CandidateType.valueOf(obj.get("type").getAsString());
                    String host = obj.get("host").getAsString();
                    int port = obj.get("port").getAsInt();
                    long ts = obj.has("ts") && !obj.get("ts").isJsonNull()
                            ? obj.get("ts").getAsLong() : System.currentTimeMillis();
                    result.add(DirectCandidate.address(type, host, port, ts));
                } catch (Throwable ignored) {
                }
            }
        }
        Long punchAtMs = json != null && json.has("punchAtMs") && !json.get("punchAtMs").isJsonNull()
                ? Long.valueOf(json.get("punchAtMs").getAsLong()) : null;
        long serverNowMs = json != null && json.has("serverNowMs") && !json.get("serverNowMs").isJsonNull()
                ? json.get("serverNowMs").getAsLong() : 0L;
        return new SignalingSnapshot(sessionId, peerRole, result, punchAtMs, serverNowMs);
    }

    public void clearSession(String sessionId) {
        if (!isConfigured() || isBlank(sessionId)) {
            return;
        }
        try {
            request("DELETE", baseUrl + "/api/v1/sessions/" + sessionId + "/candidates", null, null, 0);
        } catch (Throwable ignored) {
        }
    }

    private HttpResponse request(String method, String urlString, String jsonBody, String bearerToken, int maxRetries) throws Exception {
        Exception last = null;
        int attempts = Math.max(1, maxRetries + 1);
        for (int attempt = 0; attempt < attempts; attempt++) {
            try {
                return requestOnce(method, urlString, jsonBody, bearerToken);
            } catch (IOException e) {
                last = e;
                if (attempt + 1 < attempts) {
                    try {
                        Thread.sleep(200L);
                    } catch (InterruptedException ie) {
                        Thread.currentThread().interrupt();
                        throw e;
                    }
                }
            }
        }
        throw last;
    }

    private HttpResponse requestOnce(String method, String urlString, String jsonBody, String bearerToken) throws Exception {
        URL url = new URL(urlString);
        HttpURLConnection conn = (HttpURLConnection) url.openConnection();
        if (useInsecureTLS && conn instanceof HttpsURLConnection) {
            applyInsecureSsl((HttpsURLConnection) conn);
        }
        conn.setConnectTimeout(Math.min(CONNECT_TIMEOUT_MS, timeoutMs));
        conn.setReadTimeout(timeoutMs);
        conn.setRequestMethod(method);
        conn.setRequestProperty("Accept", "application/json");
        if (!isBlank(bearerToken)) {
            conn.setRequestProperty("Authorization", "Bearer " + bearerToken);
        }
        if (jsonBody != null) {
            byte[] bytes = jsonBody.getBytes(StandardCharsets.UTF_8);
            conn.setDoOutput(true);
            conn.setRequestProperty("Content-Type", "application/json; charset=utf-8");
            conn.setFixedLengthStreamingMode(bytes.length);
            OutputStream os = conn.getOutputStream();
            try {
                os.write(bytes);
                os.flush();
            } finally {
                os.close();
            }
        }
        try {
            int status = conn.getResponseCode();
            InputStream stream = status >= 200 && status < 300 ? conn.getInputStream() : conn.getErrorStream();
            String body = readAll(stream);
            return new HttpResponse(status, body);
        } finally {
            conn.disconnect();
        }
    }

    static SSLContext createInsecureSslContext() throws Exception {
        TrustManager[] trustAll = new TrustManager[]{
                new X509TrustManager() {
                    @Override
                    public X509Certificate[] getAcceptedIssuers() {
                        return new X509Certificate[0];
                    }

                    @Override
                    public void checkClientTrusted(X509Certificate[] certs, String authType) {
                    }

                    @Override
                    public void checkServerTrusted(X509Certificate[] certs, String authType) {
                    }
                }
        };
        SSLContext ctx = SSLContext.getInstance("TLS");
        ctx.init(null, trustAll, new SecureRandom());
        return ctx;
    }

    private static void applyInsecureSsl(HttpsURLConnection conn) {
        try {
            conn.setSSLSocketFactory(createInsecureSslContext().getSocketFactory());
            conn.setHostnameVerifier((hostname, session) -> true);
        } catch (Throwable ignored) {
        }
    }

    private static String readAll(InputStream stream) throws IOException {
        if (stream == null) {
            return "";
        }
        StringBuilder sb = new StringBuilder();
        BufferedReader reader = new BufferedReader(new InputStreamReader(stream, StandardCharsets.UTF_8));
        try {
            String line;
            while ((line = reader.readLine()) != null) {
                sb.append(line);
            }
        } finally {
            reader.close();
        }
        return sb.toString();
    }

    private static String extractErrorCode(String body) {
        try {
            JsonObject obj = GSON.fromJson(body, JsonObject.class);
            if (obj != null && obj.has("error") && !obj.get("error").isJsonNull()) {
                return obj.get("error").getAsString();
            }
        } catch (Throwable ignored) {
        }
        return "http_error";
    }

    private static boolean isBlank(String s) {
        return s == null || s.trim().isEmpty();
    }
}
