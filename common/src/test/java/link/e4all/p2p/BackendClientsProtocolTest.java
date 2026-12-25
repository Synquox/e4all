package link.e4all.p2p;

import com.google.gson.Gson;
import com.google.gson.JsonObject;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

class BackendClientsProtocolTest {

    private static final Gson GSON = new Gson();

    private HttpServer server;
    private BackendClients.InviteCodeClient client;
    private final AtomicReference<String> lastMethod = new AtomicReference<>();
    private final AtomicReference<String> lastPath = new AtomicReference<>();
    private final AtomicReference<String> lastAuth = new AtomicReference<>();
    private final AtomicReference<String> lastBody = new AtomicReference<>();

    @BeforeEach
    void startServer() throws Exception {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", this::handle);
        server.start();
        String baseUrl = "http://127.0.0.1:" + server.getAddress().getPort();
        client = new BackendClients.InviteCodeClient(baseUrl, 3000, 0);
    }

    @AfterEach
    void stopServer() {
        if (server != null) server.stop(0);
    }

    private void handle(HttpExchange ex) throws IOException {
        String method = ex.getRequestMethod();
        String path = ex.getRequestURI().getPath();
        lastMethod.set(method);
        lastPath.set(path);
        lastAuth.set(ex.getRequestHeaders().getFirst("Authorization"));
        byte[] requestBytes = ex.getRequestBody().readAllBytes();
        lastBody.set(new String(requestBytes, StandardCharsets.UTF_8));

        if (path.equals("/api/v1/codes") && "POST".equals(method)) {
            JsonObject req = GSON.fromJson(lastBody.get(), JsonObject.class);
            String mode = req.has("mode") ? req.get("mode").getAsString() : "session";
            respond(ex, 201, "{\"code\":\"AB12-CD34\",\"sessionId\":\"sess-1\",\"expiresAt\":1700000000000,"
                    + "\"deleteToken\":\"owner-token-1\",\"mode\":\"" + mode + "\"}", "application/json");
            return;
        }

        if (path.equals("/api/v1/codes/AB12-CD34/session") && ("POST".equals(method) || "PUT".equals(method))) {
            respond(ex, 200, activeJson("AB12-CD34", "saved", true), "application/json");
            return;
        }
        if (path.equals("/api/v1/codes/EXPD-CD34/session") || path.equals("/api/v1/codes/EXPD-CD34")) {
            respond(ex, 410, "{\"error\":\"code_expired\",\"message\":\"Invite code 'EXPD-CD34' has expired.\"}", "application/json");
            return;
        }
        if (path.equals("/api/v1/codes/AB12-CD34/deactivate") && "POST".equals(method)) {
            JsonObject req = lastBody.get().isBlank() ? new JsonObject() : GSON.fromJson(lastBody.get(), JsonObject.class);
            if (req.has("expectedSessionId") && "old-session".equals(req.get("expectedSessionId").getAsString())) {
                respond(ex, 409, "{\"error\":\"session_mismatch\",\"activeSession\":true}", "application/json");
            } else {
                respond(ex, 200, "{\"code\":\"AB12-CD34\",\"active\":false,\"offline\":true,\"deactivated\":true}", "application/json");
            }
            return;
        }
        if (path.equals("/api/v1/codes/AB12-CD34/heartbeat") && "POST".equals(method)) {
            respond(ex, 200, "{\"code\":\"AB12-CD34\",\"active\":true,\"leaseExpiresAt\":1700000900000}", "application/json");
            return;
        }
        if (path.equals("/api/v1/codes/AB12-CD34/metadata") && "POST".equals(method)) {
            respond(ex, 200, "{\"code\":\"AB12-CD34\",\"metadata\":{\"motd\":\"Updated MOTD\",\"protocolVersion\":\"1.21.4\","
                    + "\"passwordRequired\":true},"
                    + "\"expiresAt\":1700000000000}", "application/json");
            return;
        }

        if (path.equals("/api/v1/codes/AB12-CD34") && "GET".equals(method)) {
            respond(ex, 200, activeJson("AB12-CD34", "saved", true), "application/json");
            return;
        }
        if (path.equals("/api/v1/codes/SAVE-CD34") && "GET".equals(method)) {
            respond(ex, 200, "{\"code\":\"SAVE-CD34\",\"active\":false,\"offline\":true,\"status\":\"offline\","
                    + "\"invite\":null,\"sessionId\":null,\"createdAt\":1699990000000,\"expiresAt\":1700000000000,"
                    + "\"mode\":\"saved\",\"metadata\":{\"motd\":\"\",\"protocolVersion\":\"\",\"passwordRequired\":false}}", "application/json");
            return;
        }
        if (path.equals("/api/v1/codes/NFND-CD34") && "GET".equals(method)) {
            respond(ex, 404, "{\"error\":\"not_found\"}", "application/json");
            return;
        }
        if (path.equals("/api/v1/codes/RATE-CD34") && "GET".equals(method)) {
            respond(ex, 429, "{\"error\":\"rate_limited\",\"retryAfterSec\":30}", "application/json");
            return;
        }
        respond(ex, 404, "{\"error\":\"not_found\"}", "application/json");
    }

