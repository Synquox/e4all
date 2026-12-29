package link.e4all.p2p;

import link.e4mc.iroh.Endpoint;
import org.tinylog.Logger;
import org.tinylog.TaggedLogger;

import java.security.SecureRandom;
import java.util.Base64;
import java.util.Collections;
import java.util.concurrent.atomic.AtomicBoolean;

public final class LegacyHostSessionCoordinator implements AutoCloseable {
    private static final TaggedLogger LOGGER = Logger.tag("e4all_legacy");
    private static final SecureRandom RNG = new SecureRandom();
    private static final int DEFAULT_INVITE_TTL_SECONDS = 86_400;
    private static final int LEASE_SECONDS = 180;
    private static final long INVITE_CHANNEL_WAIT_MS = 2500L;
    private static final int MAX_INVITE_CODE_COLLISION_RETRIES = 3;

    public static final class RegistrationResult {
        public final String sessionId;
        public final String shortCode;
        public final String deleteToken;
        public final boolean signalingActive;

        public RegistrationResult(String sessionId, String shortCode, String deleteToken, boolean signalingActive) {
            this.sessionId = sessionId;
            this.shortCode = shortCode;
            this.deleteToken = deleteToken;
            this.signalingActive = signalingActive;
        }
    }

    private final LegacyP2PConfig config;
    private final AtomicBoolean closed = new AtomicBoolean(false);
    private final Object lock = new Object();

    private String sessionId;
    private String shortCode;
    private String deleteToken;
    private LegacyHolePunchCoordinator.HostHandle hostHandle;

    public LegacyHostSessionCoordinator(LegacyP2PConfig config) {
        this.config = config;
    }

    public static String generateSessionId() {
        byte[] bytes = new byte[12];
        RNG.nextBytes(bytes);
        return "s_" + Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
    }

    public String ensureSessionId() {
        if (config == null || config.signalingServiceUrl == null || config.signalingServiceUrl.trim().isEmpty()) {
            return null;
        }
        synchronized (lock) {
            if (this.sessionId == null) {
                this.sessionId = generateSessionId();
            }
            return this.sessionId;
        }
    }

    public String embedSessionId(String rawShareCode) {
        if (rawShareCode == null || rawShareCode.trim().isEmpty()) {
            return rawShareCode;
        }
        String base = rawShareCode.trim();
        if (!base.startsWith("v1_")) {
            base = "v1_" + base;
        }
        if (base.indexOf('#') >= 0) {
            return base;
        }
        String sid = ensureSessionId();
        if (sid == null || sid.trim().isEmpty()) {
            return base;
        }
        String meta = "t=" + System.currentTimeMillis() + ";s=" + sid.trim();
        String encoded = Base64.getUrlEncoder().withoutPadding()
                .encodeToString(meta.getBytes(java.nio.charset.StandardCharsets.UTF_8));
        return base + "#" + encoded;
    }

