// 许可证声明 (License): 本文件适用 RAL-1.6 (Reciprocal Attribution License 1.6 / 相互开源署名许可证 1.6)
import org.gradle.api.GradleException
import org.gradle.api.tasks.SourceSet
import org.gradle.api.tasks.SourceSetContainer
import org.gradle.api.tasks.compile.JavaCompile
import org.gradle.jvm.tasks.Jar
import org.gradle.language.jvm.tasks.ProcessResources
import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.CodingErrorAction
import java.nio.charset.StandardCharsets
import java.util.jar.JarFile

plugins {
    java
    kotlin("jvm")
    kotlin("plugin.serialization")
    id("net.minecraftforge.gradle")
    id("org.parchmentmc.librarian.forgegradle")
}

val minecraftVersion: String = providers.gradleProperty("minecraft_version").get()
val forgeVersion: String = providers.gradleProperty("forge_version").get()
val parchmentChannel: String = providers.gradleProperty("parchment_mappings_channel").get()
val parchmentVersion: String = providers.gradleProperty("parchment_mappings_version").get()
val kffVersion: String = providers.gradleProperty("kff_version").get()
val mixinBoosterVersion: String = providers.gradleProperty("mixin_booster_version").get()
val mixinExtrasVersion: String = providers.gradleProperty("mixinextras_version").get()
val kubejsVersion: String = providers.gradleProperty("kubejs_version").get()

base {
    archivesName.set("epiphy-bus")
}

repositories {
    maven("https://maven.aliyun.com/repository/public") { name = "AliyunPublic" }
    mavenCentral()
    maven("https://maven.minecraftforge.net/") { name = "Forge" }
    maven("https://maven.parchmentmc.org") { name = "ParchmentMC" }
    maven("https://thedarkcolour.github.io/KotlinForForge/") {
        name = "KotlinForForge"
        content { includeGroup("thedarkcolour") }
    }
    maven("https://maven.su5ed.dev/releases") {
        name = "Sinytra"
        content { includeGroup("org.sinytra.mixinbooster") }
    }
    maven("https://repo.spongepowered.org/repository/maven-public/") { name = "SpongePowered" }
    maven("https://maven.architectury.dev/") {
        name = "Architectury"
        content { includeGroup("dev.architectury") }
    }
    maven("https://maven.saps.dev/minecraft") {
        name = "LatvianModder (KubeJS / Rhino)"
        content {
            includeGroup("dev.latvian.mods")
            includeGroup("dev.latvian.apps")
        }
    }
    maven("https://maven.latvian.dev/releases") {
        name = "LatvianModder Releases"
        content {
            includeGroup("dev.latvian.mods")
            includeGroup("dev.latvian.apps")
        }
    }
}

evaluationDependsOn(":epiphy-api")
evaluationDependsOn(":epiphy-object-model")
evaluationDependsOn(":epiphy-core")

val apiProject = project(":epiphy-api")
val objectModelProject = project(":epiphy-object-model")
val coreProject = project(":epiphy-core")
val coreMainOutput = coreProject.extensions.getByType<SourceSetContainer>().getByName("main").output
val mainSourceSet: SourceSet = sourceSets.getByName("main")
val compatSourceSet: SourceSet = sourceSets.create("compat") {
    compileClasspath += mainSourceSet.output + mainSourceSet.compileClasspath
    runtimeClasspath += output + mainSourceSet.output + mainSourceSet.runtimeClasspath
}

minecraft {
    mappings(parchmentChannel, parchmentVersion)
    copyIdeResources.set(true)
}

dependencies {
    minecraft("net.minecraftforge:forge:$minecraftVersion-$forgeVersion")

    // 编译期单向依赖 epiphy-api 与 epiphy-core（与 epiphy-object-model 保持零编译期硬耦合，经可选软联动桥通信）
    compileOnly(apiProject)
    compileOnly(coreMainOutput)
    "compatCompileOnly"(apiProject)
    "compatCompileOnly"(coreMainOutput)
    "compatCompileOnly"(fg.deobf("dev.latvian.mods:kubejs-forge:$kubejsVersion"))
    "compatCompileOnly"("dev.latvian.mods:rhino-forge:2001.2.2-build.17")

    implementation("thedarkcolour:kotlinforforge:$kffVersion")
    implementation("org.sinytra.mixinbooster:mixin-booster:$mixinBoosterVersion")
    implementation(fg.deobf("io.github.llamalad7:mixinextras-forge:$mixinExtrasVersion"))

    testImplementation(apiProject)
    testImplementation(objectModelProject)
    testImplementation(coreMainOutput)
    testImplementation("org.junit.jupiter:junit-jupiter:5.10.3")
    testImplementation("org.ow2.asm:asm:9.7")
    testRuntimeOnly("org.junit.platform:junit-platform-launcher")
}

