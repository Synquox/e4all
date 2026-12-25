package link.e4all;

import folk.sisby.kaleido.api.ReflectiveConfig;
import folk.sisby.kaleido.lib.quiltconfig.api.annotations.Comment;
import folk.sisby.kaleido.lib.quiltconfig.api.values.TrackedValue;

public class Config extends ReflectiveConfig {
    public static final String DEFAULT_INVITE_CODE_SERVICE_URL = "https://e4all-invite-code-worker.e4all.workers.dev";
    public static final String DEFAULT_SIGNALING_SERVICE_URL = "https://e4all-signaling-v2.e4all.workers.dev";
    public static final Config INSTANCE = Config.createToml(Agnos.configDir(), "e4all", "e4all", Config.class);

    @Comment("Allows use of certain dedicated server commands such as /ban and /whitelist")
    public final TrackedValue<Boolean> restoreDedicatedCommands = this.value(true);
    @Comment("Whether to use whitelists on LAN worlds")
    public final TrackedValue<Boolean> useWhiteList = this.value(false);

    @Comment("Whether to enable sharing LAN worlds with e4all")
    public final TrackedValue<Boolean> hostEnabled = this.value(true);
    @Comment("Keep the world ticking while e4all is hosting it. Vanilla pauses a singleplayer world on ESC and on window focus loss, and a paused world freezes every connected guest until they are dropped. Dedicated servers never pause.")
    public final TrackedValue<Boolean> preventPauseWhileHosting = this.value(true);
    @Comment("Whether to enable Dialtone peer-to-peer connections as the host")
    public final TrackedValue<Boolean> dialtoneHostEnabled = this.value(true);
    @Comment("Whether to enable Dialtone peer-to-peer connections as the player")
    public final TrackedValue<Boolean> dialtonePlayerEnabled = this.value(true);
    @Comment("Optional Mainline DHT lookup for short codes. OFF by default because enabling it publishes your host IP address.")
    public final TrackedValue<Boolean> dhtLookupEnabled = this.value(false);
    @Comment("Optional independent Invite Code Worker URL (e.g. https://e4all-invite.<subdomain>.workers.dev). Leave empty for offline/long-code-only mode. Never relays game data.")
    public final TrackedValue<String> inviteCodeServiceUrl = this.value(DEFAULT_INVITE_CODE_SERVICE_URL);
    @Comment("Optional independent P2P Signaling Worker URL (e.g. https://e4all-signaling.<subdomain>.workers.dev). Leave empty to disable signaling. Never relays game data.")
    public final TrackedValue<String> signalingServiceUrl = this.value(DEFAULT_SIGNALING_SERVICE_URL);
    @Comment("Default TTL (in seconds) for newly created Short Invite Codes on the Invite-Code Worker (60-86400).")
    public final TrackedValue<Integer> inviteCodeTtlSeconds = this.value(3600);
    @Comment("HTTP timeout (in milliseconds) for optional Invite-Code and P2P-Signaling backend requests.")
    public final TrackedValue<Integer> backendRequestTimeoutMs = this.value(5000);
    @Comment("Maximum retry attempts for transient backend errors (5xx / network timeout). Never retries 4xx.")
    public final TrackedValue<Integer> backendMaxRetries = this.value(2);
    @Comment("Enable verbose debug logging for P2P candidate discovery and optional backend requests (never logs tokens/secrets).")
    public final TrackedValue<Boolean> debugLogging = this.value(false);
    @Comment("Comma-separated STUN server URIs for public IP/port discovery only (UDP STUN, never Cloudflare Workers, never relay).")
    public final TrackedValue<String> stunServers = this.value("stun:stun.l.google.com:19302,stun:stun.cloudflare.com:3478");
    @Comment("Attempt UPnP IGD UDP port mapping when hosting (requires router support).")
    public final TrackedValue<Boolean> enableUpnp = this.value(true);
    @Comment("Attempt NAT-PMP UDP port mapping when hosting (requires router support).")
    public final TrackedValue<Boolean> enableNatPmp = this.value(true);
    @Comment("Attempt PCP UDP port mapping when hosting (requires router support).")
    public final TrackedValue<Boolean> enablePcp = this.value(true);
    @Comment("Direct P2P connection timeout per attempt in milliseconds (no relay fallback). One automatic signaling-assisted attempt shares twice this budget; manual retry gets a fresh budget.")
    public final TrackedValue<Integer> directConnectTimeoutMs = this.value(15000);
    @Comment("Experimental delay (in milliseconds) before signaling preparation starts in parallel with a still-running direct connection. The direct attempt is never cancelled when this elapses.")
    public final TrackedValue<Integer> directFirstSignalingThresholdMs = this.value(2000);
    @Comment("How long (in ms) a guest login may wait for a starting world to finish its first tick before being rejected. Heavy modpacks can stall a full server tick for several seconds; waiting avoids kicking everyone who joins in that window. Set to 0 to reject immediately instead of waiting.")
    public final TrackedValue<Integer> loginReadyTimeoutMs = this.value(15000);

    @Comment("Whether to enable offline mode (disables Microsoft authentication for ALL LAN connections, including both tunneled and direct). Toggle via the 'Online Mode' button on the Open to LAN screen.")
    public final TrackedValue<Boolean> offlineMode = this.value(false);
    @Comment("When Offline Mode is enabled, resolve real Mojang UUIDs for joining players instead of offline v3 UUIDs (falls back to offline UUIDs for unregistered names or network errors).")
    public final TrackedValue<Boolean> uuidFixer = this.value(false);
    @Comment("Whether the offline mode warning has already been shown to the user")
    public final TrackedValue<Boolean> offlineWarningShown = this.value(false);

    @Comment("Whether the welcome message has already been shown to the user")
    public final TrackedValue<Boolean> welcomeShown = this.value(false);

    @Comment("Whether to hide the domain in the chat message (click to copy still works)")
    public final TrackedValue<Boolean> hideDomainInChat = this.value(false);

    @Comment("Master switch for SVC P2P voice support. When disabled, voice will not be negotiated.")
    public final TrackedValue<Boolean> voiceP2PEnabled = this.value(true);
}
