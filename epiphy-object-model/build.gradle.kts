// 许可证声明 (License): 本文件适用 RAL-1.6 (Reciprocal Attribution License 1.6 / 相互开源署名许可证 1.6)
plugins {
    java
    kotlin("jvm")
}

val fabricMixinVersion: String = providers.gradleProperty("fabric_mixin_version").get()
val mixinExtrasVersion: String = providers.gradleProperty("mixinextras_version").get()

base {
    archivesName.set("epiphy-object-model")
}

repositories {
    maven("https://maven.aliyun.com/repository/public") { name = "AliyunPublic" }
    mavenCentral()
    maven("https://maven.minecraftforge.net/") { name = "Forge" }
    maven("https://maven.fabricmc.net/") {
        name = "FabricMC"
        content { includeGroup("net.fabricmc") }
    }
    maven("https://repo.spongepowered.org/repository/maven-public/") { name = "SpongePowered" }
}

dependencies {
    compileOnly(project(":epiphy-api"))
    compileOnly("net.fabricmc:sponge-mixin:$fabricMixinVersion")

    testImplementation(project(":epiphy-api"))
    testImplementation("net.fabricmc:sponge-mixin:$fabricMixinVersion")
    testImplementation("io.github.llamalad7:mixinextras-common:$mixinExtrasVersion")
    testImplementation("org.junit.jupiter:junit-jupiter:5.10.3")
    testRuntimeOnly("org.junit.platform:junit-platform-launcher")
}

kotlin {
    jvmToolchain(17)
}

tasks.withType<JavaCompile>().configureEach {
    options.encoding = "UTF-8"
}

tasks.test {
    useJUnitPlatform()
}
