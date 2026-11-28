// 许可证声明 (License): 本文件适用 RAL-1.6 (Reciprocal Attribution License 1.6 / 相互开源署名许可证 1.6)
import org.gradle.api.GradleException
import org.gradle.jvm.tasks.Jar
import java.io.ByteArrayOutputStream
import java.nio.charset.StandardCharsets
import java.util.jar.JarEntry
import java.util.jar.JarFile
import java.util.jar.JarOutputStream

plugins {
    base
}

val modVersion: String = providers.gradleProperty("mod_version").get()
val mixinExtrasVersion: String = providers.gradleProperty("mixinextras_version").get()

val coreProject = project(":epiphy-core")
val surface2dProject = project(":epiphy-surface2d")
val fx3dProject = project(":epiphy-fx3d")

/**
 * 构建基于 Forge 1.20.1 原生 Jar-in-Jar 机制的单包聚合发行产物（`epiphy-<version>-bundle.jar`）：
 * - 以已重映射的 `epiphy-core` (`-all.jar`) 作为宿主模组 JAR；
 * - 将已重映射的独立模块 `epiphy-surface2d` 与 `epiphy-fx3d` 嵌入 `META-INF/jarjar/` 并注册进 `META-INF/jarjar/metadata.json`；
 * - 与将三个独立 JAR 分散放入 `mods/` 目录在 Forge 运行期具有一致的模块加载与 SemVer 版本仲裁语义。
 */
val assembleBundleJar by tasks.registering {
    group = "build"
    description = "Assembles the single-file Jar-in-Jar bundle containing epiphy-core, epiphy-surface2d, epiphy-fx3d, and mixinextras-forge."
    dependsOn(
        coreProject.tasks.named("jarJar"),
        coreProject.tasks.named("reobfJarJar"),
        surface2dProject.tasks.named("jar"),
        surface2dProject.tasks.named("reobfJar"),
        fx3dProject.tasks.named("jar"),
        fx3dProject.tasks.named("reobfJar")
    )

    val coreAllJarProvider = coreProject.tasks.named<Jar>("jarJar").flatMap { it.archiveFile }
    val s2dJarProvider = surface2dProject.tasks.named<Jar>("jar").flatMap { it.archiveFile }
    val fx3dJarProvider = fx3dProject.tasks.named<Jar>("jar").flatMap { it.archiveFile }

    inputs.files(coreAllJarProvider, s2dJarProvider, fx3dJarProvider)
    inputs.property("modVersion", modVersion)
    inputs.property("mixinExtrasVersion", mixinExtrasVersion)

    val outJarFile = layout.buildDirectory.file("libs/epiphy-$modVersion-bundle.jar")
    outputs.file(outJarFile)

    doLast {
        val coreAllJar = coreAllJarProvider.get().asFile
        val s2dJar = s2dJarProvider.get().asFile
        val fx3dJar = fx3dJarProvider.get().asFile

        for (f in listOf(coreAllJar, s2dJar, fx3dJar)) {
            if (!f.isFile) throw GradleException("Required input JAR missing for bundle assembly: ${f.absolutePath}")
        }

        val targetFile = outJarFile.get().asFile
        targetFile.parentFile.mkdirs()

        val s2dNestedName = "META-INF/jarjar/${s2dJar.name}"
        val fx3dNestedName = "META-INF/jarjar/${fx3dJar.name}"
        val mixinExtrasNestedName = "META-INF/jarjar/mixinextras-forge-$mixinExtrasVersion.jar"

        val metadataJson = """
            {
              "jars": [
                {
                  "identifier": {
                    "group": "io.github.llamalad7",
                    "artifact": "mixinextras-forge"
                  },
                  "version": {
                    "range": "[$mixinExtrasVersion,)",
                    "artifactVersion": "$mixinExtrasVersion"
                  },
                  "path": "$mixinExtrasNestedName",
                  "isObfuscated": false
                },
                {
                  "identifier": {
                    "group": "dev.epiphy",
                    "artifact": "epiphy-surface2d"
                  },
                  "version": {
                    "range": "[$modVersion,)",
                    "artifactVersion": "$modVersion"
                  },
                  "path": "$s2dNestedName",
                  "isObfuscated": true
                },
                {
                  "identifier": {
                    "group": "dev.epiphy",
                    "artifact": "epiphy-fx3d"
                  },
                  "version": {
                    "range": "[$modVersion,)",
                    "artifactVersion": "$modVersion"
                  },
                  "path": "$fx3dNestedName",
                  "isObfuscated": true
                }
              ]
            }
        """.trimIndent() + "\n"

        JarFile(coreAllJar).use { srcJf ->
            JarOutputStream(targetFile.outputStream().buffered()).use { jos ->
                for (entry in srcJf.entries().asSequence()) {
                    if (entry.name == "META-INF/jarjar/metadata.json") continue
                    val copyEntry = JarEntry(entry.name)
                    copyEntry.time = entry.time
                    jos.putNextEntry(copyEntry)
                    if (!entry.isDirectory) {
                        srcJf.getInputStream(entry).use { it.copyTo(jos) }
                    }
                    jos.closeEntry()
                }

                val metaEntry = JarEntry("META-INF/jarjar/metadata.json")
                jos.putNextEntry(metaEntry)
                jos.write(metadataJson.toByteArray(StandardCharsets.UTF_8))
                jos.closeEntry()

                for ((nestedPath, nestedFile) in listOf(s2dNestedName to s2dJar, fx3dNestedName to fx3dJar)) {
                    val jarEntry = JarEntry(nestedPath)
                    jarEntry.time = nestedFile.lastModified()
                    jos.putNextEntry(jarEntry)
                    nestedFile.inputStream().buffered().use { it.copyTo(jos) }
                    jos.closeEntry()
                }
            }
        }
    }
}

