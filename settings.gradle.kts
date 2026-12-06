// 许可证声明 (License): 本文件适用 RAL-1.6 (Reciprocal Attribution License 1.6 / 相互开源署名许可证 1.6)
pluginManagement {
    repositories {
        maven("https://maven.aliyun.com/repository/gradle-plugin") {
            name = "AliyunGradlePluginMirror"
        }
        maven("https://maven.aliyun.com/repository/public") {
            name = "AliyunPublicMirror"
        }
        gradlePluginPortal()
        mavenCentral()
        maven("https://maven.minecraftforge.net/") {
            name = "MinecraftForge"
        }
        maven("https://maven.parchmentmc.org") {
            name = "ParchmentMC"
        }
        maven("https://repo.spongepowered.org/repository/maven-public/") {
            name = "SpongePowered"
        }
    }
}

plugins {
    id("org.gradle.toolchains.foojay-resolver-convention") version "0.8.0"
}

rootProject.name = "epiphy-mod"

include(
    "epiphy-api",
    "epiphy-object-model",
    "epiphy-core",
    "epiphy-bus",
    "epiphy-surface2d",
    "epiphy-fx3d",
    "epiphy-audio",
    "epiphy-worldops",
    "epiphy-bundle"
)