    public RegistrationResult startOrUpdate(String shareCode, Endpoint endpoint) {
        if (closed.get() || config == null) {
            return new RegistrationResult(null, null, null, false);
        }

        String sid;
        String existingCode;
        String existingToken;
        synchronized (lock) {
            if (this.sessionId == null) {
                this.sessionId = generateSessionId();
            }
            sid = this.sessionId;
            existingCode = this.shortCode;
            existingToken = this.deleteToken;
        }

        LegacyHolePunchCoordinator.HostHandle previous = null;
        LegacyHolePunchCoordinator.HostHandle started = null;
        boolean signalingActive = false;
        synchronized (lock) {
            if (closed.get()) {
                return new RegistrationResult(null, null, null, false);
            }
            if (config.signalingServiceUrl != null && sid != null) {
                if (this.hostHandle == null) {
                    this.hostHandle = createHostHandle(sid, endpoint);
                    started = this.hostHandle;
                }
                signalingActive = this.hostHandle != null && !this.hostHandle.isIncompatible();
            } else {
                previous = this.hostHandle;
                this.hostHandle = null;
            }
        }
        if (previous != null) {
            try {
                previous.close();
            } catch (Throwable ignored) {
            }
        }

        // Optional short code registration (best effort; falls back cleanly to v1_... Long Code).
        String resolvedCode = existingCode;
        String resolvedToken = existingToken;
        String resolvedSession = sid;
        if (resolvedCode == null && config.inviteCodeServiceUrl != null && shareCode != null && shareCode.startsWith("v1_")) {
            LegacyHolePunchCoordinator.HostHandle wsHandle = null;
            LegacySignalingClient inviteClient = null;
            try {
                LegacyHolePunchCoordinator.HostHandle current;
                synchronized (lock) {
                    current = this.hostHandle;
                }
                if (current != null && current.awaitInviteReady(INVITE_CHANNEL_WAIT_MS)) {
                    wsHandle = current;
                }
                inviteClient = new LegacySignalingClient(
                        config.inviteCodeServiceUrl, 5_000, config.useInsecureTLS);
                LegacySignalingClient.CreatedInvite created = null;
                boolean wsRejected = false;
                for (int attempt = 0; attempt < MAX_INVITE_CODE_COLLISION_RETRIES && created == null; attempt++) {
                    String candidateCode = LegacyInviteTokens.generateShortCode();
                    String candidateToken = LegacyInviteTokens.generateDeleteToken();
                    String requestId = LegacyInviteTokens.generateRequestId();
                    if (wsHandle != null) {
                        try {
                            created = wsHandle.createInvite(
                                    shareCode, sid, DEFAULT_INVITE_TTL_SECONDS, LEASE_SECONDS,
                                    candidateCode, candidateToken, requestId);
                        } catch (LegacyHolePunchCoordinator.InviteFramesUnsupportedException ue) {
                            wsHandle = null;
                        } catch (LegacyHolePunchCoordinator.InviteFrameException ife) {
                            if ("code_collision".equals(ife.errorCode())
                                    && attempt + 1 < MAX_INVITE_CODE_COLLISION_RETRIES) {
                                continue;
                            }
                            wsRejected = true;
                            LOGGER.debug("e4all: Invite-Code server rejected invite creation over WebSocket ({}).",
                                    ife.errorCode());
                            break;
                        } catch (Throwable t) {
                            wsHandle = null;
                            LOGGER.debug("e4all: Invite-Code WebSocket create failed ({}); falling back to HTTP.",
                                    t.getMessage());
                        }
                    }
                    if (created == null && !wsRejected) {
                        try {
                            created = inviteClient.createInviteCode(
                                    shareCode, sid, DEFAULT_INVITE_TTL_SECONDS, LEASE_SECONDS,
                                    candidateCode, candidateToken, requestId);
                        } catch (LegacySignalingClient.BackendException be) {
                            if ("code_collision".equals(be.errorCode)
                                    && attempt + 1 < MAX_INVITE_CODE_COLLISION_RETRIES) {
                                continue;
                            }
                            throw be;
                        }
                    }
                }
                if (created != null && created.code != null && !created.code.trim().isEmpty()) {
                    resolvedCode = created.code.trim();
                    resolvedToken = created.deleteToken;
                    if (created.sessionId != null && !created.sessionId.trim().isEmpty()) {
                        resolvedSession = created.sessionId.trim();
                    }
                    LOGGER.info("e4all: registered legacy short invite code '{}' (session {})",
                            resolvedCode, resolvedSession);
                }
            } catch (Throwable t) {
                LOGGER.debug("e4all: invite-code registration unavailable ({}); using Long Connection Code only.",
                        t.getMessage());
            }
        }

        LegacyHolePunchCoordinator.HostHandle restartPrevious = null;
        synchronized (lock) {
            if (closed.get()) {
                if (resolvedCode != null && !resolvedCode.equals(existingCode) && resolvedToken != null) {
                    new LegacySignalingClient(config.inviteCodeServiceUrl, 3_000, config.useInsecureTLS)
                            .deleteInviteCode(resolvedCode, resolvedToken);
                }
                return new RegistrationResult(null, null, null, false);
            }
            if (resolvedSession != null && !resolvedSession.equals(sid) && this.hostHandle != null) {
                restartPrevious = this.hostHandle;
                this.hostHandle = null;
                if (config.signalingServiceUrl != null) {
                    this.hostHandle = createHostHandle(resolvedSession, endpoint);
                    started = this.hostHandle;
                    signalingActive = this.hostHandle != null && !this.hostHandle.isIncompatible();
                } else {
                    signalingActive = false;
                }
            }
            this.sessionId = resolvedSession;
            this.shortCode = resolvedCode;
            this.deleteToken = resolvedToken;
        }
        if (restartPrevious != null) {
            try {
                restartPrevious.close();
            } catch (Throwable ignored) {
            }
        }
        return new RegistrationResult(resolvedSession, resolvedCode, resolvedToken, signalingActive || started != null);
    }

