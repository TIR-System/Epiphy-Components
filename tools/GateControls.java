import java.nio.file.*;
import java.util.*;
import javax.tools.ToolProvider;

/** Run against a private index and real Git blobs. Does not touch the developer's index. */
public class GateControls {
    static Path root;
    static int failures;
    static java.lang.reflect.Method gateExecuteCli;
    static void runMidVerifyMutationProbe(String label, String mutatedContent, String... gateArgs) throws Exception {
        System.out.println(label);
        var pb = new ProcessBuilder(gateArgs).directory(root.toFile()).redirectErrorStream(true);
        pb.environment().keySet().removeIf(k -> k.startsWith("GIT_"));
        pb.environment().put("EPIPHY_GATE_MID_VERIFY_HANDSHAKE", "stdio");
        var child = pb.start();
        var timedOut = new java.util.concurrent.atomic.AtomicBoolean(false);
        Thread watchdog = new Thread(() -> {
            try {
                if (!child.waitFor(60, java.util.concurrent.TimeUnit.SECONDS)) {
                    timedOut.set(true);
                    child.destroyForcibly();
                }
            } catch (InterruptedException ignored) {
            }
        }, "gate-handshake-watchdog");
        watchdog.setDaemon(true);
        watchdog.start();
        var logBuf = new StringBuilder();
        boolean reachedHandshake = false;
        try (var reader = new java.io.BufferedReader(
                 new java.io.InputStreamReader(child.getInputStream(), java.nio.charset.StandardCharsets.UTF_8));
             var childIn = child.getOutputStream()) {
            String line;
            while ((line = reader.readLine()) != null) {
                logBuf.append(line).append('\n');
                if (line.contains("[EPIPHY_GATE_SYNC] READY_FOR_MUTATION")) {
                    reachedHandshake = true;
                    write("README.md", mutatedContent);
                    childIn.write('\n');
                    childIn.flush();
                    childIn.close();
                    break;
                }
            }
            while ((line = reader.readLine()) != null) {
                logBuf.append(line).append('\n');
            }
        }
        int exitCode = child.waitFor();
        watchdog.interrupt();
        String fullLog = logBuf.toString();
        if (timedOut.get()) {
            failures++;
            System.err.println("FAILED [ENV/TIMEOUT] " + label
                + ": subprocess exceeded 60s environment safety watchdog (reachedHandshake=" + reachedHandshake + "). Log:\n" + fullLog);
            return;
        }
        if (!reachedHandshake) {
            failures++;
            System.err.println("FAILED [PROTOCOL/ENV] " + label
                + ": subprocess exited (code=" + exitCode + ") before emitting mid-verify handshake frame. Log:\n" + fullLog);
            return;
        }
        if (exitCode == 0 || !fullLog.contains("changed during verification")) {
            failures++;
            System.err.println("FAILED [CONTRACT] " + label
                + ": mid-verification file mutation was not rejected after handshake (exit=" + exitCode + "). Log:\n" + fullLog);
        }
    }
    static String runWithEnv(Map<String, String> extraEnv, boolean success, String expected, String... args) throws Exception {
        var pb = new ProcessBuilder(args).directory(root.toFile()).redirectErrorStream(true);
        pb.environment().keySet().removeIf(k -> k.startsWith("GIT_"));
        pb.environment().putAll(extraEnv);
        var child = pb.start();
        String log = new String(child.getInputStream().readAllBytes(), java.nio.charset.StandardCharsets.UTF_8);
        int code = child.waitFor();
        if (code != (success ? 0 : 1) || !log.contains(expected)) {
            failures++;
            System.err.println("FAILED " + expected + " exit=" + code + " " + log);
        }
        return log;
    }
    static String run(boolean success, String expected, String... args) throws Exception {
        return runWithEnv(Map.of(), success, expected, args);
    }
    static void git(String... args) throws Exception {
        var command = new ArrayList<>(List.of("git"));
        command.addAll(List.of(args));
        run(true, "", command.toArray(String[]::new));
    }
    static void write(String path, String contents) throws Exception {
        Files.createDirectories(root.resolve(path).getParent());
        Files.writeString(root.resolve(path), contents);
    }
    static void record(String scenario, String expected, String... extra) throws Exception {
        System.out.println(scenario);
        var command = new ArrayList<>(List.of("record", "--repo", root.toString(),
            "--ai","GateControls / IsolatedFixture","--role","Gate control verification",
            "--changes","Exercise an isolated staged snapshot","--removed","See test diff",
            "--unfinished","No product changes","--doc-impact","Fixture for reference integrity",
            "--verification","Isolated controls against the real Git index"));
        command.addAll(List.of(extra));
        var outBuf = new java.io.ByteArrayOutputStream();
        var ps = new java.io.PrintStream(outBuf, true, java.nio.charset.StandardCharsets.UTF_8);
        var prevOut = System.out;
        var prevErr = System.err;
        int code;
        try {
            System.setOut(ps);
            System.setErr(ps);
            code = (Integer) gateExecuteCli.invoke(null, (Object) command.toArray(String[]::new));
        } finally {
            System.setOut(prevOut);
            System.setErr(prevErr);
            ps.flush();
        }
        String log = outBuf.toString(java.nio.charset.StandardCharsets.UTF_8);
        boolean success = expected.isEmpty();
        if (code != (success ? 0 : 1) || !log.contains(expected)) {
            failures++;
            System.err.println("FAILED " + expected + " exit=" + code + " " + log);
        }
    }
    public static void main(String[] args) throws Exception {
        root=Files.createTempDirectory("epiphy-controls");
        try {
            git("init","-q");
            git("config","user.name","Test");
            git("config","user.email","test@example.invalid");
            git("config","core.hooksPath",".git/test-hooks");
            git("config","commit.gpgSign","false");
            int compiled=ToolProvider.getSystemJavaCompiler().run(null,null,null,"-encoding","UTF-8",
                "-d",root.resolve(".git").toString(),"tools/EpiphyCommitGate.java");
            if(compiled!=0) throw new IllegalStateException("Gate did not compile");
            try (var gateLoader = new java.net.URLClassLoader(new java.net.URL[]{root.resolve(".git").toUri().toURL()}, GateControls.class.getClassLoader())) {
            gateExecuteCli = gateLoader.loadClass("EpiphyCommitGate").getMethod("executeCli", String[].class);
            String test="demo/src/test/java/DemoTest.java";
            String original="class DemoTest { void check(int n){ if(n != 2) throw new AssertionError(); } }\n";
            write(test,original);
            write("doc.md","# Guide\n\n[topic](docs/topic.md#测试-1)\n");
            write("docs/topic.md","# 测试\n\nFirst\n\n## 测试\n\nSecond\n");
            String guide = "# Start\n\n[Guide](docs/guide.md)\n";
            String context = "# Decisions\n\n<a id=\"engineering-handoff\"></a>\nHow to resume. See [Audits](audits.md).\n";
            String auditIdx = "# Audit Index\n\n<a id=\"audit-archive-index\"></a>\n\nHistorical index.\n";
            for (String entry : List.of("CONTRIBUTING.md","AGENTS.md","README-LLM.md")) write(entry,guide);
            write("docs/guide.md",context);
            write("docs/audits.md",auditIdx);
            git("add",".");
            git("commit","-qm","baseline");
            // Exercise the actual clean-checkout path. No private audit files exist here.
            String base = run(true,"","git","rev-parse","HEAD").trim();
            String[] scan = {Path.of(System.getProperty("java.home"),"bin","java").toString(),
                "-Dfile.encoding=UTF-8","-cp",".git","EpiphyCommitGate","scan","--base",base};
            write(test,original.replace("int n","int count").replace("n !","count !"));
            git("commit","-qam","rename");
            run(false,"test-contract",scan);
            write("docs/test-contract.md","# Contract\n\n```epiphy-contract\ntest-contract: preserved\nreason: Parameter rename leaves the equality check unchanged\n```\n");
            git("add","docs/test-contract.md");
            git("commit","-qm","explain");
            run(true,"",scan);
            write(test,original.replace("if(n != 2)", "assertTrue(true); if(n != 2)"));
            git("commit","-qam","invalid assertion");
            run(false,"tautological",scan);
            git("reset","--hard",base);

            write("AGENTS.md","# Start\n\n[Loop](docs/back.md)\n\n![image](docs/guide.md)\n");
            write("docs/back.md","# Back\n\n[Start](../AGENTS.md)\n");
            git("add","AGENTS.md","docs/back.md");
            record("Cycle and image cannot replace navigation","AGENTS.md: unreachable engineering handoff");
            write("docs/guide.md","# Index\n\n[Moved](moved.md)\n");
            write("docs/moved.md",context);
            write("docs/back.md",guide.replace("docs/guide.md","guide.md"));
            git("add","docs");
            record("Renamed guide through an index","");
            write("docs/moved.md","# Decisions\n\nNo handoff remains.\n");
            git("add","docs/moved.md");
            record("Destination removed with all incoming anchors intact","unreachable engineering handoff");
            write("docs/moved.md",context);
            git("add","docs/moved.md");
            write("docs/new.md","# New\n\n[only local](local.md)\n");
            write("docs/local.md","# Local\n\nTarget\n");
            git("add","docs/new.md");
            record("Worktree-only target","broken relative documentation link");
            git("add","docs/local.md");
            Files.delete(root.resolve("docs/local.md"));
            record("Index-only target and Unicode duplicate heading","");
            write("docs/topic.md","# Changed\n\nNo original heading\n");
            git("add","docs/topic.md");
            record("Incoming link from unchanged page","broken Markdown anchor");
            write("doc.md","# Guide\n\n[topic](docs/topic.md#changed)\n\n~~~\n[example](no.md)\n~~~\n");
            git("add","doc.md");
            record("Equivalent path after renaming and fenced illustration","");
            write("doc.md","# Guide\n\n[stale](#gone)\n");
            git("add","doc.md");
            record("Same-page fragment","broken Markdown anchor");
            write("doc.md","# Guide\n\n[topic](docs/topic.md#changed)\n");
            git("add","doc.md");
            write(test,original.replace("n != 2","n < 2"));
            git("add",test);
            record("Changed expectation without explanation","test-contract");
            record("Change with rationale","", "--test-contract","changed","--previous","Only exactly two results accepted",
                "--reason","The consumer now accepts larger batches","--replacement","At least two results accepted",
                "--evidence","Boundary samples one two three in DemoTest");
            write(test,original.replace("int n","int count").replace("n !","count !"));
            git("add",test);
            record("Equivalent test refactor","", "--test-contract","preserved","--reason","Renamed local, equality and input unchanged");
            git("rm","-fq",test);
            write("demo/src/test/java/OtherTest.java","class OtherTest {}\n");
            git("add","demo/src/test/java/OtherTest.java");
            record("Deleted suite without explanation","test-contract");
            git("restore","--staged","--worktree",test);
            String catalog="demo/src/main/resources/assets/demo/lang/";
            write(catalog+"en_us.json","{\"msg\":\"%1$s %2$s\"}");
            write(catalog+"zh_cn.json","{\"msg\":\"%2$s %1$s\"}");
            git("add",catalog);
            record("Equivalent reordered positional arguments","");
            write(catalog+"zh_cn.json","{\"msg\":\"%1$s\"}");
            git("add",catalog);
            record("Lost argument in translation","incompatible placeholders");
            write(catalog+"en_us.json","{\"msg\":\"%1$s %2$s %% 50%%\"}");
            write(catalog+"zh_cn.json","{\"msg\":\"%2$s %1$s %% 50%%\"}");
            git("add",catalog);
            record("Valid %s, positional %1$s, and escaped %% pass","");
            for (String badSpec : new String[]{"%.2f","%02d","%1$04d","%b","%x","%2$d","%0$s","%-4s","50%","%2147483648$s"}) {
                write(catalog+"en_us.json","{\"msg\":\"val "+badSpec+"\"}");
                write(catalog+"zh_cn.json","{\"msg\":\"值 "+badSpec+"\"}");
                git("add",catalog);
                record("Non-%s or invalid printf specifier '"+badSpec+"' rejected in Minecraft lang","unsupported by Minecraft lang strings");
            }
            write(catalog+"en_us.json","{\"msg\":\"%1$s %2$s\"}");
            write(catalog+"zh_cn.json","{\"msg\":\"%2$s %1$s\"}");
            git("add",catalog);
            write("AGENTS.md","# Start\n\n[`docs/guide.md`](docs/guide.md)\n");
            git("add","AGENTS.md");
            record("Code-formatted link label remains valid navigation","");
            write("AGENTS.md","# Start\n\n[   ](docs/guide.md)\n");
            git("add","AGENTS.md");
            record("Blank link label cannot replace navigation","AGENTS.md: unreachable engineering handoff");
            write("AGENTS.md",guide);
            write("README.md","# Epiphy\n\n参见[指南](docs/guide.md)。\n");
            write("README_EN.md","# Epiphy\n\nSee [Guide](docs/guide.md).\n");
            git("add","AGENTS.md","README.md","README_EN.md");
            git("commit","-qm","bilingual-readme-baseline");
            write("README.md","# Epiphy\n\n参见[使用指南](docs/guide.md)（修正错别字）。\n");
            git("add","README.md");
            record("Typo fix in single README without contract drift","");
            write("README.md","# Epiphy\n\n参见[使用指南](docs/guide.md)与[新增页](docs/moved.md)。\n");
            git("add","README.md");
            record("Unilateral formal doc entry in single README","Bilingual README drift");
            git("restore","--staged","--worktree","README.md");
            git("checkout","--","docs/local.md");

            String javaExe = Path.of(System.getProperty("java.home"),"bin","java").toString();
            write("README.md","# Epiphy\n\n参见[指南](docs/guide.md)（未暂存工作树改动）。\n");
            System.out.println("Unarchived worktree edit rejected by verify --worktree");
            run(false, "epiphy-audit", javaExe, "-Dfile.encoding=UTF-8", "-cp", ".git", "EpiphyCommitGate", "verify", "--worktree");
            System.out.println("Anonymous actor identity rejected");
            run(false, "fixed actor identity format", javaExe, "-Dfile.encoding=UTF-8", "-cp", ".git", "EpiphyCommitGate",
                "record", "--worktree", "--ai", "assistant", "--role", "Post-edit archive",
                "--changes", "Edit README in worktree", "--removed", "None", "--unfinished", "None",
                "--doc-impact", "README wording", "--verification", "GateControls worktree check");
            record("Post-edit worktree archive with structured identity", "", "--worktree");
            System.out.println("Archived worktree edit passes verify --worktree");
            run(true, "Worktree post-edit documentation & audit verification PASSED",
                javaExe, "-Dfile.encoding=UTF-8", "-cp", ".git", "EpiphyCommitGate", "verify", "--worktree");
            write("README.md","# Epiphy\n\n参见[指南](docs/guide.md)（改动后未刷新留档）。\n");
            System.out.println("Subsequent worktree edit invalidates stale archive");
            run(false, "epiphy-audit", javaExe, "-Dfile.encoding=UTF-8", "-cp", ".git", "EpiphyCommitGate", "verify", "--worktree");
            git("restore","--worktree","README.md");

            write("docs/audit-2026-12-14.md","# Audit\n\nMissing provenance header.\n");
            git("add","docs/audit-2026-12-14.md");
            record("Dated audit document without 5-part provenance header rejected", "5-part provenance header");
            write("docs/audit-2026-12-14.md","# Audit\n\n2026-12-14 · main · baseline · 0.1.0 · GateControls / IsolatedFixture\n\nBody.\n");
            write("doc.md","# Guide\n\n[topic](docs/topic.md#changed) · [side ref](docs/audit-2026-12-14.md)\n");
            git("add","docs/audit-2026-12-14.md","doc.md");
            record("Valid dated audit report omitted from archive index rejected", "audit archive index");
            write("docs/audits.md", auditIdx + "\n- [2026-12-14](audit-2026-12-14.md)\n");
            git("add","docs/audits.md");
            record("Dated audit report registered in archive index accepted", "");

            // Renamed archive index preserving audit-archive-index anchor remains valid (Control)
            git("mv","docs/audits.md","docs/audit-registry.md");
            write("docs/moved.md","# Decisions\n\n<a id=\"engineering-handoff\"></a>\nHow to resume. See [Audits](audit-registry.md).\n");
            git("add","docs/moved.md");
            record("Renamed audit archive index reachable from handoff accepted", "");
            git("mv","docs/audit-registry.md","docs/audits.md");
            write("docs/moved.md","# Decisions\n\n<a id=\"engineering-handoff\"></a>\nHow to resume. See [Audits](audits.md).\n");
            git("add","docs/moved.md","docs/audits.md");
            git("commit","-qm","indexed-audit-baseline");

            // 1. Multi-AI append-only history on the exact same snapshot must preserve every prior record
            write("README.md","# Epiphy\n\n参见[指南](docs/guide.md)（多角色协同快照）。\n");
            run(true, "", javaExe, "-Dfile.encoding=UTF-8", "-cp", ".git", "EpiphyCommitGate",
                "record", "--worktree", "--ai", "AgentA / ImplModel", "--role", "Initial implementation",
                "--changes", "Implement feature", "--removed", "No symbols removed", "--unfinished", "Needs peer review",
                "--doc-impact", "README note", "--verification", "Unit suite A");
            run(true, "", javaExe, "-Dfile.encoding=UTF-8", "-cp", ".git", "EpiphyCommitGate",
                "record", "--worktree", "--ai", "AgentB / ReviewModel", "--role", "Independent review",
                "--changes", "Independent code review on same snapshot", "--removed", "No symbols removed", "--unfinished", "Ready for staging",
                "--doc-impact", "Verified links", "--verification", "Independent audit B");
            long preservedWorktreeActors = 0;
            try (var s = Files.list(root.resolve(".git/epiphy-audit"))) {
                for (Path p : s.filter(f -> f.toString().endsWith(".json")).toList()) {
                    String txt = Files.readString(p);
                    if (txt.contains("AgentA / ImplModel") || txt.contains("AgentB / ReviewModel")) preservedWorktreeActors++;
                }
            }
            System.out.println("Multi-actor same-snapshot audit records preserved=" + preservedWorktreeActors);
            if (preservedWorktreeActors < 2) {
                failures++;
                System.err.println("FAILED Multi-actor history lost on same snapshot: count=" + preservedWorktreeActors);
            }

            // 2. Scope isolation: WORKTREE archive must NOT pass STAGED verify, and STAGED archive must NOT pass WORKTREE verify
            git("add","README.md");
            System.out.println("WORKTREE record cannot satisfy STAGED pre-commit verify");
            run(false, "STAGED", javaExe, "-Dfile.encoding=UTF-8", "-cp", ".git", "EpiphyCommitGate", "verify");
            run(true, "", javaExe, "-Dfile.encoding=UTF-8", "-cp", ".git", "EpiphyCommitGate",
                "record", "--ai", "AgentC / ReleaseVerifier", "--role", "Final staged signoff",
                "--changes", "Stage verified snapshot for commit", "--removed", "No symbols removed", "--unfinished", "Ready to commit",
                "--doc-impact", "README note", "--verification", "Full staged check");
            run(true, "Pre-commit staged documentation & audit verification PASSED",
                javaExe, "-Dfile.encoding=UTF-8", "-cp", ".git", "EpiphyCommitGate", "verify");

            // Stationary partial staging Control: file A staged while file B has pre-existing unstaged edits that do NOT change mid-verify
            write("doc.md","# Guide\n\n[topic](docs/topic.md#changed) · stationary unstaged note\n");
            System.out.println("Stationary partial staging passes STAGED verify");
            run(true, "Pre-commit staged documentation & audit verification PASSED",
                javaExe, "-Dfile.encoding=UTF-8", "-cp", ".git", "EpiphyCommitGate", "verify");
            git("restore","--worktree","doc.md");

            // New snapshot having ONLY a STAGED record must NOT pass WORKTREE verify
            write("README.md","# Epiphy\n\n参见[指南](docs/guide.md)（仅暂存签发快照）。\n");
            git("add","README.md");
            run(true, "", javaExe, "-Dfile.encoding=UTF-8", "-cp", ".git", "EpiphyCommitGate",
                "record", "--ai", "AgentC / ReleaseVerifier", "--role", "Staged-only record",
                "--changes", "Staged-only edit", "--removed", "No symbols removed", "--unfinished", "Ready to commit",
                "--doc-impact", "README note", "--verification", "Staged check");
            System.out.println("STAGED record cannot satisfy WORKTREE verify");
            run(false, "WORKTREE", javaExe, "-Dfile.encoding=UTF-8", "-cp", ".git", "EpiphyCommitGate", "verify", "--worktree");

            // Record valid WORKTREE archive too, then test mid-verification mutation (TOCTOU)
            run(true, "", javaExe, "-Dfile.encoding=UTF-8", "-cp", ".git", "EpiphyCommitGate",
                "record", "--worktree", "--ai", "AgentC / ReleaseVerifier", "--role", "Worktree signoff before TOCTOU probe",
                "--changes", "Worktree edit", "--removed", "No symbols removed", "--unfinished", "Ready for TOCTOU probe",
                "--doc-impact", "README note", "--verification", "Worktree check");

            // 3. Mid-verification mutation via explicit lockstep stdio handshake (separates protocol failure from contract failure)
            runMidVerifyMutationProbe(
                "Mid-verification file mutation rejected on current run (WORKTREE)",
                "# Epiphy\n\n参见[指南](docs/guide.md)（校验中途并发篡改）。\n",
                javaExe, "-Dfile.encoding=UTF-8", "-cp", ".git", "EpiphyCommitGate", "verify", "--worktree"
            );

            // Sibling check: Mid-verification mutation during STAGED verify via explicit lockstep stdio handshake
            write("README.md","# Epiphy\n\n参见[指南](docs/guide.md)（仅暂存签发快照）。\n");
            runMidVerifyMutationProbe(
                "Mid-verification file mutation rejected on current run (STAGED)",
                "# Epiphy\n\n参见[指南](docs/guide.md)（STAGED校验中途并发篡改）。\n",
                javaExe, "-Dfile.encoding=UTF-8", "-cp", ".git", "EpiphyCommitGate", "verify"
            );

            // Sibling check: Multi-actor append-only must still reject if ANY matching record on the same snapshot is corrupted
            write("README.md","# Epiphy\n\n参见[指南](docs/guide.md)（仅暂存签发快照）。\n");
            Files.writeString(root.resolve(".git/epiphy-audit/audit-corrupted-peer.json"),
                "{\"format\":\"epiphy-audit-v1\",\"scope\":\"STAGED\",\"base\":\""
                    + run(true,"","git","rev-parse","HEAD").trim() + "\",\"tree\":\""
                    + run(true,"","git","write-tree").trim() + "\",\"ai\":\"bad\",\"role\":\"ok\"}\n");
            System.out.println("Corrupted peer record on same snapshot cannot hide behind earlier valid record");
            run(false, "fixed actor identity format", javaExe, "-Dfile.encoding=UTF-8", "-cp", ".git", "EpiphyCommitGate", "verify");
            Files.deleteIfExists(root.resolve(".git/epiphy-audit/audit-corrupted-peer.json"));

            // 4. Git hook installation must respect inherited global core.hooksPath (not just --local)
            write(".githooks/pre-commit", "#!/bin/sh\nexit 0\n");
            git("config", "--local", "--unset", "core.hooksPath");
            Path isolatedGlobalCfg = root.resolve(".git/isolated-global.gitconfig");
            Files.writeString(isolatedGlobalCfg, "[core]\n\thooksPath = /team/global-hooks\n");
            Map<String, String> globalGitEnv = Map.of(
                "GIT_CONFIG_GLOBAL", isolatedGlobalCfg.toString(),
                "GIT_CONFIG_NOSYSTEM", "1"
            );
            System.out.println("Inherited global core.hooksPath blocks silent local hook overwrite");
            runWithEnv(globalGitEnv, false, "global",
                javaExe, "-Dfile.encoding=UTF-8", "-cp", ".git", "EpiphyCommitGate", "install-hooks");
            String effectiveAfterBlocked = runWithEnv(globalGitEnv, true, "", "git", "config", "--get", "core.hooksPath").trim();
            if (!"/team/global-hooks".equals(effectiveAfterBlocked)) {
                failures++;
                System.err.println("FAILED Inherited global core.hooksPath was overwritten to: " + effectiveAfterBlocked);
            }

            // Control: clean global + clean local installs .githooks and is idempotent
            Files.writeString(isolatedGlobalCfg, "");
            System.out.println("Clean global and local config installs .githooks cleanly and idempotently");
            runWithEnv(globalGitEnv, true, "core.hooksPath=.githooks",
                javaExe, "-Dfile.encoding=UTF-8", "-cp", ".git", "EpiphyCommitGate", "install-hooks");
            runWithEnv(globalGitEnv, true, "core.hooksPath=.githooks",
                javaExe, "-Dfile.encoding=UTF-8", "-cp", ".git", "EpiphyCommitGate", "install-hooks");

            // Local custom hooksPath also rejected without --force
            git("config", "--local", "core.hooksPath", ".husky");
            System.out.println("Custom local core.hooksPath blocks silent overwrite");
            runWithEnv(globalGitEnv, false, ".husky",
                javaExe, "-Dfile.encoding=UTF-8", "-cp", ".git", "EpiphyCommitGate", "install-hooks");

            // Control: explicit --force overrides inherited global hooksPath locally
            git("config", "--local", "--unset", "core.hooksPath");
            Files.writeString(isolatedGlobalCfg, "[core]\n\thooksPath = /team/global-hooks\n");
            System.out.println("Explicit --force overrides inherited global core.hooksPath locally");
            runWithEnv(globalGitEnv, true, "core.hooksPath=.githooks",
                javaExe, "-Dfile.encoding=UTF-8", "-cp", ".git", "EpiphyCommitGate", "install-hooks", "--force");
            // Sibling check: Unset core.hooksPath with existing active hook in default .git/hooks/ must NOT be silently bypassed
            git("config", "--local", "--unset", "core.hooksPath");
            Files.writeString(isolatedGlobalCfg, "");
            write(".git/hooks/pre-commit.sample", "#!/bin/sh\n# inactive git sample\n");
            write(".git/hooks/pre-commit", "#!/bin/sh\necho custom-default-hook\n");
            System.out.println("Existing active hook in default .git/hooks blocks silent core.hooksPath switch");
            runWithEnv(globalGitEnv, false, "pre-commit",
                javaExe, "-Dfile.encoding=UTF-8", "-cp", ".git", "EpiphyCommitGate", "install-hooks");
            String unsetCheck = runWithEnv(globalGitEnv, false, "", "git", "config", "--get", "core.hooksPath").trim();
            if (!unsetCheck.isEmpty()) {
                failures++;
                System.err.println("FAILED Default .git/hooks/pre-commit was silently bypassed by core.hooksPath=" + unsetCheck);
            }

            // Control: once active .git/hooks/pre-commit is removed (leaving only *.sample), install-hooks succeeds
            Files.deleteIfExists(root.resolve(".git/hooks/pre-commit"));
            System.out.println("Inactive *.sample files in .git/hooks allow clean hook installation");
            runWithEnv(globalGitEnv, true, "core.hooksPath=.githooks",
                javaExe, "-Dfile.encoding=UTF-8", "-cp", ".git", "EpiphyCommitGate", "install-hooks");

            // 5. New public /api/ surface must be documented in formal user-facing manuals, NOT only in audit logs or audit archive indexes
            git("reset", "--hard", "HEAD");
            write("demo/src/main/java/demo/api/DemoPlan.java",
                "package demo.api;\n\npublic final class DemoPlan {\n" +
                "    public static final class BoundCombinators {}\n" +
                "    public BoundCombinators bindCombinators() { return new BoundCombinators(); }\n" +
                "    public String executeBoundTopology(BoundCombinators bound) { return bound.toString(); }\n" +
                "}\n");
            write("docs/audit-2026-12-14.md",
                "# Audit\n\n2026-12-14 · main · baseline · 0.1.0 · GateControls / IsolatedFixture\n\n" +
                "## 本次新增\n\n新增 `BoundCombinators`、`bindCombinators` 与 `executeBoundTopology`。\n");
            write("docs/audits.md",
                auditIdx + "\n- [2026-12-14（含 `BoundCombinators` / `bindCombinators` / `executeBoundTopology`）](audit-2026-12-14.md)\n");
            git("add", "demo/src/main/java/demo/api/DemoPlan.java", "docs/audit-2026-12-14.md", "docs/audits.md");
            record("New public /api/ symbols documented ONLY in audit logs and audit archive index rejected",
                "Public surface changed without complete documentation update");

            // Control: documenting the new /api/ symbols in the formal user guide passes
            write("docs/guide.md",
                Files.readString(root.resolve("docs/guide.md")) +
                "\n\n使用 `DemoPlan` 时可通过 `bindCombinators` 生成 `BoundCombinators`，再调用 `executeBoundTopology` 执行。\n");
            git("add", "docs/guide.md");
            record("New public /api/ symbols documented in formal user guide accepted", "");
            git("commit", "-qm", "Add DemoPlan API with user manual");

            // Control (no over-expansion): private/package-private /api/ helpers and internal non-/api/ public methods do not require manual changes
            write("demo/src/main/java/demo/api/DemoPlan.java",
                "package demo.api;\n\npublic final class DemoPlan {\n" +
                "    public static final class BoundCombinators {}\n" +
                "    public BoundCombinators bindCombinators() { return new BoundCombinators(); }\n" +
                "    public String executeBoundTopology(BoundCombinators bound) { return helper(bound); }\n" +
                "    private String helper(BoundCombinators bound) { return bound.toString(); }\n" +
                "    String packageHelper() { return \"ok\"; }\n" +
                "}\n");
            write("demo/src/main/java/demo/internal/InternalWorker.java",
                "package demo.internal;\n\npublic final class InternalWorker {\n" +
                "    public void runInternalStep() {}\n" +
                "}\n");
            git("add", "demo/src/main/java/demo/api/DemoPlan.java", "demo/src/main/java/demo/internal/InternalWorker.java");
            record("Private /api/ helpers and non-/api/ internal public methods accepted without doc churn", "");
            git("commit", "-qm", "Add private helpers and internal worker");

            // 6. AST-backed semantic Java /api/ contract checks (5 reproduced scenarios)
            // 6a. Interface explicit public method undocumented -> rejected
            write("demo/src/main/java/demo/api/DemoApi.java",
                "package demo.api;\n\npublic interface DemoApi {\n" +
                "    public int explicitOp();\n" +
                "}\n");
            git("add", "demo/src/main/java/demo/api/DemoApi.java");
            record("Interface explicit public method undocumented rejected",
                "Public surface changed without complete documentation update");

            // 6b. Interface implicit public method (omitting 'public' keyword) undocumented -> rejected
            write("demo/src/main/java/demo/api/DemoApi.java",
                "package demo.api;\n\npublic interface DemoApi {\n" +
                "    int implicitOp();\n" +
                "}\n");
            git("add", "demo/src/main/java/demo/api/DemoApi.java");
            record("Interface implicit public method undocumented rejected",
                "Public surface changed without complete documentation update");

            // Control: documenting DemoApi and implicitOp in formal guide passes, commit as baseline for return-type change test
            write("docs/guide.md",
                Files.readString(root.resolve("docs/guide.md")) +
                "\n\n接口 `DemoApi` 提供 `implicitOp` 方法。\n");
            git("add", "docs/guide.md");
            record("Interface implicit public method documented in formal guide accepted", "");
            git("commit", "-qm", "Add DemoApi interface");

            // 6c. Top-level public enum matching filename undocumented -> rejected
            write("demo/src/main/java/demo/api/DemoMode.java",
                "package demo.api;\n\npublic enum DemoMode {\n" +
                "    FAST, SAFE\n" +
                "}\n");
            git("add", "demo/src/main/java/demo/api/DemoMode.java");
            record("Top-level public enum matching filename undocumented rejected",
                "Public surface changed without complete documentation update");
            git("reset", "--hard", "HEAD");
            Files.deleteIfExists(root.resolve("demo/src/main/java/demo/api/DemoMode.java"));

            // 6d. Package-private class in /api/ with public method -> accepted (effective visibility is package-private)
            write("demo/src/main/java/demo/api/PkgOnlyHelper.java",
                "package demo.api;\n\nclass PkgOnlyHelper {\n" +
                "    public int internalButPublicMethod() { return 1; }\n" +
                "}\n");
            git("add", "demo/src/main/java/demo/api/PkgOnlyHelper.java");
            record("Package-private /api/ class with public method accepted without doc churn", "");
            git("reset", "--hard", "HEAD");
            Files.deleteIfExists(root.resolve("demo/src/main/java/demo/api/PkgOnlyHelper.java"));

            // 6e. Public method return type changed from int to long without migration ledger & docs -> rejected
            write("demo/src/main/java/demo/api/DemoApi.java",
                "package demo.api;\n\npublic interface DemoApi {\n" +
                "    long implicitOp();\n" +
                "}\n");
            git("add", "demo/src/main/java/demo/api/DemoApi.java");
            record("Public method return type int->long change without migration ledger rejected",
                "migration-ledger.md");

            // Control: documenting the int->long return type breaking change in migration-ledger.md + guide passes
            write("docs/migration-ledger.md",
                "# Migration Ledger\n\n" +
                "| ID | 模块 | 变更类型 | 原形态 | 新形态 | 原因 | 状态 |\n" +
                "| :--- | :--- | :--- | :--- | :--- | :--- | :--- |\n" +
                "| MIG-DEMO-001 | `demo` | CHANGED | `DemoApi.implicitOp()` 返回 `int` | `DemoApi.implicitOp()` 返回 `long` | 避免溢出 | VERIFIED |\n");
            write("docs/guide.md",
                Files.readString(root.resolve("docs/guide.md")) +
                "\n\n`DemoApi.implicitOp` 返回类型已变更为 `long`（见 [migration-ledger.md](migration-ledger.md)）。\n");
            git("add", "docs/migration-ledger.md", "docs/guide.md");
            record("Public method return type int->long change with migration ledger and guide accepted", "");
            git("commit", "-qm", "Update DemoApi return type");

            // 7. Complete Java AST & unified Kotlin /api/ contract snapshot checks
            // Seed baseline Java record, enum, static-method class, and Kotlin /api/ file
            write("demo/src/main/java/demo/api/DemoRecord.java",
                "package demo.api;\n\npublic record DemoRecord(int count, String label) {}\n");
            write("demo/src/main/java/demo/api/DemoState.java",
                "package demo.api;\n\npublic enum DemoState {\n    READY, LEGACY\n}\n");
            write("demo/src/main/java/demo/api/DemoUtil.java",
                "package demo.api;\n\npublic final class DemoUtil {\n    public static int compute(int x) { return x; }\n}\n");
            write("demo/src/main/kotlin/demo/api/KtApi.kt",
                "package demo.api\n\nenum class KtMode {\n    FAST, LEGACY\n}\n\n" +
                "class KtService {\n    fun fetch(id: Int): Int = id\n}\n");
            write("docs/guide.md",
                Files.readString(root.resolve("docs/guide.md")) +
                "\n\n参考 `DemoRecord`、`DemoState`、`DemoUtil.compute`、`KtMode` 与 `KtService.fetch`。\n");
            git("add",
                "demo/src/main/java/demo/api/DemoRecord.java",
                "demo/src/main/java/demo/api/DemoState.java",
                "demo/src/main/java/demo/api/DemoUtil.java",
                "demo/src/main/kotlin/demo/api/KtApi.kt",
                "docs/guide.md");
            record("Baseline Java record/enum/static and Kotlin /api/ documented accepted", "");
            git("commit", "-qm", "Seed record, enum, static, and Kotlin API baseline");

            // 7a. Record component type int -> long without migration ledger rejected
            write("demo/src/main/java/demo/api/DemoRecord.java",
                "package demo.api;\n\npublic record DemoRecord(long count, String label) {}\n");
            git("add", "demo/src/main/java/demo/api/DemoRecord.java");
            record("Record component type int->long change without migration ledger rejected", "migration-ledger.md");
            git("reset", "--hard", "HEAD");

            // 7b. Enum constant removed without migration ledger rejected
            write("demo/src/main/java/demo/api/DemoState.java",
                "package demo.api;\n\npublic enum DemoState {\n    READY\n}\n");
            git("add", "demo/src/main/java/demo/api/DemoState.java");
            record("Enum constant removal without migration ledger rejected", "migration-ledger.md");
            git("reset", "--hard", "HEAD");

            // 7c. Static method changed to instance method without migration ledger rejected
            write("demo/src/main/java/demo/api/DemoUtil.java",
                "package demo.api;\n\npublic final class DemoUtil {\n    public int compute(int x) { return x; }\n}\n");
            git("add", "demo/src/main/java/demo/api/DemoUtil.java");
            record("Static method changed to instance method without migration ledger rejected", "migration-ledger.md");
            git("reset", "--hard", "HEAD");

            // 7d. Kotlin internal class with public method accepted without doc churn
            write("demo/src/main/kotlin/demo/api/KtInternal.kt",
                "package demo.api\n\ninternal class KtInternal {\n    fun hiddenPublicLike(): Int = 1\n}\n");
            git("add", "demo/src/main/kotlin/demo/api/KtInternal.kt");
            record("Kotlin internal /api/ class with member fun accepted without doc churn", "");
            git("reset", "--hard", "HEAD");
            Files.deleteIfExists(root.resolve("demo/src/main/kotlin/demo/api/KtInternal.kt"));

            // 7e. Kotlin enum constant removed without migration ledger rejected
            write("demo/src/main/kotlin/demo/api/KtApi.kt",
                "package demo.api\n\nenum class KtMode {\n    FAST\n}\n\n" +
                "class KtService {\n    fun fetch(id: Int): Int = id\n}\n");
            git("add", "demo/src/main/kotlin/demo/api/KtApi.kt");
            record("Kotlin enum constant removal without migration ledger rejected", "migration-ledger.md");
            git("reset", "--hard", "HEAD");

            // 7f. Kotlin public fun return type Int -> Long without migration ledger rejected
            write("demo/src/main/kotlin/demo/api/KtApi.kt",
                "package demo.api\n\nenum class KtMode {\n    FAST, LEGACY\n}\n\n" +
                "class KtService {\n    fun fetch(id: Int): Long = id.toLong()\n}\n");
            git("add", "demo/src/main/kotlin/demo/api/KtApi.kt");
            record("Kotlin public fun return type Int->Long without migration ledger rejected", "migration-ledger.md");
            git("reset", "--hard", "HEAD");

            // 8. Deep Java semantic contract checks (3 reproduced scenarios)
            write("demo/src/main/java/demo/api/DateHolder.java",
                "package demo.api;\n\nimport java.util.Date;\n\npublic interface DateHolder {\n" +
                "    Date createdAt();\n" +
                "    default int version() { return 1; }\n" +
                "}\n");
            write("demo/src/main/java/demo/api/OrderedPair.java",
                "package demo.api;\n\npublic record OrderedPair(int x, long y) {}\n");
            write("docs/guide.md",
                Files.readString(root.resolve("docs/guide.md")) +
                "\n\n参考 `DateHolder`（含 `createdAt` 与 `version`）及 `OrderedPair`。\n");
            git("add", "demo/src/main/java/demo/api/DateHolder.java", "demo/src/main/java/demo/api/OrderedPair.java", "docs/guide.md");
            record("Baseline DateHolder and OrderedPair documented accepted", "");
            git("commit", "-qm", "Seed DateHolder and OrderedPair baseline");

            // 8a. Import change java.util.Date -> java.sql.Date changes resolved return type -> rejected without migration ledger
            write("demo/src/main/java/demo/api/DateHolder.java",
                "package demo.api;\n\nimport java.sql.Date;\n\npublic interface DateHolder {\n" +
                "    Date createdAt();\n" +
                "    default int version() { return 1; }\n" +
                "}\n");
            git("add", "demo/src/main/java/demo/api/DateHolder.java");
            record("Return type import java.util.Date -> java.sql.Date rejected without migration ledger", "migration-ledger.md");
            git("reset", "--hard", "HEAD");

            // 8b. Record component order swapped (int x, long y) -> (long y, int x) -> rejected without migration ledger
            write("demo/src/main/java/demo/api/OrderedPair.java",
                "package demo.api;\n\npublic record OrderedPair(long y, int x) {}\n");
            git("add", "demo/src/main/java/demo/api/OrderedPair.java");
            record("Record component order swap (int x, long y) -> (long y, int x) rejected without migration ledger", "migration-ledger.md");
            git("reset", "--hard", "HEAD");

            // 8c. Interface default method changed to abstract method -> rejected without migration ledger
            write("demo/src/main/java/demo/api/DateHolder.java",
                "package demo.api;\n\nimport java.util.Date;\n\npublic interface DateHolder {\n" +
                "    Date createdAt();\n" +
                "    int version();\n" +
                "}\n");
            git("add", "demo/src/main/java/demo/api/DateHolder.java");
            record("Interface default method changed to abstract rejected without migration ledger", "migration-ledger.md");
            git("reset", "--hard", "HEAD");

            // 9. Consumer-operation contract checks (implicit default constructor & field writability)
            write("demo/src/main/java/demo/api/Shape.java",
                "package demo.api;\n\npublic class Shape {\n    public int size;\n}\n");
            write("demo/src/main/kotlin/demo/api/KtConfig.kt",
                "package demo.api\n\ndata class KtConfig(var count: Int)\n");
            write("docs/guide.md",
                Files.readString(root.resolve("docs/guide.md")) +
                "\n\n参考 `Shape`（含公开字段 `size`）与 `KtConfig`。\n");
            git("add", "demo/src/main/java/demo/api/Shape.java", "demo/src/main/kotlin/demo/api/KtConfig.kt", "docs/guide.md");
            record("Baseline Shape and KtConfig documented accepted", "");
            git("commit", "-qm", "Seed Shape and KtConfig baseline");

            // 9a. Implicit public constructor lost when private constructor is added -> rejected without migration ledger
            write("demo/src/main/java/demo/api/Shape.java",
                "package demo.api;\n\npublic class Shape {\n    public int size;\n    private Shape() {}\n}\n");
            git("add", "demo/src/main/java/demo/api/Shape.java");
            record("Implicit public constructor removed by private constructor rejected without migration ledger", "migration-ledger.md");
            git("reset", "--hard", "HEAD");

            // 9b. Control: replacing implicit default constructor with equivalent explicit public no-arg constructor -> accepted
            write("demo/src/main/java/demo/api/Shape.java",
                "package demo.api;\n\npublic class Shape {\n    public int size;\n    public Shape() {}\n}\n");
            git("add", "demo/src/main/java/demo/api/Shape.java");
            record("Equivalent explicit public no-arg constructor accepted without doc churn", "");
            git("reset", "--hard", "HEAD");

            // 9c. Mutable public field changed to final (loses writability) -> rejected without migration ledger
            write("demo/src/main/java/demo/api/Shape.java",
                "package demo.api;\n\npublic class Shape {\n    public final int size = 0;\n}\n");
            git("add", "demo/src/main/java/demo/api/Shape.java");
            record("Public field losing writability (mutable -> final) rejected without migration ledger", "migration-ledger.md");
            git("reset", "--hard", "HEAD");

            // 9d. Kotlin data class primary var changed to val (loses writability) -> rejected without migration ledger
            write("demo/src/main/kotlin/demo/api/KtConfig.kt",
                "package demo.api\n\ndata class KtConfig(val count: Int)\n");
            git("add", "demo/src/main/kotlin/demo/api/KtConfig.kt");
            record("Kotlin public property var -> val rejected without migration ledger", "migration-ledger.md");
            git("reset", "--hard", "HEAD");

            // 10. Internal JVM descriptor / ASM internal class reference integrity checks
            // 10a. Dangling JVM annotation descriptor Ldev/epiphy/...; pointing to nonexistent class -> rejected
            write("demo/src/main/java/dev/epiphy/demo/DemoWeaver.java",
                "package dev.epiphy.demo;\n\npublic final class DemoWeaver {\n" +
                "    public static final String MARKER = \"Ldev/epiphy/demo/GhostMarker;\";\n" +
                "}\n");
            git("add", "demo/src/main/java/dev/epiphy/demo/DemoWeaver.java");
            record("Dangling internal JVM descriptor Ldev/epiphy/...; rejected", "dangling internal JVM type reference");

            // 10b. Dangling ASM internal name dev/epiphy/... pointing to nonexistent class -> rejected
            write("demo/src/main/java/dev/epiphy/demo/DemoWeaver.java",
                "package dev.epiphy.demo;\n\npublic final class DemoWeaver {\n" +
                "    public static final String GATE = \"dev/epiphy/demo/MissingGate\";\n" +
                "}\n");
            git("add", "demo/src/main/java/dev/epiphy/demo/DemoWeaver.java");
            record("Dangling internal ASM class name dev/epiphy/... rejected", "dangling internal JVM type reference");

            // 10c. Control: when both referenced target classes exist in commit tree -> accepted
            write("demo/src/main/java/dev/epiphy/demo/GhostMarker.java",
                "package dev.epiphy.demo;\n\npublic @interface GhostMarker {}\n");
            write("demo/src/main/java/dev/epiphy/demo/MissingGate.java",
                "package dev.epiphy.demo;\n\npublic final class MissingGate {}\n");
            write("demo/src/main/java/dev/epiphy/demo/DemoWeaver.java",
                "package dev.epiphy.demo;\n\npublic final class DemoWeaver {\n" +
                "    public static final String MARKER = \"Ldev/epiphy/demo/GhostMarker;\";\n" +
                "    public static final String GATE = \"dev/epiphy/demo/MissingGate\";\n" +
                "}\n");
            git("add",
                "demo/src/main/java/dev/epiphy/demo/GhostMarker.java",
                "demo/src/main/java/dev/epiphy/demo/MissingGate.java",
                "demo/src/main/java/dev/epiphy/demo/DemoWeaver.java");
            record("Valid internal JVM descriptor and ASM class name accepted", "");
            git("reset", "--hard", "HEAD");
            }

            if(failures>0) throw new AssertionError(failures+" gate controls failed");
        } finally {
            try(var paths=Files.walk(root)){
                for(Path p:paths.sorted(Comparator.reverseOrder()).toList()) {
                    if (Files.isRegularFile(p) && p.getFileSystem().supportedFileAttributeViews().contains("dos"))
                        Files.setAttribute(p,"dos:readonly",false);
                    Files.deleteIfExists(p);
                }
            }
        }
    }
}
