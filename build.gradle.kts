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

// 显式安装本地 Git 提交前门禁钩子（与常规构建解耦，委托 tools/EpiphyCommitGate.java install-hooks 检查全作用域生效 core.hooksPath，防止静默覆盖本地或全局继承配置）。
val installGitHooks by tasks.registering {
    group = "build setup"
    description = "Configure local core.hooksPath=.githooks without silently overwriting existing local/global/system hook managers."
    doLast {
        val forceOverride = providers.gradleProperty("forceHooksPath").orNull?.toBooleanStrictOrNull() == true
        val cmd = mutableListOf(
            File(System.getProperty("java.home"), "bin/java").absolutePath,
            "-Dfile.encoding=UTF-8",
            rootDir.resolve("tools/EpiphyCommitGate.java").absolutePath,
            "install-hooks",
            "--repo",
            rootDir.absolutePath
        )
        if (forceOverride) {
            cmd.add("--force")
        }
        val proc = ProcessBuilder(cmd)
            .directory(rootDir)
            .redirectErrorStream(true)
            .start()
        val out = proc.inputStream.bufferedReader(Charsets.UTF_8).readText().trim()
        val exit = proc.waitFor()
        if (out.isNotEmpty()) {
            println(out)
        }
        if (exit != 0) {
            throw GradleException(out.ifEmpty { "EpiphyCommitGate install-hooks failed with exit code $exit" })
        }
    }
}

val gateControls by tasks.registering(Exec::class) {
    group = "verification"
    workingDir(rootDir)
    inputs.files("tools/GateControls.java", "tools/EpiphyCommitGate.java")
    val stamp = layout.buildDirectory.file("verification/gate-controls.ok")
    outputs.file(stamp)
    commandLine(File(System.getProperty("java.home"), "bin/java"), "-Dfile.encoding=UTF-8", "tools/GateControls.java")
    doLast {
        stamp.get().asFile.apply { parentFile.mkdirs(); writeText("passed") }
    }
}

project(":epiphy-core") {
    tasks.matching { it.name == "check" }.configureEach { dependsOn(gateControls) }
}

tasks.register("auditBehavior") {
    group = "verification"
    description = "Run open behavioral contracts with --continue to see independent failures."
    dependsOn(
        ":epiphy-object-model:auditTopologyPlan",
        ":epiphy-object-model:auditStageAArbitration",
        ":epiphy-fx3d:auditWindowFallback",
        ":epiphy-surface2d:auditSurfaceWindowFallback",
        ":epiphy-audio:auditAudioReplacement",
        ":epiphy-audio:auditAudioIdentifiers",
        ":epiphy-surface2d:auditDraftCopySafety",
        ":epiphy-worldops:auditStructureBudget",
        ":epiphy-worldops:auditUndoAdmission",
        ":epiphy-worldops:auditKernelWriteContract",
        ":epiphy-worldops:auditSchedulerCompletion"
    )
}
