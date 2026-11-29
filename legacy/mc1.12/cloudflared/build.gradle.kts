plugins {
    idea
    java
    id("com.gradleup.shadow") version "9.6.1"
}

group = "dev.xhyrom.e4mc"
version = "0.0.1"

val shadedElements = configurations.create("shadedElements") {
    isCanBeConsumed = true
    isCanBeResolved = false
}

java {
    toolchain.languageVersion.set(JavaLanguageVersion.of(8))
}

tasks.withType(JavaCompile::class) {
    options.encoding = "UTF-8"
}

artifacts.add(shadedElements.name, tasks.shadowJar)
