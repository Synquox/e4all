# e4all for Minecraft 1.12.2

This legacy build targets **Minecraft 1.12.2 only** and provides Forge, Legacy Fabric, and Ornithe artifacts. Other 1.12.x releases are not supported by this build.

Install the jar for your loader in the Minecraft `mods` folder, then open a singleplayer world to LAN. The Online Mode button on the LAN screen controls whether joining players need authenticated accounts. Use `/e4all offline` as a chat command; `/e4mc offline` remains as a compatibility alias.

Build from this directory with `gradlew build` (Windows: `gradlew.bat build`). Loader jars are in each loader project's `build/libs` directory.

The legacy platform adapters are adapted from [xhyrom/e4mc-retro](https://github.com/xhyrom/e4mc-retro). See this directory's `LICENSE.e4mc-retro` and `LICENSE.e4mc` files for license notices.
