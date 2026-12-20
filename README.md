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

It is a fork of **e4mc** with fixes and extra features: **offline account support** (Online Mode toggle), **Simple Voice Chat (SVC)** over P2P (so it may not work for everybody, see below), **Android** support, **ARM64 desktop** support, and **Krypton** compatibility (tho Krypton being installed with e4all is useless). Also, please don't misunderstand, **this mod works on Windows, Linux and Mac, it just also supports Android!**

---

### Quick Tutorial

#### As the Host:
1. Put `e4all` in your `mods` folder and launch Minecraft.
2. Load your singleplayer world.
3. Hit Esc and click Open to LAN.
4. Configure your game mode and cheats as usual.
5. If you or your friends use offline accounts, click the **Online Mode** button to switch to **False (Offline)**, or **False + UUID Fix** to resolve real Mojang UUIDs so premium players keep their inventories and progress (falls back to offline UUIDs if not found). You can also toggle it in-game via `/e4all uuidfixer` (`on` / `off` / `status` / `clear`).
6. Click Start LAN World.
7. Copy the **Long Connection Code** (`v1_...`, works offline) or **Short Invite Code** (`XXXX-XXXX`, if configured) from chat.
8. Send the code to your friends!

#### As the Joining Friend:
1. Open Minecraft and go to Multiplayer -> **e4all Join**.
2. Paste the code and click **Join Direct P2P**.
3. Everything goes directly between host and guest over QUIC (no relays).

> Self-hosting docs for the optional workers: [CLOUDFLARE_SETUP.md](CLOUDFLARE_SETUP.md) and [SELF_HOSTING_GUIDE.md](SELF_HOSTING_GUIDE.md).

#### Using Simple Voice Chat (SVC):
- Both the host and joining player need e4all and Simple Voice Chat installed.
- Voice runs **strictly over direct player-to-player (P2P)** connections.
- **Important note on voice:** Because voice is 100% P2P, it requires both players' internet providers / routers to support direct P2P connections. If either player is behind a restrictive firewall, strict symmetric NAT/CGNAT, or university/school network, voice chat may not be able to connect.

---

### ALL Differences Between e4mc and e4all

| Feature | e4mc | e4all | Details |
| :--- | :---: | :---: | :--- |
| **Offline Mode** | ❌ | ✅ | e4all adds an **Online Mode** toggle right in the Open to LAN menu so offline accounts can join. |
| **UUID Fixer** | ❌ | ✅ | In **False + UUID Fix** mode, resolves real Mojang UUIDs for joining players so premium accounts keep their inventories, advancements, and stats (falls back to offline UUIDs). |
| **Simple Voice Chat (SVC)** | ❌ | ✅ | Voice chat works over P2P. |
| **Android** | ❌ | ✅ | Works on Android Java launchers like PojavLauncher. |
| **ARM64 Desktop** | ❌ | ✅ | ARM64 (like Snapdragon) support on Windows, Linux and macOS. |
| **Forge 1.18-26.4.1** | ❌ | ✅ | e4all supports Forge from 1.18.x up to 26.4.1; e4mc only supports Forge through 1.20.4. |
| **Legacy Versions** | ❌ | ✅ | Java 8 builds for 1.7.10, 1.8.9, 1.12.2 and 1.16.5. Online Mode, P2P and Simple Voice Chat all work. |
| **Krypton Compatibility** | ❌ | ✅ | Krypton works if used with e4all, this was just an incompatibility before. |

---

### Supported Versions & Mod Loaders

| Loader | Supported Minecraft Versions | Status |
| :--- | :--- | :---: |
| **Fabric** | 1.18.x - 26.4.1 | Supported |
| **NeoForge** | 1.18.x - 26.4.1 | Supported (26.4 needs NeoForge 26.4.0.0-beta+, 26.4.1 needs NeoForge 26.4.1.0-beta+) |
| **Forge** | 1.18.x - 26.4.1 | Supported (26.4 needs Forge 67.0.0+, 26.4.1 needs Forge 68.0.0+) |
| **Legacy Forge / Legacy Fabric / Ornithe** | 1.7.10, 1.8.9 and 1.12.2 | Supported |
| **Legacy Forge / Fabric / Quilt** | 1.16.5 | Supported |

Legacy builds have the same stuff now: Online Mode toggle, P2P and Simple Voice Chat (both players need e4all and SVC installed).

### Device Compatibility
- Works on PC and laptops just like e4mc. Android is also supported now, the mod detects your launcher and downloads the ARM64 natives on first launch. You just use the regular jar for everything, no more separate `-android` file.
- Windows, Linux and macOS support both x64 and ARM64.
- If something goes wrong with natives, run `/e4all doctor` in chat.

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

e4all is licensed under the MIT license. See `LICENSE` for more info.

### Credits & Links

* Forked from the original [e4mc](https://modrinth.com/mod/e4mc) by vgskye. I also use her relay servers.
* Legacy versions are based on [e4mc-retro](https://modrinth.com/mod/e4mc-retro).
* **Discord Community & Support:** [https://discord.gg/mUYW9Rw2ae](https://discord.gg/mUYW9Rw2ae)
* **GitHub Repository:** [https://github.com/Synquox/e4all](https://github.com/Synquox/e4all)
* **Modrinth Page:** [https://modrinth.com/mod/e4all](https://modrinth.com/mod/e4all)
* **CurseForge:** [https://www.curseforge.com/minecraft/mc-mods/e4all](https://www.curseforge.com/minecraft/mc-mods/e4all)

I don't earn money from this on Modrinth as I can't fulfill the legal requirements to earn money in Germany, so this project is just for fun.