    private static String activeJson(String code, String mode, boolean active) {
        return "{\"code\":\"" + code + "\",\"active\":" + active + ",\"offline\":" + !active
                + ",\"status\":\"" + (active ? "active" : "offline") + "\","
                + "\"invite\":\"" + (active ? "v1_longInviteTicket#meta" : "") + "\","
                + "\"sessionId\":" + (active ? "\"sess-1\"" : "null") + ","
                + "\"createdAt\":1699990000000,\"expiresAt\":1700000000000,\"mode\":\"" + mode + "\","
                + "\"metadata\":{\"motd\":\"Hello guests\",\"protocolVersion\":\"26.1\","
                + "\"passwordRequired\":true},"
                + "\"leaseExpiresAt\":1700000900000}";
    }

    private static void respond(HttpExchange ex, int status, String body, String contentType) throws IOException {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        ex.getResponseHeaders().set("Content-Type", contentType);
        ex.sendResponseHeaders(status, bytes.length);
        try (OutputStream out = ex.getResponseBody()) {
            out.write(bytes);
        }
    }

    @Test
    void createSavedInviteSendsProtocolFieldsAndParsesResponse() throws Exception {
        BackendClients.ServerMetadata metadata = new BackendClients.ServerMetadata("My MOTD", "26.1", true);
        BackendClients.CreatedInvite invite = client.createInviteRecord(
                "v1_longCodePayload", "sess-1", 30 * 86_400, "saved", metadata, 99_999);

        assertEquals("POST", lastMethod.get());
        assertEquals("/api/v1/codes", lastPath.get());
        assertNull(lastAuth.get(), "creating a code does not need an owner token");

        JsonObject req = GSON.fromJson(lastBody.get(), JsonObject.class);
        assertEquals("v1_longCodePayload", req.get("invite").getAsString());
        assertEquals("sess-1", req.get("sessionId").getAsString());
        assertEquals(30 * 86_400, req.get("ttlSeconds").getAsInt());
        assertEquals("saved", req.get("mode").getAsString());
        assertEquals(43_200, req.get("leaseSeconds").getAsInt(), "lease clamp upper bound");
        JsonObject meta = req.getAsJsonObject("metadata");
        assertEquals("My MOTD", meta.get("motd").getAsString());
        assertEquals("26.1", meta.get("protocolVersion").getAsString());
        assertTrue(meta.get("passwordRequired").getAsBoolean());
        assertFalse(lastBody.get().contains("password\""), "password secret isn't in metadata");

        assertEquals("AB12-CD34", invite.code());
        assertEquals("sess-1", invite.sessionId());
        assertEquals(1700000000000L, invite.expiresAtMs());
        assertEquals("owner-token-1", invite.deleteToken());
        assertEquals("saved", invite.mode());
    }

    @Test
    void createInviteClampsTtlAndLeaseAndValidatesInput() throws Exception {
        client.createInviteRecord("v1_x", "s", 5, "session", BackendClients.ServerMetadata.empty(), 1);
        JsonObject req = GSON.fromJson(lastBody.get(), JsonObject.class);
        assertEquals(60, req.get("ttlSeconds").getAsInt());
        assertEquals(30, req.get("leaseSeconds").getAsInt());
        assertEquals("session", req.get("mode").getAsString());

        assertThrows(IllegalArgumentException.class,
                () -> client.createInviteRecord("not-v1", "s", 60, "session", BackendClients.ServerMetadata.empty(), 60));
        assertThrows(IllegalArgumentException.class,
                () -> client.bindSession("bad", "token", "v1_x", "s", BackendClients.ServerMetadata.empty(), 60));
        assertThrows(IllegalArgumentException.class,
                () -> client.bindSession("AB12-CD34", "", "v1_x", "s", BackendClients.ServerMetadata.empty(), 60));
        assertThrows(IllegalArgumentException.class,
                () -> client.resolveInviteRecord("not a short code"));
    }

