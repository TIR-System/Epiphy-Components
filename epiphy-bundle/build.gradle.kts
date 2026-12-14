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
evaluationDependsOn(":epiphy-worldops")

val apiProject = project(":epiphy-api")
val objectModelProject = project(":epiphy-object-model")
val coreProject = project(":epiphy-core")
val busProject = project(":epiphy-bus")
val surface2dProject = project(":epiphy-surface2d")
val fx3dProject = project(":epiphy-fx3d")
val audioProject = project(":epiphy-audio")
val worldOpsProject = project(":epiphy-worldops")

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
    description = "Assembles the single-file Jar-in-Jar bundle containing core-bus, epiphy-surface2d, epiphy-fx3d, epiphy-audio, epiphy-worldops, and mixinextras-forge."
    dependsOn(
        assembleCoreBusJar,
        assembleCoreLiteJar,
        surface2dProject.tasks.named("jar"),
        surface2dProject.tasks.named("reobfJar"),
        fx3dProject.tasks.named("jar"),
        fx3dProject.tasks.named("reobfJar"),
        audioProject.tasks.named("jar"),
        audioProject.tasks.named("reobfJar"),
        worldOpsProject.tasks.named("jar"),
        worldOpsProject.tasks.named("reobfJar")
    )

    val coreBusJarProvider = layout.buildDirectory.file("libs/epiphy-$modVersion-core-bus.jar")
    val s2dJarProvider = surface2dProject.tasks.named<Jar>("jar").flatMap { it.archiveFile }
    val fx3dJarProvider = fx3dProject.tasks.named<Jar>("jar").flatMap { it.archiveFile }
    val audioJarProvider = audioProject.tasks.named<Jar>("jar").flatMap { it.archiveFile }
    val worldOpsJarProvider = worldOpsProject.tasks.named<Jar>("jar").flatMap { it.archiveFile }

    inputs.files(coreBusJarProvider, s2dJarProvider, fx3dJarProvider, audioJarProvider, worldOpsJarProvider)
    inputs.property("modVersion", modVersion)
    inputs.property("mixinExtrasVersion", mixinExtrasVersion)

    val outJarFile = layout.buildDirectory.file("libs/epiphy-$modVersion-bundle.jar")
    outputs.file(outJarFile)

    doLast {
        val coreBusJar = coreBusJarProvider.get().asFile
        val s2dJar = s2dJarProvider.get().asFile
        val fx3dJar = fx3dJarProvider.get().asFile
        val audioJar = audioJarProvider.get().asFile
        val worldOpsJar = worldOpsJarProvider.get().asFile

        for (f in listOf(coreBusJar, s2dJar, fx3dJar, audioJar, worldOpsJar)) {
            if (!f.isFile) throw GradleException("Required input JAR missing for bundle assembly: ${f.absolutePath}")
        }

        val targetFile = outJarFile.get().asFile
        targetFile.parentFile.mkdirs()

        val s2dNestedName = "META-INF/jarjar/${s2dJar.name}"
        val fx3dNestedName = "META-INF/jarjar/${fx3dJar.name}"
        val audioNestedName = "META-INF/jarjar/${audioJar.name}"
        val worldOpsNestedName = "META-INF/jarjar/${worldOpsJar.name}"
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
                },
                {
                  "identifier": {
                    "group": "dev.epiphy",
                    "artifact": "epiphy-worldops"
                  },
                  "version": {
                    "range": "[$modVersion,)",
                    "artifactVersion": "$modVersion"
                  },
                  "path": "$worldOpsNestedName",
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
                    audioNestedName to audioJar,
                    worldOpsNestedName to worldOpsJar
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

// Inspect inherited declarations even when there is no class reference in a built jar.
val verifyModuleDependencies by tasks.registering {
    group = "verification"
    doLast {
        val violations = sortedSetOf<String>()
        val base = setOf(apiProject.path, coreProject.path)
        val withEom = base + objectModelProject.path
        for (owner in rootProject.subprojects.filter { it != project }) {
            val sources = owner.extensions.findByType(org.gradle.api.tasks.SourceSetContainer::class.java) ?: continue
            val allowed = when (owner) {
                apiProject, objectModelProject -> emptySet()
                coreProject -> setOf(apiProject.path, objectModelProject.path)
                busProject, worldOpsProject -> base
                else -> withEom
            }
            // Test suites can exercise multiple modules. A test configuration inherited
            // by production is still inspected through the production classpath.
            val tests = owner.extensions.findByType(org.gradle.testing.base.TestingExtension::class.java)
                ?.suites?.withType(org.gradle.api.plugins.jvm.JvmTestSuite::class.java)
                ?.map { it.sources.name }.orEmpty()
            for (source in sources.filter { it.name !in tests && it.name != "testFixtures" }) {
                val paths = listOf(source.compileClasspathConfigurationName,
                    source.runtimeClasspathConfigurationName, source.annotationProcessorConfigurationName)
                for (name in paths) {
                    val cfg = owner.configurations.getByName(name)
                    for (dep in cfg.allDependencies.withType(ProjectDependency::class.java)) {
                        if (dep.path != owner.path && dep.path !in allowed) {
                            violations.add("${owner.path}:$name -> ${dep.path}")
                        }
                    }
                }
            }
        }
        if (violations.isNotEmpty()) throw GradleException(
            "Production module boundary violation:\n" + violations.joinToString("\n"))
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
    dependsOn(verifyModuleDependencies)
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
        audioProject.tasks.named("check"),
        worldOpsProject.tasks.named("check")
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
        for (modProj in listOf(apiProject, objectModelProject, coreProject, busProject, surface2dProject, fx3dProject, audioProject, worldOpsProject)) {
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
        val worldOpsJar = worldOpsProject.tasks.named<Jar>("jar").get().archiveFile.get().asFile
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
        val (eomPkgs, eomClasses) = collectPackagesAndClassBytes(eomJar)
        val (corePkgs, coreClasses) = collectPackagesAndClassBytes(coreJar)
        val (busPkgs, busClasses) = collectPackagesAndClassBytes(busJar)
        val (s2dPkgs, s2dClasses) = collectPackagesAndClassBytes(s2dJar)
        val (fx3dPkgs, fx3dClasses) = collectPackagesAndClassBytes(fx3dJar)
        val (audioPkgs, audioClasses) = collectPackagesAndClassBytes(audioJar)
        val (worldOpsPkgs, worldOpsClasses) = collectPackagesAndClassBytes(worldOpsJar)

        // 0.5 非空基数自检（严防路径漂移或空构建产物导致模块边界守卫发生「0 行静默通过」）+ epiphy-api 薄契约纯度检查
        val minExpectedCounts = listOf(
            Triple("epiphy-api", apiClasses.size, 15),
            Triple("epiphy-object-model", eomClasses.size, 20),
            Triple("epiphy-core", coreClasses.size, 20),
            Triple("epiphy-bus", busClasses.size, 5),
            Triple("epiphy-surface2d", s2dClasses.size, 10),
            Triple("epiphy-fx3d", fx3dClasses.size, 8),
            Triple("epiphy-audio", audioClasses.size, 8),
            Triple("epiphy-worldops", worldOpsClasses.size, 6)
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

        // 1. JPMS 零分裂包检查（覆盖全 8 个代码模块；允许 epiphy-core 合法内嵌 epiphy-api 的契约包）
        val namedPkgs = listOf(
            "api" to apiPkgs,
            "object-model" to eomPkgs,
            "core" to corePkgs,
            "bus" to busPkgs,
            "surface2d" to s2dPkgs,
            "fx3d" to fx3dPkgs,
            "audio" to audioPkgs,
            "worldops" to worldOpsPkgs
        )
        for (i in namedPkgs.indices) {
            for (j in i + 1 until namedPkgs.size) {
                val n1 = namedPkgs[i].first
                val n2 = namedPkgs[j].first
                val overlap = namedPkgs[i].second.intersect(namedPkgs[j].second)
                if (overlap.isEmpty()) continue
                val embeddedSourceClasses = when (setOf(n1, n2)) {
                    setOf("api", "core") -> apiClasses
                    setOf("object-model", "core") -> eomClasses
                    else -> null
                }
                if (embeddedSourceClasses != null) {
                    val rogueCoreClasses = coreClasses.keys.filter { clsPath ->
                        val slash = clsPath.lastIndexOf('/')
                        val pkg = if (slash > 0) clsPath.substring(0, slash) else ""
                        pkg in overlap && clsPath !in embeddedSourceClasses
                    }
                    if (rogueCoreClasses.isNotEmpty()) {
                        throw GradleException(
                            "FATAL JPMS Split-Package: core added non-embedded classes into $n1/$n2 overlap $overlap: $rogueCoreClasses"
                        )
                    }
                    continue
                }
                throw GradleException(
                    "FATAL JPMS Split-Package detected between $n1 and $n2: $overlap"
                )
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
                "dev/epiphy/audio/",
                "dev/epiphy/worldops/"
            )
        )
        assertNoForbiddenClassRef(
            "epiphy-api",
            apiClasses,
            listOf(
                "dev/epiphy/objectmodel/",
                "dev/epiphy/core/",
                "dev/epiphy/bus/",
                "dev/epiphy/surface2d/",
                "dev/epiphy/fx3d/",
                "dev/epiphy/audio/",
                "dev/epiphy/worldops/"
            )
        )
        assertNoForbiddenClassRef("epiphy-core", coreClasses, listOf("dev/epiphy/bus/", "dev/epiphy/surface2d/", "dev/epiphy/fx3d/", "dev/epiphy/audio/", "dev/epiphy/worldops/"))
        assertNoForbiddenClassRef("epiphy-bus", busClasses, listOf("dev/epiphy/objectmodel/", "dev/epiphy/surface2d/", "dev/epiphy/fx3d/", "dev/epiphy/audio/", "dev/epiphy/worldops/"))
        assertNoForbiddenClassRef("epiphy-surface2d", s2dClasses, listOf("dev/epiphy/bus/", "dev/epiphy/fx3d/", "dev/epiphy/audio/", "dev/epiphy/worldops/"))
        assertNoForbiddenClassRef("epiphy-fx3d", fx3dClasses, listOf("dev/epiphy/bus/", "dev/epiphy/surface2d/", "dev/epiphy/audio/", "dev/epiphy/worldops/"))
        assertNoForbiddenClassRef("epiphy-audio", audioClasses, listOf("dev/epiphy/bus/", "dev/epiphy/surface2d/", "dev/epiphy/fx3d/", "dev/epiphy/worldops/"))
        assertNoForbiddenClassRef("epiphy-worldops", worldOpsClasses, listOf("dev/epiphy/objectmodel/", "dev/epiphy/bus/", "dev/epiphy/surface2d/", "dev/epiphy/fx3d/", "dev/epiphy/audio/"))

        // 2.5 反碎片化与单职责归属门禁：core 严禁重新长出音频类或地形批处理类；功能模块严禁绕过 NativeBlockTrackerService 直接调用 NativeSectionScanner
        val leakedAudioOrWorldOpsInCore = coreClasses.keys.filter {
            it !in apiClasses && it !in eomClasses && (
                it.contains("Audio", ignoreCase = true) ||
                    it.contains("SoundEngine") ||
                    it.contains("SoundManager") ||
                    it.contains("WorldOps", ignoreCase = true)
            )
        }
        if (leakedAudioOrWorldOpsInCore.isNotEmpty()) {
            throw GradleException("Anti-fragmentation violation: epiphy-core must not carry audio/worldops-domain classes, found: $leakedAudioOrWorldOpsInCore")
        }
        assertNoForbiddenClassRef("epiphy-surface2d (block-tracker)", s2dClasses, listOf("dev/epiphy/core/world/NativeSectionScanner"))
        assertNoForbiddenClassRef("epiphy-fx3d (block-tracker)", fx3dClasses, listOf("dev/epiphy/core/world/NativeSectionScanner"))
        assertNoForbiddenClassRef("epiphy-audio (block-tracker)", audioClasses, listOf("dev/epiphy/core/world/NativeSectionScanner"))
        assertNoForbiddenClassRef("epiphy-worldops (block-tracker)", worldOpsClasses, listOf("dev/epiphy/core/world/NativeSectionScanner"))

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
                "META-INF/jarjar/${worldOpsJar.name}",
                "META-INF/jarjar/mixinextras-forge-$mixinExtrasVersion.jar"
            )
            for (req in requiredEntries) {
                if (bjf.getJarEntry(req) == null) {
                    throw GradleException("Bundle JAR ${bundleJar.name} is missing required entry '$req'")
                }
            }
            val metaText = bjf.getInputStream(bjf.getJarEntry("META-INF/jarjar/metadata.json"))
                .bufferedReader(StandardCharsets.UTF_8).readText()
            if (!metaText.contains("\"epiphy-surface2d\"") || !metaText.contains("\"epiphy-fx3d\"") || !metaText.contains("\"epiphy-audio\"") || !metaText.contains("\"epiphy-worldops\"")) {
                throw GradleException("Bundle metadata.json missing nested module declarations!")
            }
        }

        // 5. 打包产物全量内部 ABI 字节码链接守卫（同时校验 bundleJar 与 coreLiteJar）
        data class ParsedClassMeta(
            val internalName: String,
            val superName: String?,
            val interfaces: List<String>,
            val methods: Set<String>,
            val fields: Set<String>,
            val methodRefs: List<Triple<String, String, String>>,
            val fieldRefs: List<Triple<String, String, String>>,
            val externalMethodRefs: List<Triple<String, String, String>>
        )

        fun parseClassMeta(bytes: ByteArray): ParsedClassMeta {
            val dis = java.io.DataInputStream(java.io.ByteArrayInputStream(bytes))
            val magic = dis.readInt()
            if (magic != 0xCAFEBABE.toInt()) {
                throw GradleException("Invalid classfile magic: 0x${Integer.toHexString(magic)}")
            }
            dis.readUnsignedShort() // minor
            dis.readUnsignedShort() // major
            val cpCount = dis.readUnsignedShort()
            val cpTags = IntArray(cpCount)
            val cpUtf8 = arrayOfNulls<String>(cpCount)
            val cpInt1 = IntArray(cpCount)
            val cpInt2 = IntArray(cpCount)
            var idx = 1
            while (idx < cpCount) {
                val tag = dis.readUnsignedByte()
                cpTags[idx] = tag
                when (tag) {
                    1 -> cpUtf8[idx] = dis.readUTF()
                    3, 4 -> dis.readInt()
                    5, 6 -> {
                        dis.readLong()
                        idx++
                    }
                    7, 8, 16, 19, 20 -> cpInt1[idx] = dis.readUnsignedShort()
                    9, 10, 11, 12, 17, 18 -> {
                        cpInt1[idx] = dis.readUnsignedShort()
                        cpInt2[idx] = dis.readUnsignedShort()
                    }
                    15 -> {
                        dis.readUnsignedByte()
                        dis.readUnsignedShort()
                    }
                    else -> throw GradleException("Unsupported constant pool tag $tag")
                }
                idx++
            }
            fun classNameAt(ci: Int): String = if (ci in 1 until cpCount) cpUtf8[cpInt1[ci]].orEmpty() else ""

            dis.readUnsignedShort() // accessFlags
            val thisClass = classNameAt(dis.readUnsignedShort())
            val superIdx = dis.readUnsignedShort()
            val superClass = if (superIdx == 0) null else classNameAt(superIdx)
            val ifaceCount = dis.readUnsignedShort()
            val ifaces = ArrayList<String>(ifaceCount)
            repeat(ifaceCount) { ifaces.add(classNameAt(dis.readUnsignedShort())) }

            fun skipAttrs() {
                val ac = dis.readUnsignedShort()
                repeat(ac) {
                    dis.readUnsignedShort()
                    val len = dis.readInt()
                    var rem = len.toLong()
                    while (rem > 0L) {
                        val skipped = dis.skip(rem)
                        if (skipped <= 0L) break
                        rem -= skipped
                    }
                }
            }

            val fCount = dis.readUnsignedShort()
            val fields = HashSet<String>(fCount * 2)
            repeat(fCount) {
                dis.readUnsignedShort()
                val fn = cpUtf8[dis.readUnsignedShort()].orEmpty()
                val fd = cpUtf8[dis.readUnsignedShort()].orEmpty()
                fields.add("$fn:$fd")
                skipAttrs()
            }
            val mCount = dis.readUnsignedShort()
            val methods = HashSet<String>(mCount * 2)
            repeat(mCount) {
                dis.readUnsignedShort()
                val mn = cpUtf8[dis.readUnsignedShort()].orEmpty()
                val md = cpUtf8[dis.readUnsignedShort()].orEmpty()
                methods.add("$mn$md")
                skipAttrs()
            }

            val mRefs = ArrayList<Triple<String, String, String>>()
            val fRefs = ArrayList<Triple<String, String, String>>()
            val extMRefs = ArrayList<Triple<String, String, String>>()
            for (i in 1 until cpCount) {
                val t = cpTags[i]
                if (t == 10 || t == 11 || t == 9) {
                    val owner = classNameAt(cpInt1[i])
                    val nat = cpInt2[i]
                    val name = cpUtf8[cpInt1[nat]].orEmpty()
                    val desc = cpUtf8[cpInt2[nat]].orEmpty()
                    if (!owner.startsWith("dev/epiphy/")) {
                        if (t == 10 || t == 11) extMRefs.add(Triple(owner, name, desc))
                        continue
                    }
                    if (t == 9) fRefs.add(Triple(owner, name, desc)) else mRefs.add(Triple(owner, name, desc))
                }
            }
            return ParsedClassMeta(thisClass, superClass, ifaces, methods, fields, mRefs, fRefs, extMRefs)
        }

        // 5.1 跨全模块字节码级反射白名单门禁
        val allowedReflectionClasses = setOf(
            "dev/epiphy/core/kernel/EomOptionalIntegration",
            "dev/epiphy/mixin/EpiphyMixinPlugin",
            "dev/epiphy/client/config/CoreEomPanelContributors",
            "dev/epiphy/compat/kubejs/EpiphyKubeJSPlugin",
            "dev/epiphy/compat/curios/CuriosCompatBridge",
            "dev/epiphy/bus/compat/kubejs/EpiphyBusKubeJSPlugin",
            "dev/epiphy/bus/audit/ForeignMixinAuditor",
            "dev/epiphy/objectmodel/weave/EomMixinPluginBase"
        )
        val reflectionViolations = ArrayList<String>()
        fun scanModuleReflection(modLabel: String, classMap: Map<String, ByteArray>) {
            for ((clsPath, raw) in classMap) {
                if (!clsPath.startsWith("dev/epiphy/")) continue
                val meta = parseClassMeta(raw)
                if (meta.internalName in allowedReflectionClasses ||
                    meta.internalName.startsWith("dev/epiphy/compat/") ||
                    meta.internalName.contains("/compat/")
                ) continue
                for ((owner, mName, mDesc) in meta.externalMethodRefs) {
                    val isReflect = owner.startsWith("java/lang/reflect/") ||
                        owner.startsWith("java/lang/invoke/MethodHandles") ||
                        mName == "setAccessible" ||
                        (owner == "java/lang/Class" && mName in setOf(
                            "forName", "getMethod", "getDeclaredMethod",
                            "getField", "getDeclaredField", "getDeclaredMethods", "getDeclaredFields"
                        ))
                    if (isReflect) {
                        reflectionViolations.add("$modLabel ($clsPath) -> $owner.$mName$mDesc")
                    }
                }
            }
        }
        scanModuleReflection("epiphy-api", apiClasses)
        scanModuleReflection("epiphy-object-model", eomClasses)
        scanModuleReflection("epiphy-core", coreClasses)
        scanModuleReflection("epiphy-bus", busClasses)
        scanModuleReflection("epiphy-surface2d", s2dClasses)
        scanModuleReflection("epiphy-fx3d", fx3dClasses)
        scanModuleReflection("epiphy-audio", audioClasses)
        scanModuleReflection("epiphy-worldops", worldOpsClasses)

        val objectMethods = setOf(
            "<init>()V", "toString()Ljava/lang/String;", "equals(Ljava/lang/Object;)Z",
            "hashCode()I", "getClass()Ljava/lang/Class;", "notify()V", "notifyAll()V",
            "wait()V", "wait(J)V", "wait(JI)V", "clone()Ljava/lang/Object;", "finalize()V"
        )
        fun hasJdkMember(extInternal: String, name: String, isField: Boolean): Boolean {
            if (!extInternal.startsWith("java/") && !extInternal.startsWith("javax/")) return false
            val cls = runCatching { Class.forName(extInternal.replace('/', '.'), false, ClassLoader.getSystemClassLoader()) }.getOrNull()
                ?: return false
            if (isField) {
                var c: Class<*>? = cls
                while (c != null) {
                    if (c.declaredFields.any { it.name == name }) return true
                    c = c.superclass
                }
                return false
            }
            if (name == "<init>" || name == "<clinit>") return name == "<clinit>" || cls.declaredConstructors.isNotEmpty()
            val q = ArrayDeque<Class<*>>()
            val seen = HashSet<Class<*>>()
            q.add(cls)
            while (q.isNotEmpty()) {
                val c = q.removeFirst()
                if (!seen.add(c)) continue
                if (c.declaredMethods.any { it.name == name }) return true
                c.superclass?.let { q.add(it) }
                c.interfaces.forEach { q.add(it) }
            }
            return false
        }

        fun verifyJarAbi(targetJar: File, minClassCount: Int): List<String> {
            val allClasses = LinkedHashMap<String, ParsedClassMeta>()
            fun collectFromStream(jarBytes: ByteArray) {
                java.util.jar.JarInputStream(java.io.ByteArrayInputStream(jarBytes)).use { jis ->
                    while (true) {
                        val entry = jis.nextJarEntry ?: break
                        if (entry.isDirectory) continue
                        val name = entry.name
                        if (name.startsWith("dev/epiphy/") && name.endsWith(".class")) {
                            val meta = parseClassMeta(jis.readBytes())
                            allClasses[meta.internalName] = meta
                        } else if (name.startsWith("META-INF/jarjar/epiphy-") && name.endsWith(".jar")) {
                            collectFromStream(jis.readBytes())
                        }
                    }
                }
            }
            collectFromStream(targetJar.readBytes())
            if (allClasses.size < minClassCount) {
                throw GradleException("ABI linkage guard scanned too few dev/epiphy classes in ${targetJar.name}: ${allClasses.size} (< $minClassCount)")
            }

            fun hasMemberInHierarchy(owner: String, name: String, desc: String, isField: Boolean): Boolean {
                val sig = if (isField) "$name:$desc" else "$name$desc"
                if (!isField && (name == "<init>" || name == "<clinit>")) {
                    if (!owner.startsWith("dev/epiphy/")) {
                        if (owner.startsWith("java/") || owner.startsWith("javax/")) {
                            return hasJdkMember(owner, name, false)
                        }
                        return true
                    }
                    val ownerMeta = allClasses[owner] ?: return false
                    return sig in ownerMeta.methods
                }
                val visited = HashSet<String>()
                val queue = ArrayDeque<String>()
                queue.add(owner)
                while (queue.isNotEmpty()) {
                    val cur = queue.removeFirst()
                    if (!visited.add(cur)) continue
                    if (cur == "java/lang/Object") {
                        if (!isField && sig in objectMethods) return true
                        continue
                    }
                    if (!cur.startsWith("dev/epiphy/")) {
                        // Forge/MC/Mojang/Mixins/KubeJS/ThirdParty 运行时重映射或未入包外部类允许交由外链加载器解析；JDK 标准库必须真实查实
                        if (cur.startsWith("java/") || cur.startsWith("javax/")) {
                            if (hasJdkMember(cur, name, isField)) return true
                            continue
                        }
                        return true
                    }
                    val meta = allClasses[cur] ?: return false
                    if (isField) {
                        if (sig in meta.fields) return true
                    } else {
                        if (sig in meta.methods) return true
                    }
                    meta.superName?.let { queue.add(it) }
                    meta.interfaces.forEach { queue.add(it) }
                }
                return false
            }

            val abiViolations = ArrayList<String>()
            for ((caller, meta) in allClasses) {
                for ((owner, name, desc) in meta.methodRefs) {
                    if (owner !in allClasses) {
                        abiViolations.add("$caller -> missing class $owner (for method $name$desc)")
                    } else if (!hasMemberInHierarchy(owner, name, desc, isField = false)) {
                        abiViolations.add("$caller -> NoSuchMethod: $owner.$name$desc")
                    }
                }
                for ((owner, name, desc) in meta.fieldRefs) {
                    if (owner !in allClasses) {
                        abiViolations.add("$caller -> missing class $owner (for field $name:$desc)")
                    } else if (!hasMemberInHierarchy(owner, name, desc, isField = true)) {
                        abiViolations.add("$caller -> NoSuchField: $owner.$name:$desc")
                    }
                }
            }
            return abiViolations
        }

        val allGateErrors = ArrayList<String>()
        if (reflectionViolations.isNotEmpty()) {
            allGateErrors.add(
                "Charter §1.3 bytecode reflection boundary violation(s):\n  - " +
                    reflectionViolations.joinToString("\n  - ")
            )
        }
        val bundleAbiViolations = verifyJarAbi(bundleJar, 100)
        if (bundleAbiViolations.isNotEmpty()) {
            allGateErrors.add(
                "Internal ABI linkage violation(s) in ${bundleJar.name} (${bundleAbiViolations.size}):\n  - " +
                    bundleAbiViolations.take(25).joinToString("\n  - ")
            )
        }
        val coreLiteAbiViolations = verifyJarAbi(coreLiteJar, 60)
        if (coreLiteAbiViolations.isNotEmpty()) {
            allGateErrors.add(
                "Internal ABI linkage violation(s) in ${coreLiteJar.name} (${coreLiteAbiViolations.size}):\n  - " +
                    coreLiteAbiViolations.take(25).joinToString("\n  - ")
            )
        }
        if (allGateErrors.isNotEmpty()) {
            throw GradleException(allGateErrors.joinToString("\n\n"))
        }
    }
}

tasks.named("assemble") {
    dependsOn(assembleStandaloneEomJar, assembleBundleJar, assembleCoreBusJar, assembleCoreLiteJar)
}

tasks.named("check") {
    dependsOn(verifyModularArchitectureAndBundle)
}
