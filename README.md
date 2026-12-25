<div align="center">
  <h1>e4all</h1>
  <p><b>The e4mc fork that lets anyone join your LAN world from anywhere, even with offline accounts. Supports Simple Voice Chat, Android, and more!</b></p>

  <p align="center">
    <a href="https://modrinth.com/mod/e4all">
      <img src="https://img.shields.io/badge/Modrinth-Download-00AD5C?style=for-the-badge&logo=modrinth&logoColor=white" alt="Modrinth Download" />
    </a>
    <a href="https://www.curseforge.com/minecraft/mc-mods/e4all">
      <img src="https://img.shields.io/badge/CurseForge-Download-F16436?style=for-the-badge&logo=curseforge&logoColor=white" alt="CurseForge" />
    </a>
    <a href="https://github.com/Synquox/e4all">
      <img src="https://img.shields.io/badge/GitHub-Repository-181717?style=for-the-badge&logo=github&logoColor=white" alt="GitHub" />
    </a>
    <a href="https://discord.gg/mUYW9Rw2ae">
      <img src="https://img.shields.io/badge/Discord-Join%20Server-5865F2?style=for-the-badge&logo=discord&logoColor=white" alt="Discord Support" />
    </a>
  </p>
</div>

---

### What is e4all?
e4all is a Minecraft mod that lets you open your singleplayer LAN world to friends over the internet. No port forwarding, no router setup, and no third-party VPN apps like Hamachi or Radmin required.

It is a fork of **e4mc** with fixes and extra features: **offline account support** (Online Mode toggle), **e4all Server Settings** (optional password protection, saved short invite codes up to 30 days, and MOTD), **Simple Voice Chat (SVC)**, **Android** support, **ARM64 desktop** support, and **Krypton** compatibility (tho Krypton being installed with e4all is useless). Also, please don't misunderstand, **this mod works on Windows, Linux and Mac, it just also supports Android!**

---

### Quick Tutorial