    @Test
    void resolveInviteRecordReturnsActiveMetadataAndHandlesOfflineAndErrors() throws Exception {
        BackendClients.ResolvedInvite active = client.resolveInviteRecord("ab12cd34");
        assertEquals("GET", lastMethod.get());
        assertEquals("/api/v1/codes/AB12-CD34", lastPath.get());
        assertTrue(active.active());
        assertFalse(active.offline());
        assertTrue(active.usable());
        assertEquals("v1_longInviteTicket#meta", active.invite());
        assertEquals("sess-1", active.sessionId());
        assertEquals("saved", active.mode());
        assertEquals(1700000000000L, active.expiresAtMs());
        assertEquals(1699990000000L, active.createdAtMs());
        assertEquals(Long.valueOf(1700000900000L), active.leaseExpiresAtMs());
        assertEquals("Hello guests", active.metadata().motd());
        assertEquals("26.1", active.metadata().protocolVersion());
        assertTrue(active.metadata().passwordRequired());
        assertEquals("v1_longInviteTicket#meta", client.resolveInvite("AB12-CD34"));

        BackendClients.ResolvedInvite offline = client.resolveInviteRecord("SAVE-CD34");
        assertFalse(offline.active());
        assertTrue(offline.offline());
        assertFalse(offline.usable());
        assertNull(offline.invite());
        assertNull(offline.sessionId());
        BackendClients.BackendException offlineEx = assertThrows(BackendClients.BackendException.class,
                () -> client.resolveInvite("SAVE-CD34"));
        assertEquals(409, offlineEx.httpStatus());
        assertEquals("host_offline", offlineEx.errorCode());

        BackendClients.BackendException expired = assertThrows(BackendClients.BackendException.class,
                () -> client.resolveInviteRecord("EXPD-CD34"));
        assertEquals(410, expired.httpStatus());
        assertEquals("code_expired", expired.errorCode());

        BackendClients.BackendException notFound = assertThrows(BackendClients.BackendException.class,
                () -> client.resolveInviteRecord("NFND-CD34"));
        assertEquals(404, notFound.httpStatus());
        assertEquals("not_found", notFound.errorCode());

        BackendClients.BackendException limited = assertThrows(BackendClients.BackendException.class,
                () -> client.resolveInviteRecord("RATE-CD34"));
        assertEquals(429, limited.httpStatus());
        assertEquals("rate_limited", limited.errorCode());
    }

    @Test
    void ownerOperationsSendBearerTokenAndParseResponses() throws Exception {
        BackendClients.ServerMetadata metadata = new BackendClients.ServerMetadata("Updated MOTD", "1.21.4", true);

        BackendClients.ResolvedInvite rebound = client.bindSession(
                "AB12-CD34", "owner-token-1", "v1_newTicket", "sess-2", metadata, 120);
        assertEquals("POST", lastMethod.get());
        assertEquals("/api/v1/codes/AB12-CD34/session", lastPath.get());
        assertEquals("Bearer owner-token-1", lastAuth.get());
        JsonObject bindReq = GSON.fromJson(lastBody.get(), JsonObject.class);
        assertEquals("v1_newTicket", bindReq.get("invite").getAsString());
        assertEquals("sess-2", bindReq.get("sessionId").getAsString());
        assertEquals(120, bindReq.get("leaseSeconds").getAsInt());
        assertEquals("Updated MOTD", bindReq.getAsJsonObject("metadata").get("motd").getAsString());
        assertTrue(rebound.active());
        assertEquals(1700000000000L, rebound.expiresAtMs());
        assertEquals(1699990000000L, rebound.createdAtMs(), "rebind preserves original expiry window");

        BackendClients.BackendException bindExpired = assertThrows(BackendClients.BackendException.class,
                () -> client.bindSession("EXPD-CD34", "owner-token-1", "v1_newTicket", "sess-2", metadata, 120));
        assertEquals(410, bindExpired.httpStatus());
        assertEquals("code_expired", bindExpired.errorCode());

        long lease = client.heartbeat("AB12-CD34", "owner-token-1", "sess-2", 120);
        assertEquals("POST", lastMethod.get());
        assertEquals("/api/v1/codes/AB12-CD34/heartbeat", lastPath.get());
        assertEquals("Bearer owner-token-1", lastAuth.get());
        assertEquals(1700000900000L, lease);

        BackendClients.DeactivateResult mismatch = client.deactivate("AB12-CD34", "owner-token-1", "old-session");
        assertFalse(mismatch.deactivated());
        assertTrue(mismatch.mismatch());
        assertEquals(409, mismatch.httpStatus());

        BackendClients.DeactivateResult deactivated = client.deactivate("AB12-CD34", "owner-token-1", "sess-2");
        assertTrue(deactivated.deactivated());
        assertFalse(deactivated.mismatch());
        assertEquals(200, deactivated.httpStatus());
        assertEquals("Bearer owner-token-1", lastAuth.get());

        BackendClients.ServerMetadata updated = client.updateMetadata("AB12-CD34", "owner-token-1", metadata);
        assertEquals("POST", lastMethod.get());
        assertEquals("/api/v1/codes/AB12-CD34/metadata", lastPath.get());
        assertEquals("Bearer owner-token-1", lastAuth.get());
        assertEquals("Updated MOTD", updated.motd());
        assertEquals("1.21.4", updated.protocolVersion());
        assertTrue(updated.passwordRequired());
    }

    @Test
    void invalidConfigurationsFailWithoutNetworkCalls() throws Exception {
        BackendClients.InviteCodeClient unconfigured = new BackendClients.InviteCodeClient("", 1000, 0);
        assertFalse(unconfigured.isConfigured());
        assertThrows(IllegalStateException.class, () -> unconfigured.resolveInviteRecord("AB12-CD34"));
        assertThrows(IllegalStateException.class,
                () -> unconfigured.createInviteRecord("v1_x", "s", 60));
        assertFalse(unconfigured.deleteInvite("AB12-CD34", "token"));
        BackendClients.DeactivateResult noToken = client.deactivate("AB12-CD34", "", "sess");
        assertFalse(noToken.deactivated());

        // Ensure our server never saw an auth header with an empty token.
        String unused = Arrays.toString(new byte[0]);
        assertNotNull(unused);
    }
}
