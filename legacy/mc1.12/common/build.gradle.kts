plugins {
    idea
    id("gg.essential.loom")
    id("com.gradleup.shadow")
}

group = "dev.xhyrom.e4mc"
version = "1.0.0+1.12.2"

val minecraftVersion: String = property("minecraft_version") as String
val yarnBuild: String = property("yarn_build") as String
val loaderVersion: String = property("fabric_loader_version") as String

val shadowBundle = configurations.create("shadowBundle")
val noRemap = configurations.create("noRemap")

repositories {
    maven("https://maven.legacyfabric.net/")
}

dependencies {
    minecraft("com.mojang:minecraft:${minecraftVersion}")
    mappings(project.dependencies.create("net.legacyfabric:yarn:${minecraftVersion}+build.${yarnBuild}:v2"))

    modImplementation("net.fabricmc:fabric-loader:${loaderVersion}")

    api("folk.sisby:kaleido-config:0.3.1+1.3.1")
    shadowBundle("folk.sisby:kaleido-config:0.3.1+1.3.1")

    api("org.tinylog:tinylog-api:2.7.0")
    api("org.tinylog:tinylog-impl:2.7.0")
    shadowBundle("org.tinylog:tinylog-api:2.7.0")
    shadowBundle("org.tinylog:tinylog-impl:2.7.0")

    implementation(project(":neth", configuration = "shadedElements"))
    shadowBundle(project(":neth", configuration = "shadedElements"))

    implementation(project(":cloudflared"))
    shadowBundle(project(":cloudflared", configuration = "shadedElements"))

    api(project(":shared"))
    shadowBundle(project(":shared"))

    compileOnly("org.spongepowered:mixin:0.7.11-SNAPSHOT")
}

tasks.shadowJar {
    configurations = listOf(shadowBundle)
    archiveClassifier = "no-remap"
}

artifacts {
    add(noRemap.name, tasks.shadowJar)
}
