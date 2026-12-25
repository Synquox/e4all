# Privacy policy

Last updated: December 25, 2026

This covers the e4all Minecraft mod and `e4all-natives`, the bundled native library that handles direct peer-to-peer connections via `iroh`.

e4all does not collect telemetry, analytics, crash reports, or advertising data. Modern builds (3.0.0+) send Minecraft gameplay traffic and optional Simple Voice Chat audio directly between the host and joining players, without routing it through developer-run relay servers. Native libraries are bundled inside the mod jar, checked against a SHA-256 manifest, and extracted locally instead of being downloaded at runtime.

## What gets shared when you host or join

To connect players directly, the mod and native library have to exchange IP addresses (LAN, IPv6, and/or public IPv4), UDP ports, and connection tickets or candidates. Those details are shared with the peers you connect to, or packed into a long connection code (`v1_...`) that you choose to give out.

To figure out your public address behind NAT, e4all sends standard STUN binding requests. By default it uses Google (`stun.l.google.com:19302`) and Cloudflare (`stun.cloudflare.com:3478`), which see your public IP and source port under their own privacy policies. You can change or clear `stunServers` in the config if you prefer.

If port mapping is enabled, e4all also talks to your router using UPnP, NAT-PMP, or PCP to open a temporary UDP port. That traffic stays on your local network.

## Backend workers

e4all talks to two Cloudflare Workers. Game traffic never goes through them.

The signaling worker (`https://e4all-signaling-v2.e4all.workers.dev`) is always used when hosting (unless you clear `signalingServiceUrl` in the config). It handles temporary session IDs, peer IDs, and connection candidates over WebSocket or HTTP while peers are setting up a direct connection.

The invite code worker (`https://e4all-invite-code-worker.e4all.workers.dev`) is optional and only used if you create or resolve short invite codes (`XXXX-XXXX`). It temporarily stores the invite code, connection code or candidates, optional server metadata (MOTD, protocol version, and whether a password is set), a delete token, and an expiry time (up to 30 days for saved codes).

Requests to both workers run on Cloudflare's infrastructure under Cloudflare's privacy policy.

## Optional UUID fixer

In offline mode, if the UUID fixer is turned on, e4all queries Mojang's official API to look up real UUIDs for player usernames and caches the results locally for a while.

## Local files

Everything e4all stores locally lives in your Minecraft instance config folder:

- mod configuration
- extracted native binaries under `config/e4all/natives/<version>/<platform>/`
- optional saved invite codes, host settings (like MOTD or password profiles), and the UUID cache

You can delete any of that at any time by removing `config/e4all` and the mod config files.

## Third-party policies

- Cloudflare (workers and default STUN): https://www.cloudflare.com/privacypolicy/
- Google (default STUN): https://policies.google.com/privacy
- Microsoft / Mojang (optional UUID lookups): https://privacy.microsoft.com/

## Code signing

Windows DLLs in `e4all-natives` are built from public source code on GitHub Actions and may be Authenticode-signed (for example through SignPath Foundation) so Windows Smart App Control can verify who built them.

## Turning things off

In the e4all config you can:

- disable hosting with `hostEnabled` or `dialtoneHostEnabled`
- clear `inviteCodeServiceUrl` and `signalingServiceUrl` to stop talking to the Cloudflare Workers
- clear `stunServers` to disable STUN requests
- turn off `enablePcp`, `enableNatPmp`, and `enableUpnp` to skip local router port mapping
- turn off `uuidFixer` to stop Mojang UUID lookups in offline mode

## Contact and updates

Updates to this policy are posted in the repositories. If you have questions or spot something wrong, open an issue on GitHub:

- https://github.com/Synquox/e4all
- https://github.com/Synquox/e4all-natives
