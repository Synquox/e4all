plugins {
    idea
    java
    id("java-library")
    id("xyz.wagyourtail.unimined")
    id("com.gradleup.shadow")
}

val minecraftVersion: String = property("minecraft_version") as String

val shadowBundle = configurations.create("shadowBundle")
val noRemap = configurations.create("noRemap")

unimined.minecraft {
    version(minecraftVersion)

    mappings {
        intermediary()
        mojmap()
    }

    defaultRemapJar = false
}

dependencies {
    api("folk.sisby:kaleido-config:0.3.1+1.3.1")
    shadowBundle("folk.sisby:kaleido-config:0.3.1+1.3.1")

    api("org.tinylog:tinylog-api:2.7.0")
    api("org.tinylog:tinylog-impl:2.7.0")
    shadowBundle("org.tinylog:tinylog-api:2.7.0")
    shadowBundle("org.tinylog:tinylog-impl:2.7.0")

    implementation(project(":neth", configuration = "shadedElements"))
    shadowBundle(project(":neth", configuration = "shadedElements"))

    api(project(":shared"))
    shadowBundle(project(":shared"))

    compileOnly("de.maxhenkel.voicechat:voicechat-api:2.5.31")
    compileOnly("org.spongepowered:mixin:0.7.11-SNAPSHOT")
}

tasks.shadowJar {
    configurations = listOf(shadowBundle)
    archiveClassifier = "no-remap"
    archiveFileName = "${base.archivesName.get()}-${archiveClassifier.get()}.jar"
}

artifacts {
    add(noRemap.name, tasks.shadowJar)
}
