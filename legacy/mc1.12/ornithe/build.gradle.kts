plugins {
    idea
    id("gg.essential.loom")
    id("ploceus") version "1.9-SNAPSHOT"
    id("com.gradleup.shadow")
}

val modId: String = property("mod_id") as String
val modVersion: String = property("mod_version") as String
val minecraftVersion: String = property("minecraft_version") as String
val supportedMinecraftVersions: String = property("supported_minecraft_versions") as String
val loaderVersion: String = property("fabric_loader_version") as String
val ravenBuild: String = property("ornithe_raven_build") as String
val sparrowBuild: String = property("ornithe_sparrow_build") as String

val shadowBundle = configurations.create("shadowBundle")

loom {
    mixin {
        defaultRefmapName.set("${modId}.refmap.json")
    }
}

dependencies {
    minecraft("com.mojang:minecraft:${minecraftVersion}")
    mappings(ploceus.mcpMappings("stable", "1.12", "39"))
    exceptions(ploceus.raven(ravenBuild))
    signatures(ploceus.sparrow(sparrowBuild))

    modImplementation("net.fabricmc:fabric-loader:${loaderVersion}")

    implementation(project(":common", configuration = "noRemap"))
    shadowBundle(project(":common", configuration = "noRemap"))
}

tasks.remapJar {
    dependsOn(tasks.shadowJar)
    inputFile.set(tasks.shadowJar.get().archiveFile)

    archiveFileName = "${base.archivesName.get()}.jar"
}

tasks.build {
    dependsOn(tasks.remapJar)
}

publishMods {
    file = tasks.remapJar.get().archiveFile
    displayName = "e4all Legacy Ornithe ${modVersion}+${supportedMinecraftVersions}"
}
