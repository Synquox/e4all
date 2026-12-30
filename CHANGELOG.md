# Changelog


## 3.0.0-beta.3

* Fixed a startup crash on Forge 1.20.1 (and other Mixin 0.8.5 setups) where `ConnectionMixin` failed to apply because of a `char[].clone()` call. Moved that connect helper out of the mixin so it loads cleanly again.


## 3.0.0

* Switched to direct-only P2P (no more relays, brokers, or relay fallback). Both host and guests need e4all installed now.
* Added optional Cloudflare Workers for short invite codes and signaling (`services/`). Game traffic never goes through them.
* Added Long Connection Codes (`v1_...`) with direct IPv4/IPv6/LAN candidates that work offline without any backend. Chat now shows `v1... (click to copy)` instead of flooding the chat box.
* Added the e4all Join screen in Multiplayer with Short Invite Code (`XXXX-XXXX`) and Long Connection Code (`v1_...`) inputs + paste buttons.
* Added STUN discovery, UPnP/NAT-PMP/PCP port mapping, and coordinated UDP hole punching (also for Simple Voice Chat).
* Natives are now bundled directly in the jar instead of downloaded at runtime (with SHA-256 verification and glibc/musl/bionic checks). Android ARM64 now has bundled iroh natives for direct P2P.
* Removed the external `iroh-java` dependency and vendored the bindings.
* Added Minecraft 26.4.1 support for Fabric, NeoForge, and Forge, plus Forge 26.4 support.
* Added Minecraft 1.7.10 legacy support (Forge, Legacy Fabric, Ornithe) with Online Mode, UUID Fixer, P2P, SVC, and commands.
* Dropped the `legacy-fabric-api` requirement on legacy 1.8.9/1.12.2 Fabric and removed `cloudflared` from 1.12.2.
* Reworked `/e4all doctor` to drop relay/broker checks and show bundled native and direct-network info instead.
* Replaced the old relay/broker config options with backend, STUN, UPnP/NAT-PMP/PCP, DHT (off by default), and direct timeout options.
* Added Italian (`it_it`) and Venetian (`vec_it`) translations (thanks @ToastedPotat) and updated English/German text.
* Added the e4all server settings: optional password protection, saved short invite codes (up to 30days saved) and MOTD settings. Icons aren't supported yet or will not get added altogether.
* Reworked guest joins to **Direct First with automatic signaling coordination**: guests attempt a direct connection immediately and only start signaling preparation asynchronously after a definite retryable direct failure or after the provisional `directFirstSignalingThresholdMs` (default `2000` ms) while keeping the running direct attempt alive. No new mandatory settings are required.
* Shared per-attempt join budget (`directConnectTimeoutMs * 2`) with at most one automatic signaling-assisted additional run; manual retries get a fresh budget. Password/auth, invalid/expired code, deliberate refusal, incompatibility, and cancellation failures never trigger automatic signaling fallback.
* Switched host signaling to a long-lived WebSocket (`/api/v1/sessions/{id}/ws?role=host&peerId=...`) with bounded exponential reconnects and incompatible-worker detection instead of HTTP polling. Legacy HTTP signaling endpoints and invite-code behavior remain preserved for released clients, and Long Connection Codes (`v1_...`) continue working without either worker.
* Forwarded `ConnectScreen` cancellation (`channelFuture.cancel` / `connect.aborted`) to the join orchestrator and isolated per-ticket password storage in `PendingPasswordAuth`.


## 2.6.1-beta

* Added Minecraft 26.4 ("Deep Freeze") support for Fabric and NeoForge.
* Fabric 26.4 support uses the modern build (no Fabric API required); NeoForge 26.4 support requires NeoForge 26.4.0.0-beta or newer.
* Forge stays on 1.18.x - 26.3 for now, since MinecraftForge has not published a 26.4 build yet.
* Updated the supported-versions table in the README.
* Fixed a Simple Voice Chat bug.


## 2.6.0

