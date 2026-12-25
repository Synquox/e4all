/**
 * MIT License
 *
 * Copyright (c) 2024 Skye
 *
 * Permission is hereby granted, free of charge, to any person obtaining a copy
 * of this software and associated documentation files (the "Software"), to deal
 * in the Software without restriction, including without limitation the rights
 * to use, copy, modify, merge, publish, distribute, sublicense, and/or sell
 * copies of the Software, and to permit persons to whom the Software is
 * furnished to do so, subject to the following conditions:
 *
 * The above copyright notice and this permission notice shall be included in all
 * copies or substantial portions of the Software.
 *
 * THE SOFTWARE IS PROVIDED "AS IS", WITHOUT WARRANTY OF ANY KIND, EXPRESS OR
 * IMPLIED, INCLUDING BUT NOT LIMITED TO THE WARRANTIES OF MERCHANTABILITY,
 * FITNESS FOR A PARTICULAR PURPOSE AND NONINFRINGEMENT. IN NO EVENT SHALL THE
 * AUTHORS OR COPYRIGHT HOLDERS BE LIABLE FOR ANY CLAIM, DAMAGES OR OTHER
 * LIABILITY, WHETHER IN AN ACTION OF CONTRACT, TORT OR OTHERWISE, ARISING FROM,
 * OUT OF OR IN CONNECTION WITH THE SOFTWARE OR THE USE OR OTHER DEALINGS IN THE
 * SOFTWARE.
 */

package link.e4mc;

import folk.sisby.kaleido.api.ReflectiveConfig;
import folk.sisby.kaleido.lib.quiltconfig.api.annotations.Comment;
import folk.sisby.kaleido.lib.quiltconfig.api.values.TrackedValue;
import link.e4mc.platform.Services;

public class Config extends ReflectiveConfig {
    public static final String DEFAULT_INVITE_CODE_SERVICE_URL = link.e4all.p2p.LegacyP2PConfig.DEFAULT_INVITE_CODE_SERVICE_URL;
    public static final String DEFAULT_SIGNALING_SERVICE_URL = link.e4all.p2p.LegacyP2PConfig.DEFAULT_SIGNALING_SERVICE_URL;
    public static final Config INSTANCE = Config.createToml(Services.AGNOS.configDir(), "e4all-legacy", "e4all-legacy", Config.class);

    @Comment("Whether to hide the public address in chat. Click the hidden address to reveal it in the chat input so it can be copied.")
    public final TrackedValue<Boolean> hideDomainInChat = this.value(false);

    @Comment("Whether to use the broker to get the best relay based on location or use a hard-coded relay.")
    public final TrackedValue<Boolean> useBroker = this.value(false);
    public final TrackedValue<String> brokerUrl = this.value("");

    public final TrackedValue<String> relayHost = this.value("");
    public final TrackedValue<Integer> relayPort = this.value(25575);

    @Comment("Whether to enable sharing LAN worlds with e4all")
    public final TrackedValue<Boolean> hostEnabled = this.value(true);
    @Comment("Whether to enable Dialtone peer-to-peer connections as the host")
    public final TrackedValue<Boolean> dialtoneHostEnabled = this.value(true);
    @Comment("Whether to enable Dialtone peer-to-peer connections as the player")
    public final TrackedValue<Boolean> dialtonePlayerEnabled = this.value(true);
    @Comment("Disabled: direct P2P only, no relay maps")
    public final TrackedValue<String> dialtoneRelayMap = this.value("");
    @Comment("URL of the invite code service for resolving e4all short codes")
    public final TrackedValue<String> inviteCodeServiceUrl = this.value(DEFAULT_INVITE_CODE_SERVICE_URL);
    @Comment("URL of the P2P signaling service for coordinated hole punching (WebSocket host + HTTP guest)")
    public final TrackedValue<String> signalingServiceUrl = this.value(DEFAULT_SIGNALING_SERVICE_URL);
    @Comment("Delay (in ms) before starting signaling preparation in parallel while a direct attempt continues")
    public final TrackedValue<Integer> directFirstSignalingThresholdMs = this.value(link.e4all.p2p.LegacyP2PConfig.DEFAULT_SIGNALING_THRESHOLD_MS);
    @Comment("Comma-separated STUN servers used for direct hole punching")
    public final TrackedValue<String> stunServers = this.value(link.e4all.p2p.LegacyP2PConfig.DEFAULT_STUN_SERVERS);