    private LegacyHolePunchCoordinator.HostHandle createHostHandle(String session, Endpoint endpoint) {
        LegacySignalingClient sigClient = new LegacySignalingClient(
                config.signalingServiceUrl, 5_000, config.useInsecureTLS);
        return LegacyHolePunchCoordinator.startHost(
                sigClient,
                session,
                endpoint,
                Collections.<DirectCandidate>emptyList(),
                config.stunServers
        );
    }

    public String getShortCode() {
        synchronized (lock) {
            return shortCode;
        }
    }

    public String getSessionId() {
        synchronized (lock) {
            return sessionId;
        }
    }

    @Override
    public void close() {
        if (!closed.compareAndSet(false, true)) {
            return;
        }
        LegacyHolePunchCoordinator.HostHandle handleToClose;
        String codeToDelete;
        String tokenToDelete;
        String sigSession;
        synchronized (lock) {
            handleToClose = this.hostHandle;
            this.hostHandle = null;
            codeToDelete = this.shortCode;
            tokenToDelete = this.deleteToken;
            sigSession = this.sessionId;
            this.shortCode = null;
            this.deleteToken = null;
        }

        boolean hasInvite = config != null
                && config.inviteCodeServiceUrl != null
                && codeToDelete != null
                && tokenToDelete != null;
        boolean hasSignal = config != null
                && config.signalingServiceUrl != null
                && sigSession != null;
        boolean cleanedOverWs = false;
        if (handleToClose != null && (hasInvite || hasSignal)) {
            if (handleToClose.awaitInviteReady(hasInvite ? 500L : 250L)) {
                try {
                    handleToClose.endSession(
                            hasInvite ? codeToDelete : null,
                            hasInvite ? tokenToDelete : null,
                            hasInvite ? "delete" : null,
                            hasInvite ? sigSession : null,
                            "session");
                    cleanedOverWs = true;
                } catch (Throwable t) {
                    LOGGER.debug("e4all: WebSocket session cleanup failed ({}); falling back to HTTP cleanup.",
                            t.getMessage());
                    cleanedOverWs = false;
                }
            }
        }
        if (handleToClose != null) {
            try {
                handleToClose.close(!cleanedOverWs);
            } catch (Throwable ignored) {
            }
        }
        if (!cleanedOverWs && hasInvite) {
            final String inviteUrl = config.inviteCodeServiceUrl;
            final boolean insecure = config.useInsecureTLS;
            final String code = codeToDelete;
            final String token = tokenToDelete;
            Thread cleanup = new Thread(() -> {
                try {
                    new LegacySignalingClient(inviteUrl, 3_000, insecure)
                            .deleteInviteCode(code, token);
                } catch (Throwable ignored) {
                }
            }, "e4all-legacy-invite-cleanup");
            cleanup.setDaemon(true);
            cleanup.start();
        }
    }
}