kotlin {
    jvmToolchain(17)
}

tasks.named("compileKotlin") {
    dependsOn(coreProject.tasks.named("classes"))
}

tasks.named("compileCompatKotlin") {
    dependsOn(coreProject.tasks.named("classes"), tasks.named("classes"))
}

tasks.named("compileJava") {
    dependsOn(coreProject.tasks.named("classes"))
}

tasks.withType<JavaCompile>().configureEach {
    options.encoding = "UTF-8"
}

tasks.named<ProcessResources>("processResources") {
    filteringCharset = "UTF-8"
    inputs.property("filteringCharset", filteringCharset)
}

tasks.named<Jar>("jar") {
    dependsOn(compatSourceSet.classesTaskName)
    from(compatSourceSet.output)
    duplicatesStrategy = DuplicatesStrategy.EXCLUDE
    manifest {
        attributes(
            "Specification-Title" to "epiphy_bus",
            "Specification-Vendor" to "Epiphy-iLLUMs",
            "Specification-Version" to "1",
            "Implementation-Title" to project.name,
            "Implementation-Version" to project.version.toString(),
            "Implementation-Vendor" to "Epiphy-iLLUMs"
        )
    }
    finalizedBy("reobfJar")
}

val verifyBusJar by tasks.registering {
    group = "verification"
    dependsOn(tasks.named("jar"), tasks.named("reobfJar"))
    doLast {
        val jarFile = tasks.named<Jar>("jar").get().archiveFile.get().asFile
        if (!jarFile.isFile) throw GradleException("Missing bus JAR: ${jarFile.absolutePath}")
        JarFile(jarFile).use { jf ->
            val leaked = jf.entries().asSequence()
                .map { it.name }
                .filter {
                    it.endsWith(".class") && (
                        it.startsWith("kotlin/") ||
                            it.startsWith("kotlinx/") ||
                            it.startsWith("dev/epiphy/objectmodel/") ||
                            it.startsWith("dev/epiphy/core/") ||
                            it.startsWith("dev/epiphy/api/") ||
                            it.startsWith("dev/epiphy/surface2d/") ||
                            it.startsWith("dev/epiphy/fx3d/") ||
                            it.startsWith("dev/epiphy/audio/") ||
                            it.startsWith("dev/epiphy/worldops/")
                        )
                }
                .take(10)
                .toList()
            if (leaked.isNotEmpty()) {
                throw GradleException("Disallowed classes bundled inside ${jarFile.name}: $leaked")
            }
            val spiEntry = jf.getJarEntry("META-INF/services/dev.epiphy.core.kernel.BusBootstrapHook")
                ?: throw GradleException("Missing BusBootstrapHook SPI declaration in ${jarFile.name}")
            val spiText = jf.getInputStream(spiEntry).bufferedReader(StandardCharsets.UTF_8).readText().trim()
            if (spiText != "dev.epiphy.bus.EpiphyBusBootstrap") {
                throw GradleException("Unexpected BusBootstrapHook SPI entry: '$spiText'")
            }
            val textExts = listOf(".toml", ".json", ".mcmeta", ".txt", "BusBootstrapHook")
            for (entry in jf.entries().asSequence()) {
                if (entry.isDirectory || textExts.none { entry.name.endsWith(it, ignoreCase = true) }) continue
                val rawBytes = jf.getInputStream(entry).readBytes()
                val decoded = try {
                    StandardCharsets.UTF_8.newDecoder()
                        .onMalformedInput(CodingErrorAction.REPORT)
                        .onUnmappableCharacter(CodingErrorAction.REPORT)
                        .decode(ByteBuffer.wrap(rawBytes)).toString()
                } catch (ce: CharacterCodingException) {
                    throw GradleException("Invalid UTF-8 in ${jarFile.name}!/${entry.name}", ce)
                }
                if (decoded.contains('\uFFFD')) {
                    throw GradleException("U+FFFD corruption in ${jarFile.name}!/${entry.name}")
                }
            }
        }
    }
}

tasks.test {
    useJUnitPlatform()
    dependsOn(tasks.named("classes"), compatSourceSet.classesTaskName, coreProject.tasks.named("classes"))
    systemProperty(
        "epiphy.busClassesDirs",
        mainSourceSet.output.classesDirs.files.joinToString(File.pathSeparator) { it.absolutePath }
    )
}

tasks.named("check") {
    dependsOn(verifyBusJar)
}
