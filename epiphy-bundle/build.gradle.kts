// 许可证声明 (License): 本文件适用 RAL-1.6 (Reciprocal Attribution License 1.6 / 相互开源署名许可证 1.6)
import org.gradle.api.GradleException
import org.gradle.api.artifacts.ProjectDependency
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

evaluationDependsOn(":epiphy-api")
evaluationDependsOn(":epiphy-object-model")
evaluationDependsOn(":epiphy-core")
evaluationDependsOn(":epiphy-bus")
evaluationDependsOn(":epiphy-surface2d")
evaluationDependsOn(":epiphy-fx3d")
evaluationDependsOn(":epiphy-audio")

val apiProject = project(":epiphy-api")
val objectModelProject = project(":epiphy-object-model")
val coreProject = project(":epiphy-core")
val busProject = project(":epiphy-bus")
val surface2dProject = project(":epiphy-surface2d")
val fx3dProject = project(":epiphy-fx3d")
val audioProject = project(":epiphy-audio")

/**
 * 0. 导出独立纯 Java 17 零前置库产物 `epiphy-<version>-object-model.jar`：
 *    - 零 Kotlin 标准库依赖、零 `epiphy-api/core/bus` 子工程依赖，可作为通用受管对象模型前置库独立分发。
 */
val assembleStandaloneEomJar by tasks.registering {
    group = "build"
    description = "Produces the standalone pure-Java 17 epiphy-object-model prerequisite JAR."
    dependsOn(objectModelProject.tasks.named("jar"))

    val eomJarProvider = objectModelProject.tasks.named<Jar>("jar").flatMap { it.archiveFile }
    inputs.file(eomJarProvider)
    inputs.property("modVersion", modVersion)

    val outJarFile = layout.buildDirectory.file("libs/epiphy-$modVersion-object-model.jar")
    outputs.file(outJarFile)

    doLast {
        val src = eomJarProvider.get().asFile
        if (!src.isFile) throw GradleException("Missing epiphy-object-model jar: ${src.absolutePath}")
        val dst = outJarFile.get().asFile
        dst.parentFile.mkdirs()
        src.copyTo(dst, overwrite = true)
    }
}

/**
 * 1. 构建极简底座 `epiphy-<version>-core-lite.jar`：
 *    - 不包含且不外借 `epiphy-bus` 控制总线（与 `core-bus` 共用 `modId = "epiphy"` 互斥）；
 *    - 引导期自动落入 `LitePassthroughControlBus` 直通桩（无权限阀治理、默认开放 `EpiphyNative.get*`）。
 */
val assembleCoreLiteJar by tasks.registering {
    group = "build"
    description = "Produces the minimal core-lite JAR (epiphy-core without epiphy-bus)."
    dependsOn(
        coreProject.tasks.named("jarJar"),
        coreProject.tasks.named("reobfJarJar")
    )

    val coreAllJarProvider = coreProject.tasks.named<Jar>("jarJar").flatMap { it.archiveFile }
    inputs.file(coreAllJarProvider)
    inputs.property("modVersion", modVersion)

    val outJarFile = layout.buildDirectory.file("libs/epiphy-$modVersion-core-lite.jar")
    outputs.file(outJarFile)

    doLast {
        val src = coreAllJarProvider.get().asFile
        if (!src.isFile) throw GradleException("Missing epiphy-core jarJar: ${src.absolutePath}")
        val dst = outJarFile.get().asFile
        dst.parentFile.mkdirs()
        src.copyTo(dst, overwrite = true)
    }
}

/**
 * 2. 构建标准受控底座 `epiphy-<version>-core-bus.jar`：
 *    - 开发期 `epiphy-core` 与 `epiphy-bus` 作为两个独立子项目分开编译；
 *    - 发行期在此嵌合为单一标准底座 JAR，引导期由同 ClassLoader 内部闭环完成 `claimKernelBridge()` 单次认领。
 */