* Added UUID Fixer to resolve real Mojang UUIDs for offline-mode players (with async lookups, persistent TTL caching, and offline-UUID fallback across modern and legacy builds).
* Fixed a glitch that prevented joining public multiplayer servers unrelated to e4all.


## 2.5.5

* Updated the Discord invite link in `fabric.mod.json`.
* Fixed relay map fallback caching so failed fetches aren't stuck cached for 10 min.
* Fixed some `DialtoneChannel` read/write queue issues and added limits/cleanup to `NetDns` lookups.
* Voice chat P2P fixes (async Dialtone/RTT, buffer/queue handling, cleanup on player leave). Added `/e4all voice retry [player]`.
* Added `/e4all status`. `/e4all conninfo <player>` now works on 1.18-1.20.1. Added tooltip for Online Mode button (1.19.3+) and a whitelist hint when hosting offline.
* Fixed missing translation keys, updated English/German translations.
* `/e4all doctor` and native host checks run in parallel now, also cached native hash/config files.
* Split `VoiceControlPayload` into smaller classes, cached reflection lookups for screens.
* ARM64 support for Windows, Linux and macOS desktops.
* Android just uses the regular jar now, it downloads natives on first launch (no more separate -android file).
* `/e4all doctor` now shows native download info.
* Forge builds for 1.18 through 26.3 (legacy jar for 1.18-1.20.4, modern jar for 1.20.5+).
* 26.4-pre-1, 26.4-pre-2, 26.4-pre-3, and 26.4-rc-1 (Fabric) support (including the 26.4-pre-1 login encryption changes).
* Removed the required Fabric API dependency on Fabric (command registration now works directly via mixin without Fabric API).
* Fixed the "Online Mode" button appearing in the wrong place on some versions.
* Fixed "Invalid Session" for offline players joining LAN worlds.
* Legacy builds (1.8.9, 1.12.2 and 1.16.5) are out of beta now.
* Added Simple Voice Chat support to legacy builds (alongside P2P and Offline Mode). Both players still need e4all and SVC installed.
* Fixed guests bypassing the whitelist/ban list when the host was the only one in the world.

## 2.5.0

* Java 8 legacy builds for 1.8.9, 1.12.2 and 1.16.5 (Forge, Fabric, Legacy Fabric, Ornithe, Quilt). Were in beta at the time, now full releases with SVC.
* GitHub issue templates for bug reports, feature requests and translations.

## 2.3.0

* Ported Forge to Minecraft 1.20.6 - 26.3.
* The Forge version of 2.3.0 for 1.18-1.20.4 will come out late.
* Added 26.4 snapshot support up to snapshot 5 (Fabric & NeoForge).
* Added a new chat box when hosting a world.
* Fixed NoChatReports crash on newer Minecraft versions (1.21+).
* Fixed random disconnects and timeout issues on Dialtone (P2P).
* Other minor fixes and cleanups.

## 2.2.0

