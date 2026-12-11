import com.github.jengelman.gradle.plugins.shadow.tasks.ShadowJar
import net.fabricmc.loom.task.RemapJarTask
import org.gradle.kotlin.dsl.support.uppercaseFirstChar
import org.gradle.jvm.tasks.Jar

plugins {
    id("java")
    id("idea")
    id("me.modmuss50.mod-publish-plugin") version "0.8.4"
    id("gg.essential.loom") version "1.9.31" apply false
    id("com.gradleup.shadow") version "9.6.1" apply false
}

val baseName: String = property("archives_base_name") as String
val supportedMinecraftVersions: String = property("supported_minecraft_versions") as String
val modId: String = property("mod_id") as String
val modVersion: String = property("mod_version") as String

version = modVersion
group = "link.e4mc"

subprojects {
    apply(plugin = "java")
    apply(plugin = "me.modmuss50.mod-publish-plugin")
    apply(plugin = "com.gradleup.shadow")

    project.version = rootProject.version
    project.group = rootProject.group

    tasks.register<Jar>("sourcesJar") {
        archiveClassifier.set("sources")
        duplicatesStrategy = DuplicatesStrategy.EXCLUDE
        from(sourceSets["main"].allSource)
        from(project(":common").sourceSets["main"].allSource)
    }

    repositories {
        mavenCentral()
        maven("https://repo.spongepowered.org/maven/")
        maven("https://repo.sleeping.town/")
        maven("https://raw.githubusercontent.com/BleachDev/cursed-mappings/main/")
    }

    base {
        archivesName.set("${baseName}_${name}-${modVersion}+${supportedMinecraftVersions}")
    }

    tasks.processResources {
        inputs.property("version", modVersion)
        inputs.property("mod_id", modId)

        filesMatching(listOf("mcmod.info", "fabric.mod.json", "${modId}.mixins.json")) {
            expand(inputs.properties)
        }
    }

    tasks.build {
        doLast {
            val jarFile = file("${layout.buildDirectory.get()}/libs/${base.archivesName.get()}-all.jar")
            if (jarFile.exists()) {
                jarFile.delete()
            }
        }
    }

    if (name != "common" && name != "neth" && name != "shared") {
        sourceSets.main {
            output.setResourcesDir(sourceSets.main.flatMap { it.java.classesDirectory })
            resources {
                srcDirs(project(":common").sourceSets["main"].resources)
            }
        }

        tasks.named<ShadowJar>("shadowJar") {
            archiveFileName = "${base.archivesName.get()}-all.jar"
            duplicatesStrategy = DuplicatesStrategy.INCLUDE
            filesNotMatching("META-INF/services/**") {
                duplicatesStrategy = DuplicatesStrategy.EXCLUDE
            }
            exclude("META-INF/maven/**")
            exclude("META-INF/versions/**")
            exclude("META-INF/native-image/**")
            exclude("META-INF/io.netty.versions*")
            exclude("META-INF/services/reactor*")

            relocate("org.tinylog", "link.e4mc.shadow.tinylog")
            relocate("com.electronwill.nightconfig", "link.e4mc.shadow.nightconfig")
            relocate("folk.sisby.kaleido", "link.e4mc.shadow.kaleido")
            relocate("dev.dirs", "link.e4mc.shadow.dirs")

            mergeServiceFiles()
        }
        project.configurations.configureEach {
            if (name != "shadowBundle") return@configureEach
            val shadowBundle = this
            tasks.named<ShadowJar>("shadowJar") {
                configurations = listOf(shadowBundle)
            }
        }
    }

    tasks.withType(JavaCompile::class) {
        options.encoding = "UTF-8"
    }

    java {
        sourceCompatibility = JavaVersion.VERSION_1_8
        targetCompatibility = JavaVersion.VERSION_1_8

        toolchain.languageVersion = JavaLanguageVersion.of(8)
    }
}

