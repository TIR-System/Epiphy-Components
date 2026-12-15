// 许可证声明 (License): 本文件适用 RAL-1.6 (Reciprocal Attribution License 1.6 / 相互开源署名许可证 1.6)
plugins {
    `java-library`
}

val fabricMixinVersion: String = providers.gradleProperty("fabric_mixin_version").get()
val mixinExtrasVersion: String = providers.gradleProperty("mixinextras_version").get()

base {
    archivesName.set("epiphy-object-model")
}

java {
    toolchain {
        languageVersion.set(JavaLanguageVersion.of(17))
    }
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
    // 唯一编译期外部依赖仅为 Sponge Mixin（含 ASM），零子工程依赖、零语言运行时依赖
    compileOnly("net.fabricmc:sponge-mixin:$fabricMixinVersion")

    testImplementation("net.fabricmc:sponge-mixin:$fabricMixinVersion")
    testImplementation("io.github.llamalad7:mixinextras-common:$mixinExtrasVersion")
    testImplementation("org.junit.jupiter:junit-jupiter:5.10.3")
    testRuntimeOnly("org.junit.platform:junit-platform-launcher")
}

tasks.withType<JavaCompile>().configureEach {
    options.encoding = "UTF-8"
    options.release.set(17)
}

tasks.test {
    useJUnitPlatform()
}

val auditTopologyPlan by tasks.registering(JavaExec::class) {
    group = "verification"
    dependsOn(tasks.testClasses)
    classpath = sourceSets["test"].runtimeClasspath
    mainClass.set("dev.epiphy.objectmodel.TopologyPlanAudit")
}

val auditStageAArbitration by tasks.registering(JavaExec::class) {
    group = "verification"
    dependsOn(tasks.testClasses)
    classpath = sourceSets["test"].runtimeClasspath
    mainClass.set("dev.epiphy.objectmodel.StageAArbitrationAudit")
}

tasks.named("check") {
    dependsOn(auditTopologyPlan, auditStageAArbitration)
}