    public link.e4all.p2p.LegacyP2PConfig toP2PConfig() {
        return new link.e4all.p2p.LegacyP2PConfig(
                inviteCodeServiceUrl.value(),
                signalingServiceUrl.value(),
                relayConnectTimeoutMs.value(),
                directFirstSignalingThresholdMs.value(),
                stunServers.value(),
                useInsecureTLS.value()
        );
    }
    @Comment("Whether to hide direct IP addresses from the relay")
    public final TrackedValue<Boolean> dialtoneSanitizeTicket = this.value(true);
    @Comment("Whether to enable peer-to-peer Simple Voice Chat bridging when both players use e4all")
    public final TrackedValue<Boolean> voiceP2PEnabled = this.value(true);
    @Comment("Keepalive probe interval in seconds to keep the relay session alive")
    public final TrackedValue<Integer> keepaliveIntervalSeconds = this.value(15);
    @Comment("How long (in ms) the connection to the relay may take before failing.")
    public final TrackedValue<Integer> relayConnectTimeoutMs = this.value(15000);

    public enum Backend {
        QUICLIME,
        CLOUDFLARED
    }

    @Comment("The backend service to use for hosting your LAN server.\n" +
            "Note: CLOUDFLARED requires connecting players to also have this mod installed.\n" +
            "Valid options: QUICLIME, CLOUDFLARED")
    public final TrackedValue<Backend> backend = this.value(Backend.QUICLIME);

    @Comment("Disables TLS certificate validation for relay connections.\n"
            + "Use this only as a last resort if you're experiencing SSL certificate errors.\n"
            + "This is insecure and not recommended.\n"
            + "Instead, it is strongly recommended to install the Azul Zulu 8 JDK, which avoids these issues.\n"
            + "For a proper fix, including how to import the certificate manually, see:\n"
            + "https://github.com/xhyrom/e4all-legacy/issues/2#issuecomment-3102506009")
    public final TrackedValue<Boolean> useInsecureTLS = this.value(false);

    @Comment("Allows use of certain dedicated server commands such as /ban and /whitelist")
    public final TrackedValue<Boolean> restoreDedicatedCommands = this.value(true);
    @Comment("Allow offline profiles to join the hosted LAN world. Toggle with /e4all offline (/e4mc offline also works).")
    public final TrackedValue<Boolean> offlineMode = this.value(false);
    @Comment("When offlineMode is enabled, resolve real Mojang UUIDs for joining players instead of offline v3 UUIDs (falls back to offline UUIDs if unregistered or unreachable).")
    public final TrackedValue<Boolean> uuidFixer = this.value(false);
    @Comment("Whether to use whitelists on LAN worlds")
    public final TrackedValue<Boolean> useWhiteList = this.value(false);

    public static void cycleOnlineModeState() {
        boolean offline = INSTANCE.offlineMode.value();
        boolean uuidFix = INSTANCE.uuidFixer.value();
        if (!offline) {
            INSTANCE.offlineMode.setValue(true);
            INSTANCE.uuidFixer.setValue(false);
        } else if (!uuidFix) {
            INSTANCE.offlineMode.setValue(true);
            INSTANCE.uuidFixer.setValue(true);
        } else {
            INSTANCE.offlineMode.setValue(false);
            INSTANCE.uuidFixer.setValue(false);
        }
    }

    public static String onlineModeButtonLabel() {
        if (!INSTANCE.offlineMode.value()) {
            return "Online Mode: ON";
        }
        return INSTANCE.uuidFixer.value() ? "Online Mode: OFF + UUID Fix" : "Online Mode: OFF";
    }
}