publishMods {
    type = if (modVersion.contains("-beta")) BETA else STABLE
    changelog = getLatestChangelog()
    version = "${modVersion}+1.8.9"

    val versions = listOf("1.8.9")

    val curseforgeToken = providers.gradleProperty("curseforge.token")
        .orElse(providers.environmentVariable("CURSEFORGE_TOKEN"))

    val modrinthToken = providers.gradleProperty("modrinth.token")
        .orElse(providers.environmentVariable("MODRINTH_TOKEN"))

    val cfOptions = curseforgeOptions {
        accessToken.set(curseforgeToken)
        projectId.set("1769364")
        minecraftVersions.addAll(versions)
        clientRequired.set(true)
        serverRequired.set(true)
    }

    val mrOptions = modrinthOptions {
        accessToken.set(modrinthToken)
        projectId.set("fB1gJLGX")
        minecraftVersions.addAll(versions)
    }

    curseforge("curseforgeForge") {
        from(cfOptions)

        val proj = project(":forge")
        val remapJarProvider = proj.provider {
            proj.tasks.named<RemapJarTask>("remapJar")
                .flatMap { it.archiveFile }
        }.flatMap { it }

        file.set(remapJarProvider)
        additionalFiles.from(proj.tasks.named<Jar>("sourcesJar").flatMap { it.archiveFile })
        displayName = "e4all Legacy Forge ${modVersion}+1.8.9"

        modLoaders.add("forge")

        requires("unimixins")
    }

    curseforge("curseforgeFabric") {
        from(cfOptions)

        val proj = project(":fabric")
        val remapJarProvider = proj.provider {
            proj.tasks.named<RemapJarTask>("remapJar")
                .flatMap { it.archiveFile }
        }.flatMap { it }

        file.set(remapJarProvider)
        additionalFiles.from(proj.tasks.named<Jar>("sourcesJar").flatMap { it.archiveFile })
        displayName = "e4all Legacy Fabric ${modVersion}+1.8.9"

        modLoaders.add("fabric")
    }

    modrinth("modrinthFabric") {
        from(mrOptions)

        val proj = project(":fabric")
        val remapJarProvider = proj.provider {
            proj.tasks.named<RemapJarTask>("remapJar")
                .flatMap { it.archiveFile }
        }.flatMap { it }

        file.set(remapJarProvider)
        additionalFiles.from(proj.tasks.named<Jar>("sourcesJar").flatMap { it.archiveFile })
        displayName = "e4all Legacy Fabric ${modVersion}+1.8.9"

        modLoaders.add("legacy-fabric")

        requires {
            slug = "legacy-fabric-api"
        }
    }

    modrinth("modrinthOrnithe") {
        from(mrOptions)

        val proj = project(":ornithe")
        val remapJarProvider = proj.provider {
            proj.tasks.named<RemapJarTask>("remapJar")
                .flatMap { it.archiveFile }
        }.flatMap { it }

        file.set(remapJarProvider)
        additionalFiles.from(proj.tasks.named<Jar>("sourcesJar").flatMap { it.archiveFile })
        displayName = "e4all Legacy Ornithe ${modVersion}+1.8.9"

        modLoaders.add("ornithe")
        requires {
            slug = "legacy-fabric-api"
        }
    }

    modrinth("modrinthForge") {
        from(mrOptions)

        val proj = project(":forge")
        val remapJarProvider = proj.provider {
            proj.tasks.named<RemapJarTask>("remapJar")
                .flatMap { it.archiveFile }
        }.flatMap { it }

        file.set(remapJarProvider)
        additionalFiles.from(proj.tasks.named<Jar>("sourcesJar").flatMap { it.archiveFile })
        displayName = "e4all Legacy Forge ${modVersion}+1.8.9"

        modLoaders.add("forge")

        requires("unimixins")
    }
}

val orderedPublishTaskNames = listOf("publishCurseforgeForge", "publishCurseforgeFabric", "publishModrinthFabric", "publishModrinthOrnithe", "publishModrinthForge")
tasks.register("publishAllOrdered") {
    group = "publishing"
    description = "Publishes all Minecraft 1.8.9 files to CurseForge then Modrinth."
    dependsOn(orderedPublishTaskNames)
}
orderedPublishTaskNames.zipWithNext().forEach { (previous, next) ->
    tasks.named(next).configure { mustRunAfter(previous) }
}

fun getLatestChangelog(): String {
    val changelogFile = rootProject.rootDir.resolve("../../CHANGELOG.md")
    val lines = if (changelogFile.exists()) changelogFile.readLines() else rootProject.rootDir.resolve("CHANGELOG.md").readLines()
    val changelogLines = mutableListOf<String>()
    var inSegment = false

    for (line in lines) {
        if (line.startsWith("## ")) {
            if (inSegment) break  // next segment started, stop reading
            inSegment = true
        }
        if (inSegment) {
            changelogLines += line
        }
    }

    return changelogLines.joinToString("\n").trim()
}

tasks.register("viewLatestChangelog") {
    group = "documentation"
    description = "Print the topmost single version section from the full CHANGELOG.md file."

    doLast {
        println(getLatestChangelog())
    }
}
