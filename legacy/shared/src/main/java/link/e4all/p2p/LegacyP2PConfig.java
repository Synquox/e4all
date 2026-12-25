package link.e4all.p2p;

import java.util.ArrayList;
import java.util.List;

public final class LegacyP2PConfig {
    public static final String DEFAULT_INVITE_CODE_SERVICE_URL = "https://e4all-invite-code-worker.e4all.workers.dev";
    public static final String DEFAULT_SIGNALING_SERVICE_URL = "https://e4all-signaling-v2.e4all.workers.dev";
    public static final String RETIRED_SIGNALING_SERVICE_URL = "https://e4all-p2p-signaling-worker.e4all.workers.dev";
    public static final int DEFAULT_DIRECT_CONNECT_TIMEOUT_MS = 15_000;
    public static final int DEFAULT_SIGNALING_THRESHOLD_MS = 2_000;
    public static final String DEFAULT_STUN_SERVERS = "stun.cloudflare.com:3478,stun.l.google.com:19302";

    public final String inviteCodeServiceUrl;
    public final String signalingServiceUrl;
    public final int directConnectTimeoutMs;
    public final int directFirstSignalingThresholdMs;
    public final String[] stunServers;
    public final boolean useInsecureTLS;

    public LegacyP2PConfig(
            String inviteCodeServiceUrl,
            String signalingServiceUrl,
            int directConnectTimeoutMs,
            int directFirstSignalingThresholdMs,
            String stunServersRaw,
            boolean useInsecureTLS
    ) {
        this.inviteCodeServiceUrl = normalizeUrl(inviteCodeServiceUrl);
        this.signalingServiceUrl = normalizeSignalingUrl(signalingServiceUrl);
        this.directConnectTimeoutMs = Math.max(1_000, Math.min(directConnectTimeoutMs > 0 ? directConnectTimeoutMs : DEFAULT_DIRECT_CONNECT_TIMEOUT_MS, 60_000));
        this.directFirstSignalingThresholdMs = Math.max(0, Math.min(directFirstSignalingThresholdMs, this.directConnectTimeoutMs));
        this.stunServers = parseStunServers(stunServersRaw);
        this.useInsecureTLS = useInsecureTLS;
    }

    public static String normalizeUrl(String raw) {
        if (raw == null) {
            return null;
        }
        String trimmed = raw.trim();
        while (trimmed.endsWith("/")) {
            trimmed = trimmed.substring(0, trimmed.length() - 1);
        }
        return trimmed.isEmpty() ? null : trimmed;
    }

    public static String normalizeSignalingUrl(String raw) {
        String normalized = normalizeUrl(raw);
        if (normalized == null) {
            return null;
        }
        if (RETIRED_SIGNALING_SERVICE_URL.equalsIgnoreCase(normalized)) {
            return DEFAULT_SIGNALING_SERVICE_URL;
        }
        return normalized;
    }

    public static String[] parseStunServers(String raw) {
        String source = (raw == null || raw.trim().isEmpty()) ? DEFAULT_STUN_SERVERS : raw;
        String[] parts = source.split(",");
        List<String> out = new ArrayList<String>();
        for (int i = 0; i < parts.length; i++) {
            String item = parts[i].trim();
            if (!item.isEmpty()) {
                out.add(item.indexOf(':') >= 0 ? item : item + ":3478");
            }
        }
        return out.toArray(new String[out.size()]);
    }
}
