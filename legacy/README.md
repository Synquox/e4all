# e4all legacy builds

These isolated Gradle builds target Java 8 and use the upstream e4mc Retro platform adapters as their loader/version baseline. They are kept separate from e4all's Java 17+ builds because legacy Minecraft APIs, mappings, and Gradle plugins are incompatible with the current `common` project.

| Exact Minecraft version supported | Loader artifacts |
| --- | --- | --- |
| 1.7.10 | Forge, Legacy Fabric, Ornithe |
| 1.8.9 | Forge, Legacy Fabric, Ornithe |
| 1.12.2 | Forge, Legacy Fabric, Ornithe |
| 1.16.5| Forge, Fabric, Quilt |

Build a family from its directory with `gradlew build` (Windows: `gradlew.bat build`). For example, run `cd legacy/mc1.12` followed by `gradlew.bat build`. The jars are written to the matching loader folder under `legacy/mc1.12/<loader>/build/libs/`; for example, the Forge jar is in `legacy/mc1.12/forge/build/libs/`. The checked-in source is adapted from [xhyrom/e4mc-retro](https://github.com/xhyrom/e4mc-retro); retain its MIT and e4mc notices when redistributing.

These supported builds do not include e4all's Android natives. On the Open to LAN screen, use the **Online Mode: ON/OFF** button to choose whether joining players must authenticate with online accounts. The choice defaults to ON and is also available through `/e4all offline` while hosting (`/e4mc offline` remains as a compatibility alias). Dialtone P2P and Simple Voice Chat are supported; both players need e4all and Simple Voice Chat installed to use voice chat.

The legacy builds also include e4mc's **hide domain in chat** option. Set `hideDomainInChat=true` in the generated `e4all-legacy` config to hide the address in the LAN announcement. The clickable label still makes the address available for copying (by suggesting it in chat on 1.8/1.12 and copying it directly on 1.16). Android natives are not included.
