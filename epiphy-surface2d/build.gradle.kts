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
    id("net.minecraftforge.gradle")
    id("org.parchmentmc.librarian.forgegradle")
    id("org.spongepowered.mixin")
}

val minecraftVersion: String = providers.gradleProperty("minecraft_version").get()
val forgeVersion: String = providers.gradleProperty("forge_version").get()
val parchmentChannel: String = providers.gradleProperty("parchment_mappings_channel").get()
val parchmentVersion: String = providers.gradleProperty("parchment_mappings_version").get()
val kffVersion: String = providers.gradleProperty("kff_version").get()
val mixinBoosterVersion: String = providers.gradleProperty("mixin_booster_version").get()
val fabricMixinVersion: String = providers.gradleProperty("fabric_mixin_version").get()
val mixinExtrasVersion: String = providers.gradleProperty("mixinextras_version").get()
val modernuiVersion: String = providers.gradleProperty("modernui_version").get()

base {
    archivesName.set("epiphy-surface2d")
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
    maven("https://maven.fabricmc.net/") {
        name = "FabricMC"
        content { includeGroup("net.fabricmc") }
    }
    maven("https://repo.spongepowered.org/repository/maven-public/") { name = "SpongePowered" }
    maven("https://maven.izzel.io/releases/") {
        name = "IzzelAliz (ModernUI)"
        content { includeGroup("icyllis.modernui") }
    }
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

val apiProject = project(":epiphy-api")
val objectModelProject = project(":epiphy-object-model")
val coreProject = project(":epiphy-core")
val coreMainOutput = coreProject.extensions.getByType<SourceSetContainer>().getByName("main").output

val mainSourceSet: SourceSet = sourceSets.getByName("main")
val compatSourceSet: SourceSet = sourceSets.create("compat") {
    compileClasspath += mainSourceSet.output + mainSourceSet.compileClasspath
    runtimeClasspath += output + mainSourceSet.output + mainSourceSet.runtimeClasspath
}

val generatedBuildConstantsDir = layout.buildDirectory.dir("generated/sources/buildConstants/kotlin/main")
val generateBuildConstants by tasks.registering {
    val modVer = providers.gradleProperty("mod_version")
    val outDir = generatedBuildConstantsDir
    inputs.property("mod_version", modVer)
    outputs.dir(outDir)
    doLast {
        val pkgDir = outDir.get().asFile.resolve("dev/epiphy/surface2d")
        pkgDir.mkdirs()
        pkgDir.resolve("EpiphySurface2DBuildConstants.kt").writeText(
            """
            // 自动生成自 gradle.properties 单一事实源 (SSOT)，请勿手动编辑
            package dev.epiphy.surface2d

            internal object EpiphySurface2DBuildConstants {
                const val MOD_VERSION: String = "${modVer.get()}"
            }
            """.trimIndent() + "\n",
            Charsets.UTF_8
        )
    }
}

minecraft {
    mappings(parchmentChannel, parchmentVersion)
    copyIdeResources.set(true)
}

dependencies {
    minecraft("net.minecraftforge:forge:$minecraftVersion-$forgeVersion")

    // 单向依赖 epiphy-api、epiphy-object-model 与 epiphy-core 未重映射编译输出（运行期由 epiphy-core 模块提供，不重复打入本 JAR）
    compileOnly(apiProject)
    compileOnly(objectModelProject)
    compileOnly(coreMainOutput)
    "compatCompileOnly"(apiProject)
    "compatCompileOnly"(objectModelProject)
    "compatCompileOnly"(coreMainOutput)

    implementation("thedarkcolour:kotlinforforge:$kffVersion")
    implementation("org.sinytra.mixinbooster:mixin-booster:$mixinBoosterVersion")
    annotationProcessor("net.fabricmc:sponge-mixin:$fabricMixinVersion")
    compileOnly("io.github.llamalad7:mixinextras-common:$mixinExtrasVersion")
    annotationProcessor("io.github.llamalad7:mixinextras-common:$mixinExtrasVersion")
    annotationProcessor(objectModelProject)

    // 可选软兼容：仅在 compat SourceSet 编译期可见
    "compatCompileOnly"(fg.deobf("icyllis.modernui:ModernUI-Forge:$modernuiVersion"))

    testImplementation(apiProject)
    testImplementation(objectModelProject)
    testImplementation(coreMainOutput)
    testImplementation("org.junit.jupiter:junit-jupiter:5.10.3")
    testImplementation("org.ow2.asm:asm:9.7")
    testImplementation("org.ow2.asm:asm-analysis:9.6")
    testRuntimeOnly("org.junit.platform:junit-platform-launcher")
}

mixin {
    add(mainSourceSet, "epiphy_surface2d.refmap.json")
    config("epiphy_surface2d.mixins.json")
}

kotlin {
    jvmToolchain(17)
    sourceSets.named("main") {
        kotlin.srcDir(generatedBuildConstantsDir)
    }
}

tasks.named("compileKotlin") {
    dependsOn(generateBuildConstants, coreProject.tasks.named("classes"))
}

tasks.named("compileJava") {
    dependsOn(coreProject.tasks.named("classes"))
}

tasks.named("compileCompatKotlin") {
    dependsOn(coreProject.tasks.named("classes"))
}

tasks.withType<JavaCompile>().configureEach {
    options.encoding = "UTF-8"
}

tasks.named<JavaCompile>("compileJava") {
    options.isIncremental = false
    outputs.upToDateWhen {
        project.layout.buildDirectory.file("tmp/compileJava/compileJava-mappings.tsrg").get().asFile.isFile &&
            project.layout.buildDirectory.file("tmp/compileJava/compileJava-refmap.json").get().asFile.isFile
    }
}

tasks.named<ProcessResources>("processResources") {
    filteringCharset = "UTF-8"
    inputs.property("filteringCharset", filteringCharset)
    val replaceProperties = mapOf(
        "mod_version" to project.version.toString()
    )
    inputs.properties(replaceProperties)
    filesMatching("META-INF/mods.toml") {
        expand(replaceProperties + mapOf("file" to mapOf("jarVersion" to project.version.toString())))
    }
}

tasks.named<Jar>("jar") {
    dependsOn(compatSourceSet.classesTaskName)
    from(compatSourceSet.output)
    duplicatesStrategy = DuplicatesStrategy.EXCLUDE
    manifest {
        attributes(
            "Specification-Title" to "epiphy_surface2d",
            "Specification-Vendor" to "Epiphy-iLLUMs",
            "Specification-Version" to "1",
            "Implementation-Title" to project.name,
            "Implementation-Version" to project.version.toString(),
            "Implementation-Vendor" to "Epiphy-iLLUMs",
            "MixinConfigs" to "epiphy_surface2d.mixins.json"
        )
    }
    finalizedBy("reobfJar")
}

val verifySurface2DJar by tasks.registering {
    group = "verification"
    dependsOn(tasks.named("jar"), tasks.named("reobfJar"))
    doLast {
        val jarFile = tasks.named<Jar>("jar").get().archiveFile.get().asFile
        if (!jarFile.isFile) throw GradleException("Missing surface2d JAR: ${jarFile.absolutePath}")
        JarFile(jarFile).use { jf ->
            val leaked = jf.entries().asSequence()
                .map { it.name }
                .filter {
                    it.endsWith(".class") && (
                        it.startsWith("kotlin/") ||
                            it.startsWith("kotlinx/") ||
                            it.startsWith("dev/epiphy/core/") ||
                            it.startsWith("dev/epiphy/api/") ||
                            it.startsWith("dev/epiphy/objectmodel/") ||
                            it.startsWith("dev/epiphy/bus/") ||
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
            val refmap = jf.getJarEntry("epiphy_surface2d.refmap.json")
                ?: throw GradleException("Missing epiphy_surface2d.refmap.json in ${jarFile.name}")
            val refmapText = jf.getInputStream(refmap).bufferedReader(Charsets.UTF_8).readText()
            for (req in listOf(
                "dev/epiphy/surface2d/mixin/client/Surface2DGuiMixins\$AbstractContainerScreenSlotMixin",
                "dev/epiphy/surface2d/mixin/client/Surface2DGuiMixins\$GuiGraphicsMixin"
            )) {
                if (!refmapText.contains(req)) {
                    throw GradleException("epiphy_surface2d.refmap.json missing mapping for '$req'")
                }
            }
            val eomIndex = jf.getJarEntry("META-INF/epiphy/eom-nodes.index")
                ?: throw GradleException("Missing @V7Envelope/@EomNode AP generated index META-INF/epiphy/eom-nodes.index in ${jarFile.name}")
            val eomIndexText = jf.getInputStream(eomIndex).bufferedReader(Charsets.UTF_8).readText()
            for (reqNode in listOf(
                "epiphy_surface2d__gui_interception__slot_before.properties",
                "epiphy_surface2d__gui_interception__slot_after.properties",
                "epiphy_surface2d__gui_interception__inner_blit_plain.properties",
                "epiphy_surface2d__gui_interception__inner_blit_tinted.properties"
            )) {
                if (!eomIndexText.contains(reqNode)) {
                    throw GradleException("META-INF/epiphy/eom-nodes.index in ${jarFile.name} missing '$reqNode'")
                }
            }
            val textExts = listOf(".toml", ".json", ".mcmeta", ".fsh", ".vsh", ".txt")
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
        "epiphy.surface2dClassesDirs",
        mainSourceSet.output.classesDirs.files.joinToString(File.pathSeparator) { it.absolutePath }
    )
}

tasks.named("check") {
    dependsOn(verifySurface2DJar, "auditDraftCopySafety", "auditSurfaceWindowFallback")
}

tasks.register<JavaExec>("auditDraftCopySafety") {
    group = "verification"
    dependsOn(tasks.testClasses)
    classpath = sourceSets["test"].runtimeClasspath
    mainClass.set("dev.epiphy.surface2d.DraftCopySafetyAudit")
}

tasks.register<JavaExec>("auditSurfaceWindowFallback") {
    group = "verification"
    dependsOn(tasks.testClasses)
    classpath = sourceSets["test"].runtimeClasspath
    mainClass.set("dev.epiphy.surface2d.SurfaceWindowFallbackAudit")
}

sourceSets["test"].java.srcDir(rootProject.file("tools/clock-tests"))