val assembleCoreBusJar by tasks.registering {
    group = "build"
    description = "Fuses reobfuscated epiphy-core and epiphy-bus into the governed core-bus base JAR."
    dependsOn(
        coreProject.tasks.named("jarJar"),
        coreProject.tasks.named("reobfJarJar"),
        busProject.tasks.named("jar"),
        busProject.tasks.named("reobfJar")
    )

    val coreAllJarProvider = coreProject.tasks.named<Jar>("jarJar").flatMap { it.archiveFile }
    val busJarProvider = busProject.tasks.named<Jar>("jar").flatMap { it.archiveFile }

    inputs.files(coreAllJarProvider, busJarProvider)
    inputs.property("modVersion", modVersion)

    val outJarFile = layout.buildDirectory.file("libs/epiphy-$modVersion-core-bus.jar")
    outputs.file(outJarFile)

    doLast {
        val coreAllJar = coreAllJarProvider.get().asFile
        val busJar = busJarProvider.get().asFile
        for (f in listOf(coreAllJar, busJar)) {
            if (!f.isFile) throw GradleException("Required input JAR missing for core-bus fusion: ${f.absolutePath}")
        }

        val dst = outJarFile.get().asFile
        dst.parentFile.mkdirs()

        val seenEntries = HashSet<String>()
        val mergedKubeJsPlugins = LinkedHashSet<String>()
        for (srcJar in listOf(coreAllJar, busJar)) {
            JarFile(srcJar).use { jf ->
                val pEntry = jf.getJarEntry("kubejs.plugins.txt")
                if (pEntry != null) {
                    jf.getInputStream(pEntry).bufferedReader(StandardCharsets.UTF_8).readLines()
                        .map { it.trim() }
                        .filter { it.isNotEmpty() && !it.startsWith("#") }
                        .forEach { mergedKubeJsPlugins.add(it) }
                }
            }
        }

        JarOutputStream(dst.outputStream().buffered()).use { jos ->
            JarFile(coreAllJar).use { coreJf ->
                for (entry in coreJf.entries().asSequence()) {
                    if (entry.name == "kubejs.plugins.txt") continue
                    if (!seenEntries.add(entry.name)) continue
                    val copy = JarEntry(entry.name)
                    copy.time = entry.time
                    jos.putNextEntry(copy)
                    if (!entry.isDirectory) {
                        coreJf.getInputStream(entry).use { it.copyTo(jos) }
                    }
                    jos.closeEntry()
                }
            }
            JarFile(busJar).use { busJf ->
                for (entry in busJf.entries().asSequence()) {
                    if (entry.name == "META-INF/MANIFEST.MF" || entry.name == "kubejs.plugins.txt") continue
                    if (!seenEntries.add(entry.name)) continue
                    val copy = JarEntry(entry.name)
                    copy.time = entry.time
                    jos.putNextEntry(copy)
                    if (!entry.isDirectory) {
                        busJf.getInputStream(entry).use { it.copyTo(jos) }
                    }
                    jos.closeEntry()
                }
            }
            if (mergedKubeJsPlugins.isNotEmpty()) {
                val pluginsEntry = JarEntry("kubejs.plugins.txt")
                jos.putNextEntry(pluginsEntry)
                jos.write((mergedKubeJsPlugins.joinToString("\n") + "\n").toByteArray(StandardCharsets.UTF_8))
                jos.closeEntry()
            }
        }
    }
}

/**
 * 3. 构建基于 Forge 1.20.1 原生 Jar-in-Jar 机制的单包全量聚合发行产物（`epiphy-<version>-bundle.jar`）：
 *    - 以嵌合受控底座 `core-bus` 作为外层宿主模组 JAR；
 *    - 将已重映射的独立模块 `epiphy-surface2d`、`epiphy-fx3d`、`epiphy-audio` 与 `mixinextras-forge` 嵌入 `META-INF/jarjar/` 并注册进 `META-INF/jarjar/metadata.json`。
 */