#### As the Host:
1. Put `e4all` in your `mods` folder and launch Minecraft.
2. Load your singleplayer world.
3. Hit Esc and click Open to LAN.
4. Configure your game mode and cheats as usual.
5. If you or your friends use offline accounts, click the **Online Mode** button to switch to **False (Offline)**, or **False + UUID Fix** to resolve real Mojang UUIDs so premium players keep their inventories and progress (falls back to offline UUIDs if not found). You can also toggle it in-game via `/e4all uuidfixer` (`on` / `off` / `status` / `clear`).
6. Optionally open **e4all Server Settings** to set a password, save your short invite code (up to 30 days), or set a MOTD (icons aren't supported).
7. Click Start LAN World.
8. Copy the **Long Connection Code** (`v1_...`, works offline) or **Short Invite Code** (`XXXX-XXXX`, if configured) from chat.
9. Send the code to your friends!

#### As the Joining Friend:
1. Open Minecraft and go to Multiplayer -> **e4all Join**.
2. Paste the code and click **Join Direct P2P**.
3. Everything goes directly between host and guest (no relays).

#### Using Simple Voice Chat (SVC):
- Both the host and joining player need e4all and Simple Voice Chat installed.

---

### ALL Differences Between e4mc and e4all

| Feature | e4mc | e4all | Details |
| :--- | :---: | :---: | :--- |
| **Offline Mode** | ❌ | ✅ | e4all adds an **Online Mode** toggle right in the Open to LAN menu so offline accounts can join. |
| **UUID Fixer** | ❌ | ✅ | In **False + UUID Fix** mode, resolves real Mojang UUIDs for joining players so premium accounts keep their inventories, advancements, and stats (falls back to offline UUIDs). |
| **e4all Server Settings** | ❌ | ✅ | Optional password protection, saved short invite codes (up to 30 days), and MOTD settings (icons aren't supported). |
| **Simple Voice Chat (SVC)** | ❌ | ✅ | Voice chat works over P2P. |
| **Android** | ❌ | ✅ | Works on Android Java launchers like PojavLauncher. |
| **ARM64 Desktop** | ❌ | ✅ | ARM64 (like Snapdragon) support on Windows, Linux and macOS. |
| **Forge 1.18-26.4.1** | ❌ | ✅ | e4all supports Forge from 1.18.x up to 26.4.1; e4mc only supports Forge through 1.20.4. |
| **Legacy Versions** | ❌ | ✅ | Java 8 builds for 1.7.10, 1.8.9, 1.12.2 and 1.16.5. Online Mode, P2P and Simple Voice Chat all work. |
| **Krypton Compatibility** | ❌ | ✅ | Krypton works if used with e4all, this was just an incompatibility before. |
| **Relays** | ✅ | ❌ | e4all sadly doesn't have relay servers, that means host and players have to have e4all installed, not only the host. It isn't that deep tho |


---

### Supported Versions & Mod Loaders

| Loader | Supported Minecraft Versions | Status |
| :--- | :--- | :---: |
| **Fabric** | 1.18.x - 26.4.1 | Supported |
| **NeoForge** | 1.18.x - 26.4.1 | Supported (26.4 needs NeoForge 26.4.0.0-beta+, 26.4.1 needs NeoForge 26.4.1.0-beta+) |
| **Forge** | 1.18.x - 26.4.1 | Supported (26.4 needs Forge 67.0.0+, 26.4.1 needs Forge 68.0.0+) |
| **Legacy Forge / Legacy Fabric / Ornithe** | 1.7.10, 1.8.9 and 1.12.2 | Supported |
| **Legacy Forge / Fabric / Quilt** | 1.16.5 | Supported |

---

#### Why doesn't e4all work for me?

e4all doesn't work for everyone. You may run into connection issues when using school Wi-Fi, restrictive networks, or mobile hotspots (although it can work on some hotspots). This is often caused by CGNAT (Carrier-Grade NAT), which can prevent two players from establishing a direct connection. These issues can be especially common for users in Russia and Israel.

Unlike e4all, e4mc uses its own servers to help establish connections, which avoids many of these problems. Unfortunately, running and maintaining servers costs money, and e4all is just a hobby project. My goal is to improve on e4mc while keeping e4all serverless, so I can't provide the same workaround. e4mc can also have regional limitations, particularly in Russia.

Sometimes, switching who hosts the world can help. If the connection doesn't work when one player hosts, try having the other player host instead. Different networks handle peer-to-peer connections differently.

One more thing: e4all may run into issues if one player uses IPv4 and the other uses IPv6. However, there are exceptions. Some network setups support both IPv4 and IPv6 (Dual Stack), or use other compatibility mechanisms that may allow the connection to work anyway. So even if you think your network might have this issue, it's always worth giving e4all a try!

Note that e4all had to undergo massive changes in 3.0.0 so it's currently in beta, because of that it could be that it's actually a bug. That's why you can always try and get support in my Discord server!

---

### Contributing
Please contribute

---

### Video Showcase
Check out the e4all showcase: https://www.youtube.com/watch?v=El76Tv5-z1I

---

## Building

Gradle is used to build e4all.

### System requirements

- Java JDK 17 minimum (JDK 21 recommended for building)
- Git

### Compiling from source

```
git clone https://github.com/Synquox/e4all
cd e4all/
./gradlew build
```

On Windows use `gradlew.bat build`. Since e4all is a multi-loader project, you'll find the compiled jars in each loader's own build folder, for example `fabric/build/libs`, `forge/build/libs`, and `neoforge/build/libs`.

### Legacy builds (1.7.10, 1.8.9, 1.12.2, 1.16.5)

These need Java 8:

1. Install JDK 8.
2. `cd` into the version folder, e.g. `legacy/mc1.12`.
3. Run `./gradlew build` (or `gradlew.bat build` on Windows).

Output jars are in `legacy/<version>/<loader>/build/libs/`.

## License

e4all is licensed under the GNU Lesser General Public License v3.0 or later (`LGPL-3.0-or-later`). See `LICENSE` for more info.

### Credits & Links

* Forked from the original [e4mc](https://modrinth.com/mod/e4mc) by vgskye.
* Legacy versions are based on [e4mc-retro](https://modrinth.com/mod/e4mc-retro).
* **Discord Community & Support:** [https://discord.gg/mUYW9Rw2ae](https://discord.gg/mUYW9Rw2ae)
* **GitHub Repository:** [https://github.com/Synquox/e4all](https://github.com/Synquox/e4all)
* **Modrinth Page:** [https://modrinth.com/mod/e4all](https://modrinth.com/mod/e4all)
* **CurseForge:** [https://www.curseforge.com/minecraft/mc-mods/e4all](https://www.curseforge.com/minecraft/mc-mods/e4all)