* Synced upstream changes from e4mc 6.2.1 through 6.2.3.
* Added `/e4all conninfo <player>` command (or `/e4mc conninfo`) to check connection details and see if someone is on direct P2P or relay (1.20.2+).
* Updated dependencies (iroh-java 0.1.2, mixinextras-forge 0.5.4).
* Added 26.4 snapshot 2 support (Fabric).
* Fixed Krypton compatibility and world joining issues. (krypton is useless alongside e4all but there's still people installing krypton and e4all)
* Fixed crash on Minecraft versions 1.19-1.19.2 caused by the NoChatReports integration.
* Reverted some earlier connection changes that weren't in e4mc.
* Removed Mod Menu config screen and internal cleanups.
* Other minor fixes.

## 2.1.1

- Added 26.3 support.
- Fixed guests getting kicked a few seconds after joining on 1.18-1.20.1.
- Fixed voice chat on 1.18-1.20.1 and missing chat names on 1.20.1.
- Fixed hosting crashes on 1.18-1.20.4 and Android.
- Direct connections now fall back to the relay if they fail.
- Fixed "Timed out" issue only happening on 1.21.1
## 2.1.0

### Bug Fixes
* Some bug fixes, like fixing Sable compatibility with e4all's SVC feature, fixing relay problems and other problems some individuals had. Though one person experiences a bug where they couldn't break any blocks, which I confirmed but I could genuinly not find out the reason, I also coudln't recreate this bug with another person, it was a bug only he had, this still isn't fixed. Another bug fixed is: I fixed the NCR implementation in this mod.

### P2P SVC
* Voice chat (SVC) now runs ONLY over direct player-to-player connections, this is because I don't want to put extra weight on e4mc's relay that I use. If somebody doesn't support P2P then they can't use SVC.

### Android
* Relay hosting works on Android
* The "-android" jar variant bundles the aarch64 natives; the plain release jar stays slim.

### Krypton
* If e4all is installed alongside Krypton it shouldn't be a problem anymore :) (though I don't recommend using Krypton alongside e4all as it's useless)

## 2.0.0-beta.3
### New Features & Compatibility
* Ported `e4all` to support Minecraft `26.3-snapshot-9` for Fabric and NeoForge.
* Fixed really bad bugs.

## 2.0.0-beta.2 (upstream port: e4mc 6.2.1)

### Upstream Port
 * Ported changes from upstream e4mc 6.1.1 through 6.2.1
 * Updated Gradle (8.14.4 → 9.6.1), Shadow plugin (8.3.6 → 9.6.1), and mod-publish-plugin (1.1.0 → 2.1.1)
 * Fixed Dialtone connection issues in Minecraft 1.19 by removing stale address caching (upstream 6.2.1 fix)
 * Also fixed some bugs in the mod

### 2.0.0-beta

### Fixes
 * SVC (Simple Voice Chat): Ongoing bug fixes (WIP).
 * Xaero's Mods: Fixed compatibility issues with Xaero's Minimap and WorldMap (WIP).

### 2.0.0-alpha
* Voice chat integration

### 1.6.4
* **Fixes:**
  * Improved offline mode compatibility by injecting into server authentication checks and adding missing yarn mapping redirects.

### 1.6.3
* **Fixes:**
  * Fixed "Invalid Session" connection issues for offline players joining LAN worlds.
* **Removals:**
  * Removed Simple Voice Chat (SVC) integration temporarily to resolve connection bugs.

### 1.6.2
* **Fixes:**
  * Fixed connection errors, invalid sessions, and voice chat bridge crashes.
  * Gated secure profile disabling and chat signature changes under offline mode.
* **Translations:**
  * Integrated new community translations from upstream e4mc pull requests:
    * @nunoguevara - Indonesian translation (new) [e4mc PR #293]
    * @NuruddinPlays - Updated Malay & Malay (Jawi) translations [e4mc PR #292]
    * @zelear - Added missing German & Russian translation keys [e4mc PR #280]


### 1.6.0
* https://github.com/Synquox/e4all/pull/7 Pull request from khoingt helped making this fix.
* Fixed offline mode connection issues on Dialtone.
* Voice Chat sadly doesn't work :( 
* Fixed errors not showing up when using commands.
* Fixed some crashes with other mods.
* Integrated community translations from the original e4mc repository. Huge thanks to the translators:
  * @zelear (Bashkir, German, Russian, Tatar)
  * @emi0x0 (Dutch)
  * @Fjuro & @Luky12568 (Czech)
  * @Axillux (Kazakh, Russian, Vietnamese)
  * @KiwiCabreaoo (Andalusian Spanish)
  * @kluas005 (Portuguese Brazil)
  * @Lucanoria (German)
  * @NuruddinPlays (Malay)
  * @Biquaternions (Spanish)
  * @Tarteroycc (Ukrainian)
  * @vazanoir (French)
  *(Note: English is 100% finished. Other languages are only ~30% finished as they lack translations for the newer e4all Offline Mode features).*

### 1.5.6
* Fixed voice chat. correction: doesn't work :(
* Fixed an issue that made 26.1.x for Fabric not work.

### 1.5.2
* **Major Netty & Voice Chat Overhaul:**
  * Fixed TCP timeout issues and Ghost Servers on Minecraft 26.1.x (Netty 4.2) by rewriting the `VoiceChatBridgeInitializer` to comply with Netty 4.2's `@Sharable` limitations.
  * Fixed Simple Voice Chat bridge for proxy connections! You can now use voice chat over the public proxy IP, not just peer-to-peer (Dialtone) connections.
  * Fixed a pipeline race condition that caused Voice Chat data to be silently dropped on all versions.
* **Offline Mode & UI Improvements (from 1.4.0/1.5.0):**
  * Added an "Online Mode" toggle button directly to the "Open to LAN" screen for Forge, Fabric, and NeoForge (Minecraft 1.20.1+). This already existed but glitched...
  * Built-in No-Chat-Reports: Player signatures are automatically stripped when Offline Mode is active, preventing annoying chat warnings. Secure profiles are automatically disabled.
  * Added red warning messages in chat when starting a LAN server with Offline Mode enabled.
* **Compatibility & Stability (from 1.4.0/1.5.1):**
  * Fixed some things.

### 1.3.0
* Added Simple Voice Chat support! Voice chat now works fine over e4all tunneled connections.
* Fixed memory leaks related to voice chat packet handling.
* Fixed accidental disconnections when a Dialtone connection failed.
* Fixed wrong icon paths in Forge and NeoForge mod files.
* Updated the repository links in the Fabric mod files.

### 1.2.0
* Fixed a DecoderException ("incorrect header check") on Dialtone connections by skipping unnecessary Minecraft packet compression.
* Better UI compatibility across versions by using reflection for the "Open to LAN" screen changes.
* Made sure networking tunnels clean up their resources properly.
* Prepped everything for wider release under the new e4all brand.

## 6.1.0

- Support for 26.1 added. Note that Fabric requires the use of a separate modern jar for 26.1!

## 6.0.6

- Slightly improved mod compatibility. Should now work with the next version of ViaFabricPlus.

## 6.0.5

- Fixed connecting to servers not working on Forge due to a Loom bug.
- Fixed Dialtone connections not working on Forge due to a Mixin limitation.

## 6.0.4

- Fixed an erroneous warning message. oops!

## 6.0.3

- Fixed a crash with certain Minecraft versions. Again.

## 6.0.2

- Fixed Dialtone being broken for 1.18-1.20.

## 6.0.1

- Fixed a crash with certain Minecraft versions.

## 6.0.0

- Changed mod ID to `e4mc` from `e4mc_minecraft`.
- Introduced Dialtone! When installed on *both sides*, e4mc will now establish a direct connection.

## 5.5.4

- Fixed a regression on 1.21.11 and above due to Minecraft using Netty 4.2.

## 5.5.3

- Mildly improved performance and footprint by reusing Minecraft's `EventLoopGroup`.
- Fixed the inability to join using certain Forge versions with the message "Disconnected".
- Fixed an issue where e4mc would keep an unjoinable ghost session running after closing the world.

## 5.5.2

- Fixed some errors by updating dependencies.

## 5.5.1

- Fixed a crash on some NeoForge versions

## 5.5.0

- Added `/e4mc doctor`, which prints e4mc-related diagnostics for troubleshooting

## 5.4.2

- Now supports 1.21.9, 1.21.10, 1.21.11

## 5.4.1

- You can no longer lock yourself out of a world by banning yourself or forgetting to whitelist yourself

## 5.4.0

- Now supports 1.21.6
- Now restores basic administration commands such as /ban and /whitelist for LAN servers.

## 5.3.1

- Now supports 1.21.5

## 5.3.0

- Added Malay and Malay (Jawi) translations (by  NuruddinPlays)
- Added Spanish translation (by Biquaternions)
- Fixed constant redownloads of natives

## 5.2.1

- Removed accidentally added debug message

## 5.2.0

- Added NeoForge support
- Added French translation (by vazanoir)
- Added Ukrainian translation (by Tarteroycc)
