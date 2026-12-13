// 许可证声明 (License): 本文件适用 RAL-1.6 (Reciprocal Attribution License 1.6 / 相互开源署名许可证 1.6)
plugins {
    kotlin("jvm") version "2.2.21" apply false
    kotlin("plugin.serialization") version "2.2.21" apply false
    id("net.minecraftforge.gradle") version "6.0.54" apply false
    // ParchmentMC Maven 仓库以 1.+ 快照流分发该插件（当前离线验证环境实际解析为 1.2.0.7-dev-SNAPSHOT）
    id("org.parchmentmc.librarian.forgegradle") version "1.+" apply false
    id("org.spongepowered.mixin") version "0.7.38" apply false
}

allprojects {
    group = providers.gradleProperty("mod_group_id").get()
    version = providers.gradleProperty("mod_version").get()

    tasks.withType<ProcessResources>().configureEach {
        filteringCharset = "UTF-8"
    }
}