val assembleBundleJar by tasks.registering {
    group = "build"
    description = "Assembles the single-file Jar-in-Jar bundle containing core-bus, epiphy-surface2d, epiphy-fx3d, epiphy-audio, and mixinextras-forge."
    dependsOn(
        assembleCoreBusJar,
        assembleCoreLiteJar,
        surface2dProject.tasks.named("jar"),
        surface2dProject.tasks.named("reobfJar"),
        fx3dProject.tasks.named("jar"),
        fx3dProject.tasks.named("reobfJar"),
        audioProject.tasks.named("jar"),
        audioProject.tasks.named("reobfJar")
    )

    val coreBusJarProvider = layout.buildDirectory.file("libs/epiphy-$modVersion-core-bus.jar")
    val s2dJarProvider = surface2dProject.tasks.named<Jar>("jar").flatMap { it.archiveFile }
    val fx3dJarProvider = fx3dProject.tasks.named<Jar>("jar").flatMap { it.archiveFile }
    val audioJarProvider = audioProject.tasks.named<Jar>("jar").flatMap { it.archiveFile }

    inputs.files(coreBusJarProvider, s2dJarProvider, fx3dJarProvider, audioJarProvider)
    inputs.property("modVersion", modVersion)
    inputs.property("mixinExtrasVersion", mixinExtrasVersion)

    val outJarFile = layout.buildDirectory.file("libs/epiphy-$modVersion-bundle.jar")
    outputs.file(outJarFile)

    doLast {
        val coreBusJar = coreBusJarProvider.get().asFile
        val s2dJar = s2dJarProvider.get().asFile
        val fx3dJar = fx3dJarProvider.get().asFile
        val audioJar = audioJarProvider.get().asFile

        for (f in listOf(coreBusJar, s2dJar, fx3dJar, audioJar)) {
            if (!f.isFile) throw GradleException("Required input JAR missing for bundle assembly: ${f.absolutePath}")
        }

        val targetFile = outJarFile.get().asFile
        targetFile.parentFile.mkdirs()

        val s2dNestedName = "META-INF/jarjar/${s2dJar.name}"
        val fx3dNestedName = "META-INF/jarjar/${fx3dJar.name}"
        val audioNestedName = "META-INF/jarjar/${audioJar.name}"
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
                },
                {
                  "identifier": {
                    "group": "dev.epiphy",
                    "artifact": "epiphy-audio"
                  },
                  "version": {
                    "range": "[$modVersion,)",
                    "artifactVersion": "$modVersion"
                  },
                  "path": "$audioNestedName",
                  "isObfuscated": true
                }
              ]
            }
        """.trimIndent() + "\n"

        JarFile(coreBusJar).use { srcJf ->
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

                for ((nestedPath, nestedFile) in listOf(
                    s2dNestedName to s2dJar,
                    fx3dNestedName to fx3dJar,
                    audioNestedName to audioJar
                )) {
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
 * 跨模块架构隔离、编译依赖倒置与 `core-bus` / `core-lite` / `bundle` 门禁：
 * 1. Gradle 层依赖倒置检查：禁止使用 `api(...)` 传递泄漏内部项目依赖，强制 `epiphy-core` 不依赖 `epiphy-bus`/`surface2d`/`fx3d`；
 * 2. JPMS 零分裂包检查：确保 `core`、`bus`、`surface2d`、`fx3d` 任意两个模块不包含同名 Java 包；
 * 3. 字节码单向依赖与零横向引用检查：`core` 零引用 `bus/surface2d/fx3d`，`surface2d` 与 `fx3d` 零引用 `bus` 且彼此零交叉引用；
 * 4. 产物完整性检查：确认 `core-lite` 不含任何 `dev/epiphy/bus/` 类，而 `core-bus` 与 `bundle` 完整包含嵌合总线与子模块。
 */
val verifyModularArchitectureAndBundle by tasks.registering {
    group = "verification"
    dependsOn(
        assembleStandaloneEomJar,
        assembleBundleJar,
        assembleCoreBusJar,
        assembleCoreLiteJar,
        apiProject.tasks.named("check"),
        apiProject.tasks.named("jar"),
        objectModelProject.tasks.named("check"),
        objectModelProject.tasks.named("jar"),
        coreProject.tasks.named("check"),
        busProject.tasks.named("check"),
        surface2dProject.tasks.named("check"),
        fx3dProject.tasks.named("check"),
        audioProject.tasks.named("check")
    )

    doLast {
        // 0. Gradle 配置级依赖倒置与 EOM 零前置门禁
        val eomProjDeps = objectModelProject.configurations
            .flatMap { cfg -> cfg.dependencies.withType(ProjectDependency::class.java).map { "${cfg.name}->${it.dependencyProject.path}" } }
        if (eomProjDeps.isNotEmpty()) {
            throw GradleException("Zero-prerequisite violation: :epiphy-object-model must have zero subproject dependencies (even in tests), found: $eomProjDeps")
        }
        if (objectModelProject.plugins.hasPlugin("org.jetbrains.kotlin.jvm")) {
            throw GradleException("Pure-Java violation: :epiphy-object-model must remain pure Java 17 without kotlin(\"jvm\") plugin!")
        }
        val busMainProjDeps = busProject.configurations
            .filter { !it.name.contains("test", ignoreCase = true) }
            .flatMap { cfg -> cfg.dependencies.withType(ProjectDependency::class.java).map { "${cfg.name}->${it.dependencyProject.path}" } }
        if (busMainProjDeps.any { it.endsWith("->:epiphy-object-model") }) {
            throw GradleException("Optional-integration violation: :epiphy-bus main/compat must bridge to EOM optionally without hard compile dependency, found: $busMainProjDeps")
        }

        val coreDeps = coreProject.configurations
            .filter { !it.name.contains("test", ignoreCase = true) }
            .flatMap { cfg -> cfg.dependencies.withType(ProjectDependency::class.java).map { "${cfg.name}->${it.dependencyProject.path}" } }
        val forbiddenCoreProjDeps = coreDeps.filter { !it.endsWith("->:epiphy-api") && !it.endsWith("->:epiphy-object-model") }
        if (forbiddenCoreProjDeps.isNotEmpty()) {
            throw GradleException("Dependency inversion violation: :epiphy-core must only reference :epiphy-api or :epiphy-object-model, found: $forbiddenCoreProjDeps")
        }
        val apiProjDeps = apiProject.configurations
            .filter { !it.name.contains("test", ignoreCase = true) }
            .flatMap { cfg -> cfg.dependencies.withType(ProjectDependency::class.java).map { "${cfg.name}->${it.dependencyProject.path}" } }
        if (apiProjDeps.isNotEmpty()) {
            throw GradleException("Thin-contract violation: :epiphy-api must have zero subproject dependencies, found: $apiProjDeps")
        }
        for (modProj in listOf(apiProject, objectModelProject, coreProject, busProject, surface2dProject, fx3dProject, audioProject)) {
            val apiCfg = modProj.configurations.findByName("api")
            val leakedApiDeps = apiCfg?.dependencies
                ?.map { "${it.group}:${it.name}" }
                // Kotlin Gradle Plugin 默认向 api 配置注入 kotlin-stdlib，其余任何第三方库或子工程严禁经 api(...) 传递暴露
                ?.filter { !it.startsWith("org.jetbrains.kotlin:kotlin-stdlib") }
                .orEmpty()
            if (leakedApiDeps.isNotEmpty()) {
                throw GradleException("Dependency encapsulation violation in ${modProj.path}: 'api(...)' configuration must not expose dependencies, found $leakedApiDeps")
            }
        }

        val apiJar = apiProject.tasks.named<Jar>("jar").get().archiveFile.get().asFile
        val eomJar = objectModelProject.tasks.named<Jar>("jar").get().archiveFile.get().asFile
        val coreJar = coreProject.tasks.named<Jar>("jarJar").get().archiveFile.get().asFile
        val busJar = busProject.tasks.named<Jar>("jar").get().archiveFile.get().asFile
        val s2dJar = surface2dProject.tasks.named<Jar>("jar").get().archiveFile.get().asFile
        val fx3dJar = fx3dProject.tasks.named<Jar>("jar").get().archiveFile.get().asFile
        val audioJar = audioProject.tasks.named<Jar>("jar").get().archiveFile.get().asFile
        val standaloneEomJar = layout.buildDirectory.file("libs/epiphy-$modVersion-object-model.jar").get().asFile
        val coreLiteJar = layout.buildDirectory.file("libs/epiphy-$modVersion-core-lite.jar").get().asFile
        val coreBusJar = layout.buildDirectory.file("libs/epiphy-$modVersion-core-bus.jar").get().asFile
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

        val (apiPkgs, apiClasses) = collectPackagesAndClassBytes(apiJar)
        val (_, eomClasses) = collectPackagesAndClassBytes(eomJar)
        val (corePkgs, coreClasses) = collectPackagesAndClassBytes(coreJar)
        val (busPkgs, busClasses) = collectPackagesAndClassBytes(busJar)
        val (s2dPkgs, s2dClasses) = collectPackagesAndClassBytes(s2dJar)
        val (fx3dPkgs, fx3dClasses) = collectPackagesAndClassBytes(fx3dJar)
        val (audioPkgs, audioClasses) = collectPackagesAndClassBytes(audioJar)

        // 0.5 非空基数自检（严防路径漂移或空构建产物导致模块边界守卫发生「0 行静默通过」）+ epiphy-api 薄契约纯度检查
        val minExpectedCounts = listOf(
            Triple("epiphy-api", apiClasses.size, 15),
            Triple("epiphy-object-model", eomClasses.size, 20),
            Triple("epiphy-core", coreClasses.size, 20),
            Triple("epiphy-bus", busClasses.size, 5),
            Triple("epiphy-surface2d", s2dClasses.size, 10),
            Triple("epiphy-fx3d", fx3dClasses.size, 8),
            Triple("epiphy-audio", audioClasses.size, 8)
        )
        for ((modName, actualCount, minCount) in minExpectedCounts) {
            if (actualCount < minCount) {
                throw GradleException(
                    "Non-empty boundary guard failed for $modName: scanned only $actualCount classes (expected >= $minCount). Guard refuses silent pass on empty/truncated artifact."
                )
            }
        }
        if (apiPkgs.isEmpty() || apiClasses.keys.any { it.startsWith("dev/epiphy/objectmodel/") || it.contains("EomPlanCompiler") }) {
            throw GradleException(
                "Thin-contract violation: epiphy-api.jar must remain a thin contract without EOM compiler implementations!"
            )
        }

        // 1. JPMS 零分裂包检查
        val namedPkgs = listOf(
            "core" to corePkgs,
            "bus" to busPkgs,
            "surface2d" to s2dPkgs,
            "fx3d" to fx3dPkgs,
            "audio" to audioPkgs
        )
        for (i in namedPkgs.indices) {
            for (j in i + 1 until namedPkgs.size) {
                val overlap = namedPkgs[i].second.intersect(namedPkgs[j].second)
                if (overlap.isNotEmpty()) {
                    throw GradleException(
                        "FATAL JPMS Split-Package detected between ${namedPkgs[i].first} and ${namedPkgs[j].first}: $overlap"
                    )
                }
            }
        }

        // 2. 跨模块单向依赖与零横向引用检查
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

        if (!standaloneEomJar.isFile) throw GradleException("Standalone EOM JAR missing: ${standaloneEomJar.absolutePath}")
        assertNoForbiddenClassRef(
            "epiphy-object-model",
            eomClasses,
            listOf(
                "kotlin/",
                "kotlinx/",
                "dev/epiphy/api/",
                "dev/epiphy/core/",
                "dev/epiphy/bus/",
                "dev/epiphy/surface2d/",
                "dev/epiphy/fx3d/",
                "dev/epiphy/audio/"
            )
        )
        assertNoForbiddenClassRef("epiphy-api", apiClasses, listOf("dev/epiphy/objectmodel/", "dev/epiphy/core/", "dev/epiphy/bus/"))
        assertNoForbiddenClassRef("epiphy-core", coreClasses, listOf("dev/epiphy/bus/", "dev/epiphy/surface2d/", "dev/epiphy/fx3d/", "dev/epiphy/audio/"))
        assertNoForbiddenClassRef("epiphy-bus", busClasses, listOf("dev/epiphy/objectmodel/", "dev/epiphy/surface2d/", "dev/epiphy/fx3d/", "dev/epiphy/audio/"))
        assertNoForbiddenClassRef("epiphy-surface2d", s2dClasses, listOf("dev/epiphy/bus/", "dev/epiphy/fx3d/", "dev/epiphy/audio/"))
        assertNoForbiddenClassRef("epiphy-fx3d", fx3dClasses, listOf("dev/epiphy/bus/", "dev/epiphy/surface2d/", "dev/epiphy/audio/"))
        assertNoForbiddenClassRef("epiphy-audio", audioClasses, listOf("dev/epiphy/bus/", "dev/epiphy/surface2d/", "dev/epiphy/fx3d/"))

        // 2.5 反碎片化与单职责归属门禁：core 严禁重新长出音频类或地形批处理类；功能模块严禁绕过 NativeBlockTrackerService 直接调用 NativeSectionScanner
        val leakedAudioInCore = coreClasses.keys.filter {
            it.contains("Audio", ignoreCase = true) || it.contains("SoundEngine") || it.contains("SoundManager")
        }
        if (leakedAudioInCore.isNotEmpty()) {
            throw GradleException("Anti-fragmentation violation: epiphy-core must not carry audio-domain classes (owned by :epiphy-audio), found: $leakedAudioInCore")
        }
        assertNoForbiddenClassRef("epiphy-surface2d (block-tracker)", s2dClasses, listOf("dev/epiphy/core/world/NativeSectionScanner"))
        assertNoForbiddenClassRef("epiphy-fx3d (block-tracker)", fx3dClasses, listOf("dev/epiphy/core/world/NativeSectionScanner"))
        assertNoForbiddenClassRef("epiphy-audio (block-tracker)", audioClasses, listOf("dev/epiphy/core/world/NativeSectionScanner"))

        // 3. core-lite 纯净性检查（严禁混入或外借 epiphy-bus）
        if (!coreLiteJar.isFile) throw GradleException("core-lite JAR missing: ${coreLiteJar.absolutePath}")
        JarFile(coreLiteJar).use { ljf ->
            val leakedBus = ljf.entries().asSequence()
                .map { it.name }
                .filter { it.startsWith("dev/epiphy/bus/") || it == "META-INF/services/dev.epiphy.core.kernel.BusBootstrapHook" }
                .toList()
            if (leakedBus.isNotEmpty()) {
                throw GradleException("core-lite JAR must not contain epiphy-bus classes or bootstrap SPI, found: $leakedBus")
            }
        }

        // 4. core-bus 与 bundle 嵌合完整性检查
        for (governedJar in listOf(coreBusJar, bundleJar)) {
            if (!governedJar.isFile) throw GradleException("Governed JAR missing: ${governedJar.absolutePath}")
            JarFile(governedJar).use { gjf ->
                for (req in listOf(
                    "META-INF/mods.toml",
                    "dev/epiphy/bus/EpiphyBusBootstrap.class",
                    "META-INF/services/dev.epiphy.core.kernel.BusBootstrapHook"
                )) {
                    if (gjf.getJarEntry(req) == null) {
                        throw GradleException("Governed JAR ${governedJar.name} is missing required entry '$req'")
                    }
                }
            }
        }

        JarFile(bundleJar).use { bjf ->
            val requiredEntries = listOf(
                "META-INF/jarjar/metadata.json",
                "META-INF/jarjar/${s2dJar.name}",
                "META-INF/jarjar/${fx3dJar.name}",
                "META-INF/jarjar/${audioJar.name}",
                "META-INF/jarjar/mixinextras-forge-$mixinExtrasVersion.jar"
            )
            for (req in requiredEntries) {
                if (bjf.getJarEntry(req) == null) {
                    throw GradleException("Bundle JAR ${bundleJar.name} is missing required entry '$req'")
                }
            }
            val metaText = bjf.getInputStream(bjf.getJarEntry("META-INF/jarjar/metadata.json"))
                .bufferedReader(StandardCharsets.UTF_8).readText()
            if (!metaText.contains("\"epiphy-surface2d\"") || !metaText.contains("\"epiphy-fx3d\"") || !metaText.contains("\"epiphy-audio\"")) {
                throw GradleException("Bundle metadata.json missing nested module declarations!")
            }
        }
    }
}

tasks.named("assemble") {
    dependsOn(assembleStandaloneEomJar, assembleBundleJar, assembleCoreBusJar, assembleCoreLiteJar)
}

tasks.named("check") {
    dependsOn(verifyModularArchitectureAndBundle)
}