/**
 * 跨模块架构隔离与双形态产物门禁：
 * 1. JPMS 零分裂包检查（Zero Split Packages）：确保 `epiphy-core`、`epiphy-surface2d`、`epiphy-fx3d` 任意两个独立 JAR 不包含同名 Java 包（防止 Forge ModuleLayer 启动崩溃）；
 * 2. 单向依赖与零横向引用检查：扫描字节码常量池 UTF-8 项，确认 `core` 不反向引用 `surface2d`/`fx3d`，且 `surface2d` 与 `fx3d` 彼此零交叉引用；
 * 3. 单包聚合完整性检查：确认 `bundle.jar` 内嵌了全部子模块 JAR 与 `metadata.json`。
 */
val verifyModularArchitectureAndBundle by tasks.registering {
    group = "verification"
    dependsOn(
        assembleBundleJar,
        coreProject.tasks.named("check"),
        surface2dProject.tasks.named("check"),
        fx3dProject.tasks.named("check")
    )

    doLast {
        val coreJar = coreProject.tasks.named<Jar>("jarJar").get().archiveFile.get().asFile
        val s2dJar = surface2dProject.tasks.named<Jar>("jar").get().archiveFile.get().asFile
        val fx3dJar = fx3dProject.tasks.named<Jar>("jar").get().archiveFile.get().asFile
        val bundleJar = layout.buildDirectory.file("libs/epiphy-$modVersion-bundle.jar").get().asFile

        fun collectPackagesAndClassBytes(jarFile: File): Pair<Set<String>, Map<String, ByteArray>> {
            val pkgs = LinkedHashSet<String>()
            val classes = LinkedHashMap<String, ByteArray>()
            JarFile(jarFile).use { jf ->
                for (entry in jf.entries().asSequence()) {
                    if (entry.isDirectory || !entry.name.endsWith(".class") || entry.name == "module-info.class") continue
                    val slash = entry.name.lastIndexOf('/')
                    if (slash > 0) {
                        pkgs.add(entry.name.substring(0, slash))
                    }
                    val bos = ByteArrayOutputStream()
                    jf.getInputStream(entry).use { it.copyTo(bos) }
                    classes[entry.name] = bos.toByteArray()
                }
            }
            return pkgs to classes
        }

        val (corePkgs, coreClasses) = collectPackagesAndClassBytes(coreJar)
        val (s2dPkgs, s2dClasses) = collectPackagesAndClassBytes(s2dJar)
        val (fx3dPkgs, fx3dClasses) = collectPackagesAndClassBytes(fx3dJar)

        // 1. JPMS 零分裂包检查
        val splitCoreS2d = corePkgs.intersect(s2dPkgs)
        val splitCoreFx = corePkgs.intersect(fx3dPkgs)
        val splitS2dFx = s2dPkgs.intersect(fx3dPkgs)
        if (splitCoreS2d.isNotEmpty() || splitCoreFx.isNotEmpty() || splitS2dFx.isNotEmpty()) {
            throw GradleException(
                "FATAL JPMS Split-Package detected across modular JARs! " +
                    "core∩surface2d=$splitCoreS2d, core∩fx3d=$splitCoreFx, surface2d∩fx3d=$splitS2dFx"
            )
        }

        // 2. 跨模块单向依赖与零横向引用检查（扫描 class 字节流中的 UTF-8 内部类名描述符）
        fun assertNoForbiddenClassRef(moduleName: String, classes: Map<String, ByteArray>, forbiddenSubstrings: List<String>) {
            for ((clsName, raw) in classes) {
                val latin = String(raw, StandardCharsets.ISO_8859_1)
                for (forb in forbiddenSubstrings) {
                    if (latin.contains(forb)) {
                        throw GradleException(
                            "Architecture boundary violation in $moduleName ($clsName): forbidden reference to '$forb'!"
                        )
                    }
                }
            }
        }

        assertNoForbiddenClassRef("epiphy-core", coreClasses, listOf("dev/epiphy/surface2d/", "dev/epiphy/fx3d/"))
        assertNoForbiddenClassRef("epiphy-surface2d", s2dClasses, listOf("dev/epiphy/fx3d/"))
        assertNoForbiddenClassRef("epiphy-fx3d", fx3dClasses, listOf("dev/epiphy/surface2d/"))

        // 3. 聚合包完整性检查
        if (!bundleJar.isFile) throw GradleException("Bundle JAR was not created: ${bundleJar.absolutePath}")
        JarFile(bundleJar).use { bjf ->
            val requiredEntries = listOf(
                "META-INF/mods.toml",
                "META-INF/jarjar/metadata.json",
                "META-INF/jarjar/${s2dJar.name}",
                "META-INF/jarjar/${fx3dJar.name}",
                "META-INF/jarjar/mixinextras-forge-$mixinExtrasVersion.jar"
            )
            for (req in requiredEntries) {
                if (bjf.getJarEntry(req) == null) {
                    throw GradleException("Bundle JAR ${bundleJar.name} is missing required entry '$req'")
                }
            }
            val metaText = bjf.getInputStream(bjf.getJarEntry("META-INF/jarjar/metadata.json"))
                .bufferedReader(StandardCharsets.UTF_8).readText()
            if (!metaText.contains("\"epiphy-surface2d\"") || !metaText.contains("\"epiphy-fx3d\"")) {
                throw GradleException("Bundle metadata.json missing nested module declarations!")
            }
        }
    }
}

tasks.named("assemble") {
    dependsOn(assembleBundleJar)
}

tasks.named("check") {
    dependsOn(verifyModularArchitectureAndBundle)
}
