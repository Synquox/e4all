plugins {
    id("java-library")
}

java {
    sourceCompatibility = JavaVersion.VERSION_1_8
    targetCompatibility = JavaVersion.VERSION_1_8
    toolchain.languageVersion.set(JavaLanguageVersion.of(8))
}

repositories {
    mavenCentral()
    maven("https://maven.maxhenkel.de/repository/public")
}

dependencies {
    compileOnly("io.netty:netty-all:4.0.23.Final")
    compileOnly("com.google.code.gson:gson:2.8.0")
    compileOnly("org.tinylog:tinylog-api:2.7.0")
    compileOnly("de.maxhenkel.voicechat:voicechat-api:2.5.31")
    api("dev.dirs:directories:26")
}

tasks.withType(JavaCompile::class.java) {
    options.encoding = "UTF-8"
}

extensions.extraProperties["e4allNativeLock"] = file("../../gradle/natives.lock")
extensions.extraProperties["e4allNativePlatforms"] =
    "windows-x64,windows-aarch64,linux-x64,linux-aarch64,macos-x64,macos-aarch64"
apply(from = file("../../gradle/natives.gradle"))
