// 许可证声明 (License): 本文件适用 RAL-1.6 (Reciprocal Attribution License 1.6 / 相互开源署名许可证 1.6)

import com.sun.source.tree.AnnotatedTypeTree;
import com.sun.source.tree.ArrayTypeTree;
import com.sun.source.tree.ClassTree;
import com.sun.source.tree.CompilationUnitTree;
import com.sun.source.tree.IdentifierTree;
import com.sun.source.tree.ImportTree;
import com.sun.source.tree.MemberSelectTree;
import com.sun.source.tree.MethodTree;
import com.sun.source.tree.ParameterizedTypeTree;
import com.sun.source.tree.PrimitiveTypeTree;
import com.sun.source.tree.Tree;
import com.sun.source.tree.TypeParameterTree;
import com.sun.source.tree.VariableTree;
import com.sun.source.tree.WildcardTree;
import com.sun.source.util.JavacTask;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.nio.file.FileAlreadyExistsException;
import java.time.OffsetDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import javax.lang.model.element.Modifier;
import javax.tools.JavaCompiler;
import javax.tools.JavaFileObject;
import javax.tools.SimpleJavaFileObject;
import javax.tools.ToolProvider;

/**
 * Epiphy 提交前自动化硬拦截门禁（由 `.githooks/pre-commit` 通过 `java -Dfile.encoding=UTF-8 tools/EpiphyCommitGate.java verify` 直接执行）。
 *
 * 工作职责与已知边界：
 * 1. 纯 JDK 17 标准库单文件实现，无需外部脚本解释器或预编译产物即可在 Git 钩子与 JUnit 集成测试中运行；
 * 2. 拦截未完整写清或失步的文档变更：中英文 `README.md` / `README_EN.md` 失步、公开指令/配置/V7 能力/Studio 参数变更未同步更新文档（删除公开能力未更新 `docs/migration-ledger.md`）、Markdown 代码块未闭合、失效相对链接、空标题章节、未完成占位词及台账列格式错误；
 * 3. 拦截暂存源码中的 `TODO(...)` / `NotImplementedError` 桩代码与测试中的 `@Disabled` / `@Ignore` / 常量恒真断言；
 * 4. 强制核验 `.git/epiphy-audit/` 下存在与当前 `(HEAD, git write-tree)` 精确匹配的预提交审计记录（拒绝事后补录记录或单字敷衍词）。
 * 5. 已知边界：基于 Git 暂存树静态差异与结构契约判定，不替代 `./gradlew check build` 的字节码编译与行为单测执行。
 */
public final class EpiphyCommitGate {

    private static final String EMPTY_HEAD = "INITIAL_EMPTY_HEAD";

    private static final Pattern ATX_HEADING = Pattern.compile("^(#{1,6})\\s+(.+?)\\s*$");
    private static final Pattern MD_LINK = Pattern.compile("(!?)\\[([^\\]]*)]\\(([^)]+)\\)");
    private static final Pattern EN_PLACEHOLDER = Pattern.compile("(?i)\\b(?:TODO|TBD|FIXME|WIP)\\b|(?i)coming\\s+soon");
    private static final Pattern ZH_PLACEHOLDER = Pattern.compile("待补充|待填写|待完善|后续补齐|此处略");

    private static final Pattern PUBLIC_CMD_LITERAL = Pattern.compile("Commands\\.literal\\(\\s*\"([^\"]+)\"\\s*\\)");
    private static final Pattern PUBLIC_CONFIG_KEY = Pattern.compile("\\.(?:define|defineInRange|defineEnum|defineList)\\(\\s*\"([^\"]+)\"");
    private static final Pattern PUBLIC_V7_CAP = Pattern.compile("V7Capability\\(\\s*\"([^\"]+)\"");
    private static final Pattern PUBLIC_STUDIO_PARAM = Pattern.compile(
        "StudioParamSpec\\.(?:Text|Toggle|Choice|Range|Color|BlockRef|ItemRef|SoundRef|Transform2D|PresetRef)\\(\\s*\"([^\"]+)\""
    );
    private static final Pattern PUBLIC_STUDIO_TARGET = Pattern.compile(
        "override\\s+val\\s+targetId\\s*(?::\\s*String)?\\s*=\\s*\"([^\"]+)\""
    );
    private static final Pattern INTERNAL_JVM_TYPE_REF = Pattern.compile(
        "\"(L?dev/epiphy/(?:[a-z0-9_]+/)+[A-Z][A-Za-z0-9_$]*;?)\""
    );
    private static final Set<String> IGNORED_API_BOILERPLATE_NAMES = Set.of(
        "equals", "hashCode", "toString", "compareTo", "main", "copy", "builder", "toBuilder", "build"
    );

    private static final Set<String> TRIVIAL_FILLERS = Set.of(
        "ok", "done", "yes", "no", "none", "null", "n/a", "na", "tbd", "todo", "pass", "passed", "-"
    );

    private static final Set<String> ANONYMOUS_ACTORS = Set.of(
        "ai", "assistant", "agent", "bot", "llm", "model", "unknown", "none", "null", "user", "human", "anonymous", "test"
    );

    private static final String AUDIT_FORMAT_ID = "epiphy-audit-v1";
    private static final String SCOPE_STAGED = "STAGED";
    private static final String SCOPE_WORKTREE = "WORKTREE";
    private static final Pattern STRUCTURED_ACTOR = Pattern.compile(
        "^([^/()（）]+?)(?:\\s*/\\s*([^/()（）]+)|\\s*[（(]([^()（）]+)[)）])\\s*(.*)$"
    );
    private static final Pattern DATED_AUDIT_CANDIDATE_PATH = Pattern.compile("^docs/audit-\\d.*\\.md$");
    private static final Pattern DATED_AUDIT_PATH = Pattern.compile("^docs/audit-(\\d{4}-\\d{2}-\\d{2})\\.md$");
    private static final Pattern DATED_AUDIT_HEADER = Pattern.compile(
        "^(\\d{4}-\\d{2}-\\d{2})\\s*·\\s*(\\S+)\\s*·\\s*([^·]+?)\\s*·\\s*(\\S+)\\s*·\\s*(.+)$"
    );

    private static final ThreadLocal<Path> OVERRIDE_INDEX_FILE = new ThreadLocal<>();

    private static final Set<String> LEDGER_TYPES = Set.of("REMOVED", "CHANGED", "REPLACED");
    private static final Set<String> LEDGER_STATES = Set.of("VERIFIED", "APPROVED_REMOVED", "IN_PROGRESS");

    private EpiphyCommitGate() {
    }

    public static void main(String[] args) {
        int code = executeCli(args);
        if (code != 0) {
            System.exit(code);
        }
    }

    public static int executeCli(String[] args) {
        if (args.length == 0 || "--help".equals(args[0]) || "-h".equals(args[0])) {
            printUsage();
            return args.length == 0 ? 1 : 0;
        }
        String subcmd = args[0].trim().toLowerCase(Locale.ROOT);
        Map<String, String> opts = parseOptions(args, 1);
        if ("check-lang".equals(subcmd)) {
            String probe = opts.get("--probe");
            if (probe != null) {
                LangPlaceholderParseResult res = parseMinecraftLangPlaceholders(probe);
                if (!res.invalidTokens().isEmpty()) {
                    System.err.println("uses non-%s printf specifier unsupported by Minecraft lang strings: " + res.invalidTokens());
                    return 1;
                }
                System.out.println("ok slots=" + res.argumentSlots());
                return 0;
            }
            Path root = resolveRepoRoot(opts.get("--repo"));
            if (root == null) {
                System.err.println("[EpiphyCommitGate] Unable to resolve Git repository root.");
                return 1;
            }
            try {
                Map<String, String> langBlobs = new java.util.TreeMap<>();
                try (var stream = Files.walk(root)) {
                    for (Path p : stream.filter(Files::isRegularFile).toList()) {
                        String rel = root.relativize(p).toString().replace('\\', '/');
                        if (rel.startsWith(".git/") || rel.contains("/build/") || rel.startsWith("build/")) continue;
                        if (isManagedLangCatalogPath(rel)) {
                            langBlobs.put(rel, Files.readString(p, StandardCharsets.UTF_8));
                        }
                    }
                }
                List<String> issues = new ArrayList<>();
                checkLanguages(langBlobs, issues);
                issues.forEach(System.err::println);
                if (!issues.isEmpty()) {
                    return 1;
                }
                System.out.println("[EpiphyCommitGate] check-lang PASSED (" + langBlobs.size() + " catalogs)");
                return 0;
            } catch (Exception ex) {
                System.err.println("[EpiphyCommitGate] check-lang failed: " + ex.getMessage());
                return 1;
            }
        }
        Path repoRoot = resolveRepoRoot(opts.get("--repo"));
        if (repoRoot == null) {
            System.err.println("[EpiphyCommitGate] Unable to resolve Git repository root.");
            return 1;
        }
        boolean worktreeMode = "true".equalsIgnoreCase(opts.get("--worktree"));
        String expectedScope = worktreeMode ? SCOPE_WORKTREE : SCOPE_STAGED;
        try {
            if ("scan".equals(subcmd)) {
                LiveRepoState stateBefore = captureLiveRepoState(repoRoot);
                return maybeWithWorktreeIndex(repoRoot, worktreeMode, stateBefore.liveWorktreeTree, () -> {
                    String targetTree = runGit(repoRoot, "write-tree").stdout.trim();
                    String expectedTree = worktreeMode ? stateBefore.liveWorktreeTree : stateBefore.realIndexTree;
                    List<String> issues = new ArrayList<>();
                    if (!targetTree.equals(expectedTree)) {
                        issues.add("Repository state changed while initializing scan snapshot; re-run scan on a stationary workspace.");
                    } else {
                        checkTree(repoRoot, targetTree, true, issues);
                        if (opts.containsKey("--base")) {
                            String base = opts.get("--base");
                            if (!base.matches("(?:[0-9a-f]{40}|[0-9a-f]{64})") || base.matches("0+")) {
                                issues.add("scan --base requires a nonzero full commit ID.");
                            } else if (!base.equals(runGit(repoRoot,"rev-parse","--verify",base+"^{commit}").stdout.trim())) {
                                issues.add("Invalid base commit");
                            } else {
                                StagedSnapshot delta = collectDelta(repoRoot, base, targetTree);
                                verifyDocumentationCompleteness(repoRoot, delta, issues);
                                verifyCodeAndTestIntegrity(repoRoot, delta, issues);
                                if (touchesPriorTests(repoRoot, delta)) reviewPublicContract(repoRoot,delta,issues);
                            }
                        }
                        maybeSignalMidVerifyHook();
                        if (!stateBefore.equals(captureLiveRepoState(repoRoot))) {
                            issues.add("Repository state (worktree files, Git index, or HEAD) changed during scan; re-run scan on a stationary workspace.");
                        }
                    }
                    issues.forEach(System.err::println);
                    return issues.isEmpty() ? 0 : 1;
                });
            }
            if ("verify".equals(subcmd)) {
                LiveRepoState stateBefore = captureLiveRepoState(repoRoot);
                return maybeWithWorktreeIndex(repoRoot, worktreeMode, stateBefore.liveWorktreeTree, () -> {
                    StagedSnapshot snap = collectStagedSnapshot(repoRoot);
                    String expectedTree = worktreeMode ? stateBefore.liveWorktreeTree : stateBefore.realIndexTree;
                    if (!snap.head.equals(stateBefore.head) || !snap.tree.equals(expectedTree)) {
                        printRejectionBanner(List.of(
                            "Repository state changed while capturing verification snapshot; re-run verification on a stationary workspace."
                        ));
                        return 1;
                    }
                    if (worktreeMode && snap.allTouchedFiles.isEmpty()) {
                        maybeSignalMidVerifyHook();
                        if (!stateBefore.equals(captureLiveRepoState(repoRoot))) {
                            printRejectionBanner(List.of(
                                "Repository state (worktree files, Git index, or HEAD) changed during verification; re-run verification on a stationary workspace."
                            ));
                            return 1;
                        }
                        System.out.println("[EpiphyCommitGate] Worktree matches HEAD (clean); no uncommitted changes require post-edit archive.");
                        return 0;
                    }
                    List<String> errors = verifySnapshot(repoRoot, snap, true, expectedScope, stateBefore);
                    if (!errors.isEmpty()) {
                        printRejectionBanner(errors);
                        return 1;
                    }
                    System.out.println(
                        "[EpiphyCommitGate] " + (worktreeMode ? "Worktree post-edit" : "Pre-commit staged") +
                            " documentation & audit verification PASSED (tree=" + snap.tree + ")."
                    );
                    return 0;
                });
            }
            if ("record".equals(subcmd)) {
                LiveRepoState stateBefore = captureLiveRepoState(repoRoot);
                return maybeWithWorktreeIndex(repoRoot, worktreeMode, stateBefore.liveWorktreeTree, () -> recordAuditSnapshot(repoRoot, opts, worktreeMode, stateBefore));
            }
            if ("install-hooks".equals(subcmd)) {
                boolean force = "true".equalsIgnoreCase(opts.get("--force"));
                return installGitHooks(repoRoot, force);
            }
            System.err.println("[EpiphyCommitGate] Unknown subcommand: " + subcmd);
            printUsage();
            return 1;
        } catch (Exception ex) {
            System.err.println("[EpiphyCommitGate] Fatal error: " + ex.getMessage());
            return 1;
        }
    }

    private static void printUsage() {
        System.out.println("Usage: scan [--worktree] [--base <commit>], verify [--worktree], record [--worktree], install-hooks [--force]");
        System.out.println("  Actor identity format: --ai \"<Harness/Platform> / <Model-or-Agent-ID>\" --role \"<task-role>\"");
        System.out.println("  Modified tests: --test-contract preserved --reason ... OR --test-contract changed --previous ... --reason ... --replacement ... --evidence ...");
        System.out.println("  java \"-Dfile.encoding=UTF-8\" tools/EpiphyCommitGate.java verify [--worktree] [--repo <dir>]");
        System.out.println("  java \"-Dfile.encoding=UTF-8\" tools/EpiphyCommitGate.java record [--worktree] \\");
        System.out.println("       --ai \"<harness> / <model>\" --role <task-role> --changes <summary> --removed <removed-summary> \\");
        System.out.println("       --unfinished <boundaries> --doc-impact <doc-sync-details> \\");
        System.out.println("       --verification <executed-tests-and-build> [--repo <dir>]");
    }

    private static int installGitHooks(Path repoRoot, boolean forceOverride) throws IOException, InterruptedException {
        Path preCommitHook = repoRoot.resolve(".githooks/pre-commit");
        if (!Files.exists(repoRoot.resolve(".git")) || !Files.isRegularFile(preCommitHook)) {
            System.err.println("[EpiphyCommitGate] Missing .git metadata or .githooks/pre-commit under " + repoRoot);
            return 1;
        }
        // Query effective core.hooksPath across ALL Git scopes (system / global / local / worktree), not just --local,
        // so inherited global or team-wide hook configurations are never silently masked by a local override.
        GitResult checkRes = runGitAllowFailure(repoRoot, "config", "--show-scope", "--show-origin", "--get", "core.hooksPath");
        String effectiveScope = "effective";
        String effectiveOrigin = "<git-config>";
        String currentHooksPath = "";
        if (checkRes.exitCode == 0) {
            String line = checkRes.stdout.strip();
            String[] parts = line.split("\\t", 3);
            if (parts.length == 3) {
                effectiveScope = parts[0].trim();
                effectiveOrigin = parts[1].trim();
                currentHooksPath = parts[2].trim();
            } else {
                currentHooksPath = line;
            }
        } else if (checkRes.exitCode != 1) {
            GitResult fallbackRes = runGitAllowFailure(repoRoot, "config", "--get", "core.hooksPath");
            if (fallbackRes.exitCode != 0 && fallbackRes.exitCode != 1) {
                System.err.println("[EpiphyCommitGate] Failed to query effective git core.hooksPath: " + fallbackRes.stderr.trim());
                return 1;
            }
            if (fallbackRes.exitCode == 0) {
                currentHooksPath = fallbackRes.stdout.trim();
            }
        }

        String normalizedCurrent = currentHooksPath.replace('\\', '/').replaceAll("/+$", "");
        boolean alreadyLocalRepoHooks = false;
        if (!normalizedCurrent.isEmpty() && "local".equalsIgnoreCase(effectiveScope)) {
            if (".githooks".equals(normalizedCurrent)) {
                alreadyLocalRepoHooks = true;
            } else {
                try {
                    Path configuredPath = Paths.get(currentHooksPath);
                    if (!configuredPath.isAbsolute()) {
                        configuredPath = repoRoot.resolve(configuredPath);
                    }
                    alreadyLocalRepoHooks = configuredPath.toAbsolutePath().normalize()
                        .equals(repoRoot.resolve(".githooks").toAbsolutePath().normalize());
                } catch (Exception ignored) {
                }
            }
        }

        if (!normalizedCurrent.isEmpty() && !alreadyLocalRepoHooks && !forceOverride) {
            System.err.println(
                "[EpiphyCommitGate] Existing effective git core.hooksPath='" + currentHooksPath +
                    "' (scope=" + effectiveScope + ", origin=" + effectiveOrigin +
                    ") detected; refusing silent local overwrite. Chain `java -Dfile.encoding=UTF-8 tools/EpiphyCommitGate.java verify` " +
                    "from your existing pre-commit hook, or re-run with `--force` (`-PforceHooksPath=true`) to override locally."
            );
            return 1;
        }
        if (normalizedCurrent.isEmpty() && !forceOverride) {
            List<String> activeDefaultHooks = findActiveHooksInDefaultDir(repoRoot);
            if (!activeDefaultHooks.isEmpty()) {
                System.err.println(
                    "[EpiphyCommitGate] Existing active Git hook(s) " + activeDefaultHooks +
                        " detected in default `.git/hooks` directory; refusing silent `core.hooksPath=.githooks` switch that would bypass them. " +
                        "Chain `java -Dfile.encoding=UTF-8 tools/EpiphyCommitGate.java verify` from your existing hook, " +
                        "or re-run with `--force` (`-PforceHooksPath=true`) to switch to `.githooks`."
                );
                return 1;
            }
        }
        if (!alreadyLocalRepoHooks) {
            runGit(repoRoot, "config", "--local", "core.hooksPath", ".githooks");
        }
        preCommitHook.toFile().setExecutable(true);
        System.out.println("[EpiphyCommitGate] Configured local core.hooksPath=.githooks");
        return 0;
    }

    private static List<String> findActiveHooksInDefaultDir(Path repoRoot) throws IOException, InterruptedException {
        GitResult hooksPathRes = runGitAllowFailure(repoRoot, "rev-parse", "--git-path", "hooks");
        Path defaultHooksDir = hooksPathRes.exitCode == 0 && !hooksPathRes.stdout.isBlank()
            ? Paths.get(hooksPathRes.stdout.trim())
            : repoRoot.resolve(".git/hooks");
        if (!defaultHooksDir.isAbsolute()) {
            defaultHooksDir = repoRoot.resolve(defaultHooksDir).normalize();
        }
        if (!Files.isDirectory(defaultHooksDir)) {
            return List.of();
        }
        Set<String> ignoredMetadata = Set.of(".ds_store", "thumbs.db", "desktop.ini", "readme", "readme.md", ".gitkeep");
        List<String> active = new ArrayList<>();
        try (DirectoryStream<Path> stream = Files.newDirectoryStream(defaultHooksDir)) {
            for (Path entry : stream) {
                if (!Files.isRegularFile(entry)) {
                    continue;
                }
                String name = entry.getFileName().toString();
                String lower = name.toLowerCase(Locale.ROOT);
                if (lower.endsWith(".sample") || ignoredMetadata.contains(lower)) {
                    continue;
                }
                active.add(name);
            }
        }
        Collections.sort(active);
        return active;
    }

    private static void printRejectionBanner(List<String> errors) {
        System.err.println("========================================================================");
        System.err.println(" [EpiphyCommitGate] COMMIT BLOCKED (" + errors.size() + " violation(s))");
        System.err.println("========================================================================");
        for (int i = 0; i < errors.size(); i++) {
            System.err.println(" " + (i + 1) + ". " + errors.get(i));
        }
        System.err.println("------------------------------------------------------------------------");
        System.err.println(" Fix documentation/code issues above, restage (`git add`), and run:");
        System.err.println("   java \"-Dfile.encoding=UTF-8\" tools/EpiphyCommitGate.java record ...");
        System.err.println(" before executing `git commit`.");
        System.err.println("========================================================================");
    }

    private static int recordAuditSnapshot(
        Path repoRoot,
        Map<String, String> opts,
        boolean worktreeScope,
        LiveRepoState stateBefore
    ) throws IOException, InterruptedException {
        String expectedScope = worktreeScope ? SCOPE_WORKTREE : SCOPE_STAGED;
        String ai = opts.getOrDefault("--ai", "").trim();
        String role = opts.getOrDefault("--role", "").trim();
        String changes = opts.getOrDefault("--changes", "").trim();
        String removed = opts.getOrDefault("--removed", "").trim();
        String unfinished = opts.getOrDefault("--unfinished", "").trim();
        String docImpact = opts.getOrDefault("--doc-impact", "").trim();
        String verification = opts.getOrDefault("--verification", "").trim();

        List<String> fieldErrors = new ArrayList<>();
        validateActorIdentity("--ai", ai, fieldErrors);
        validateMeaningfulField("--role", role, fieldErrors);
        validateMeaningfulField("--changes", changes, fieldErrors);
        validateMeaningfulField("--removed", removed, fieldErrors);
        validateMeaningfulField("--unfinished", unfinished, fieldErrors);
        validateMeaningfulField("--doc-impact", docImpact, fieldErrors);
        validateMeaningfulField("--verification", verification, fieldErrors);
        if (!fieldErrors.isEmpty()) {
            printRejectionBanner(fieldErrors);
            return 1;
        }

        // 先对快照树的文档完整性与代码/测试质量执行全量校验（不含尚未写出的 audit JSON），拒绝为不合格快照签发留档
        StagedSnapshot snap = collectStagedSnapshot(repoRoot);
        String expectedTree = worktreeScope ? stateBefore.liveWorktreeTree : stateBefore.realIndexTree;
        if (!snap.head.equals(stateBefore.head) || !snap.tree.equals(expectedTree)) {
            printRejectionBanner(List.of(
                "Repository state changed while initializing audit snapshot; retry `record` on a stationary workspace."
            ));
            return 1;
        }
        List<String> contentErrors = verifySnapshot(repoRoot, snap, false, expectedScope, null);
        if (!contentErrors.isEmpty()) {
            printRejectionBanner(contentErrors);
            return 1;
        }

        Map<String,String> contract = new LinkedHashMap<>();
        if (touchesPriorTests(repoRoot,snap)) {
            for(String key:CONTRACT_FIELDS) contract.put(key,opts.getOrDefault("--"+key,"").trim());
            reviewContract(contract,fieldErrors);
            if(!fieldErrors.isEmpty()) {
                printRejectionBanner(fieldErrors);
                return 1;
            }
        }

        maybeSignalMidVerifyHook();
        if (!stateBefore.equals(captureLiveRepoState(repoRoot))) {
            printRejectionBanner(List.of(
                "Repository state (worktree files, Git index, or HEAD) changed during validation; retry `record` on a stationary workspace."
            ));
            return 1;
        }

        String branch = resolveBranchName(repoRoot);
        String modVersion = resolveModVersionFromTree(repoRoot, snap.tree);
        OffsetDateTime now = OffsetDateTime.now();
        String stamp = now.format(DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss-SSS", Locale.ROOT));
        String scopeTag = worktreeScope ? "worktree" : "staged";

        Path auditDir = resolveAuditDir(repoRoot);
        Files.createDirectories(auditDir);
        String headShort = snap.head.length() > 12 ? snap.head.substring(0, 12) : snap.head;
        String treeShort = snap.tree.length() > 12 ? snap.tree.substring(0, 12) : snap.tree;

        StringBuilder json = new StringBuilder(1280);
        json.append("{\n");
        appendJsonStringField(json, "format", AUDIT_FORMAT_ID, true);
        appendJsonStringField(json, "time", now.format(DateTimeFormatter.ISO_OFFSET_DATE_TIME), true);
        appendJsonStringField(json, "scope", expectedScope, true);
        appendJsonStringField(json, "ai", ai, true);
        appendJsonStringField(json, "role", role, true);
        appendJsonStringField(json, "branch", branch, true);
        appendJsonStringField(json, "base", snap.head, true);
        appendJsonStringField(json, "tree", snap.tree, true);
        appendJsonStringField(json, "modVersion", modVersion, true);
        appendJsonArrayField(json, "files", new ArrayList<>(snap.allTouchedFiles), true);
        appendJsonArrayField(json, "deleted", new ArrayList<>(snap.deletedFiles), true);
        appendJsonStringField(json, "changes", changes, true);
        appendJsonStringField(json, "removed", removed, true);
        appendJsonStringField(json, "docImpact", docImpact, true);
        appendJsonStringField(json, "unfinished", unfinished, true);
        contract.forEach((key,value)->appendJsonStringField(json,key,value,true));
        appendJsonStringField(json, "verification", verification, false);
        json.append("}\n");

        // 严格只追加（Append-Only）：保留同一快照上此前所有 AI / 复核者的独立审计记录，以 CREATE_NEW 杜绝覆盖
        Path outFile = null;
        String payload = json.toString();
        for (int seq = 1; seq <= 9999; seq++) {
            String suffix = seq == 1 ? "" : ("-" + seq);
            Path candidate = auditDir.resolve(
                "audit-" + stamp + "-" + scopeTag + "-" + headShort + "-" + treeShort + suffix + ".json"
            );
            try {
                Files.writeString(candidate, payload, StandardCharsets.UTF_8, StandardOpenOption.CREATE_NEW);
                outFile = candidate;
                break;
            } catch (FileAlreadyExistsException ignored) {
            }
        }
        if (outFile == null) {
            throw new IOException("Unable to allocate unique append-only audit filename in " + auditDir);
        }

        List<String> finalVerify = new ArrayList<>();
        verifyPreCommitAuditRecord(repoRoot, snap, expectedScope, finalVerify);
        if (!stateBefore.equals(captureLiveRepoState(repoRoot))) {
            finalVerify.add("Repository state (worktree files, Git index, or HEAD) changed while writing audit record; record rolled back.");
        }
        if (!finalVerify.isEmpty()) {
            Files.deleteIfExists(outFile);
            printRejectionBanner(finalVerify);
            return 1;
        }
        System.out.println("[EpiphyCommitGate] Recorded & verified " + expectedScope + " audit: " + outFile);
        return 0;
    }

    private static List<String> verifySnapshot(
        Path repoRoot,
        StagedSnapshot snap,
        boolean requireAuditRecord,
        String expectedScope,
        LiveRepoState stateBefore
    ) throws IOException, InterruptedException {
        List<String> errors = new ArrayList<>();
        if (snap.allTouchedFiles.isEmpty()) {
            if (SCOPE_WORKTREE.equals(expectedScope)) {
                errors.add("No uncommitted worktree changes found relative to HEAD; nothing to record for WORKTREE scope.");
            } else {
                errors.add(
                    "No staged changes found in Git index (`git diff --cached` is empty). Stage files with `git add` for STAGED pre-commit recording, or pass `--worktree` for a WORKTREE post-edit archive."
                );
            }
            return errors;
        }

        if(snap.allTouchedFiles.stream().anyMatch(f -> f.toLowerCase(Locale.ROOT).endsWith(".md") || f.contains("/lang/"))
                || !snap.deletedFiles.isEmpty()) {
            List<String> findings = new ArrayList<>();
            checkTree(repoRoot,snap.tree,false,findings);
            if (!findings.isEmpty() && !EMPTY_HEAD.equals(snap.head)) {
                List<String> baseline = new ArrayList<>();
                checkTree(repoRoot,snap.head,false,baseline);
                // Old findings in untouched files stay visible to scan. Broken incoming links are new.
                findings.removeIf(issue -> baseline.contains(issue) &&
                    snap.allTouchedFiles.stream().noneMatch(path -> issue.startsWith(path + ":")
                        || (path.contains("/lang/") && issue.startsWith(path.substring(0,path.lastIndexOf('/')+1)))));
            }
            errors.addAll(findings);
        }
        verifyDocumentationCompleteness(repoRoot, snap, errors);
        verifyCodeAndTestIntegrity(repoRoot, snap, errors);
        if (requireAuditRecord) {
            verifyPreCommitAuditRecord(repoRoot, snap, expectedScope, errors);
        }
        if (stateBefore != null) {
            maybeSignalMidVerifyHook();
            if (!stateBefore.equals(captureLiveRepoState(repoRoot))) {
                errors.add(
                    "Repository state (worktree files, Git index, or HEAD) changed during verification; re-run verification on a stationary workspace."
                );
            }
        }
        return errors;
    }

    private static void verifyDocumentationCompleteness(
        Path repoRoot,
        StagedSnapshot snap,
        List<String> errors
    ) throws IOException, InterruptedException {
        // 1. 逐个检查所有暂存的非删除 Markdown 文档（读取 Git 暂存区真实 blob，而非未暂存的工作区文件）
        for (String relPath : snap.activeStagedFiles) {
            if (!relPath.toLowerCase(Locale.ROOT).endsWith(".md")) {
                continue;
            }
            String content = readStagedBlobText(repoRoot, relPath);
            inspectStagedMarkdown(relPath, content, errors);
        }

        // 2. 提取暂存生产源码的公开表面净变化（指令 / 配置项 / V7 能力 / Studio 参数与目标 / Java AST 语义契约快照）
        Set<String> addedSymbols = new LinkedHashSet<>();
        Set<String> removedSymbols = new LinkedHashSet<>();
        Set<String> apiAddedSymbols = new LinkedHashSet<>();
        Set<String> apiRemovedSymbols = new LinkedHashSet<>();
        for (String relPath : snap.allTouchedFiles) {
            if (!isProductionCodeFile(relPath)) {
                continue;
            }
            if (isPublicApiContractFile(relPath)) {
                diffPublicApiContract(repoRoot, snap, relPath, apiAddedSymbols, apiRemovedSymbols);
            }
            String diff = diffForPath(repoRoot,snap,relPath);
            for (String rawLine : diff.split("\r?\n")) {
                if (rawLine.startsWith("+++") || rawLine.startsWith("---") || rawLine.startsWith("@@")) {
                    continue;
                }
                if (rawLine.startsWith("+")) {
                    String body = rawLine.substring(1).trim();
                    if (!isCommentLine(body)) {
                        extractPublicSymbols(relPath, body, addedSymbols);
                    }
                } else if (rawLine.startsWith("-")) {
                    String body = rawLine.substring(1).trim();
                    if (!isCommentLine(body)) {
                        extractPublicSymbols(relPath, body, removedSymbols);
                    }
                }
            }
        }

        Set<String> netAdded = new LinkedHashSet<>(addedSymbols);
        netAdded.removeAll(removedSymbols);
        netAdded.addAll(apiAddedSymbols);
        Set<String> netRemoved = new LinkedHashSet<>(removedSymbols);
        netRemoved.removeAll(addedSymbols);
        netRemoved.addAll(apiRemovedSymbols);

        // 3. 中英文 README 契约同步：允许单语错别字或措辞润色；拦截配对缺失、单边增删正式文档导航入口、或公开能力变更只改单语 README
        boolean touchedZhReadme = snap.allTouchedFiles.contains("README.md");
        boolean touchedEnReadme = snap.allTouchedFiles.contains("README_EN.md");
        if (touchedZhReadme || touchedEnReadme) {
            String zhStaged = readTreeBlobOrNull(repoRoot, snap.tree, "README.md");
            String enStaged = readTreeBlobOrNull(repoRoot, snap.tree, "README_EN.md");
            String zhBase = EMPTY_HEAD.equals(snap.head) ? null : readTreeBlobOrNull(repoRoot, snap.head, "README.md");
            String enBase = EMPTY_HEAD.equals(snap.head) ? null : readTreeBlobOrNull(repoRoot, snap.head, "README_EN.md");
            boolean hadPair = (zhBase != null && enBase != null) || (zhStaged != null && enStaged != null);
            if (hadPair && (zhStaged == null || enStaged == null)) {
                errors.add("Bilingual README drift: paired `README.md` and `README_EN.md` must both remain present in the commit tree.");
            } else if (zhStaged != null && enStaged != null) {
                if (touchedZhReadme != touchedEnReadme && (!netAdded.isEmpty() || !netRemoved.isEmpty())) {
                    errors.add(
                        "Bilingual README drift: public surface changed (added=" + netAdded + ", removed=" + netRemoved +
                            ") while only one README language was updated (README.md=" + touchedZhReadme +
                            ", README_EN.md=" + touchedEnReadme + ")."
                    );
                }
                Set<String> stagedDivergence = symmetricDifference(
                    extractFormalDocTargets("README.md", zhStaged),
                    extractFormalDocTargets("README_EN.md", enStaged)
                );
                Set<String> baseDivergence = (zhBase != null && enBase != null)
                    ? symmetricDifference(
                        extractFormalDocTargets("README.md", zhBase),
                        extractFormalDocTargets("README_EN.md", enBase)
                    )
                    : Set.of();
                stagedDivergence.removeAll(baseDivergence);
                if (!stagedDivergence.isEmpty()) {
                    errors.add(
                        "Bilingual README drift: documentation navigation targets diverged between `README.md` and `README_EN.md`: " +
                            stagedDivergence
                    );
                }
            }
        }

        // 4. 公开能力表面变更必须体现在正式文档内容中（若净删除公开项还必须登记 migration-ledger.md）
        if (!netAdded.isEmpty() || !netRemoved.isEmpty()) {
            Map<String, String> updatedFormalDocs = new LinkedHashMap<>();
            int substantiveDocLines = 0;
            for (String f : snap.activeStagedFiles) {
                if (isFormalDocumentationFile(f)) {
                    String docText = readStagedBlobText(repoRoot, f);
                    if (isAuditArchiveIndexDoc(f, docText)) {
                        continue;
                    }
                    updatedFormalDocs.put(f, docText);
                    substantiveDocLines += countChangedNonBlankLines(repoRoot, snap, f);
                }
            }
            if (updatedFormalDocs.isEmpty() || substantiveDocLines < 1) {
                errors.add(
                    "Public surface changed without complete documentation update (added=" + netAdded +
                        ", removed=" + netRemoved + "). Update `README.md` + `README_EN.md`, `docs/*.md`, or `docs/migration-ledger.md` before committing."
                );
            } else if (!netAdded.isEmpty()) {
                String combinedLower = String.join("\n", updatedFormalDocs.values()).toLowerCase(Locale.ROOT);
                List<String> undocumentedAdded = new ArrayList<>();
                for (String sym : netAdded) {
                    String bare = sym.substring(sym.indexOf(':') + 1).trim();
                    if (!bare.isEmpty() && !combinedLower.contains(bare.toLowerCase(Locale.ROOT))) {
                        undocumentedAdded.add(sym);
                    }
                }
                if (!undocumentedAdded.isEmpty()) {
                    errors.add(
                        "Public surface changed without complete documentation update: staged docs do not mention added identifiers " +
                            undocumentedAdded + "."
                    );
                }
            }
            if (!netRemoved.isEmpty() && !snap.activeStagedFiles.contains("docs/migration-ledger.md")) {
                errors.add(
                    "Public capability/command/config/Studio parameters were removed (" + netRemoved +
                        ") without recording an entry in `docs/migration-ledger.md` (Charter §6.4)."
                );
            }
        }
    }

    private static void inspectStagedMarkdown(
        String relPath,
        String content,
        List<String> errors
    ) {
        if (content.trim().isEmpty()) {
            errors.add(relPath + ": staged Markdown document is empty.");
            return;
        }
        boolean isHistoricalOrCounterexample = isDatedAuditCandidatePath(relPath)
            || relPath.startsWith("docs/archive/")
            || relPath.endsWith("/counterexamples.md");

        String[] lines = content.split("\r?\n", -1);
        char openFenceChar = 0;
        int openFenceLen = 0;
        int openFenceStartLine = -1;
        boolean insideBannedExamplesBlock = false;

        int prevHeadingLevel = 0;
        int prevHeadingLine = -1;
        String prevHeadingTitle = "";
        boolean hasContentSinceHeading = true;

        for (int i = 0; i < lines.length; i++) {
            int lineNo = i + 1;
            String raw = lines[i];
            String trimmed = raw.trim();

            if (trimmed.contains("<!-- charter-banned-examples-start -->")) {
                insideBannedExamplesBlock = true;
            }
            if (trimmed.contains("<!-- charter-banned-examples-end -->")) {
                insideBannedExamplesBlock = false;
            }

            FenceMarker fence = parseFenceMarker(trimmed);
            if (openFenceLen == 0) {
                if (fence != null) {
                    openFenceChar = fence.ch;
                    openFenceLen = fence.len;
                    openFenceStartLine = lineNo;
                    hasContentSinceHeading = true;
                    continue;
                }
            } else {
                hasContentSinceHeading = true;
                if (fence != null && fence.ch == openFenceChar && fence.len >= openFenceLen && fence.hasNoInfoString) {
                    openFenceChar = 0;
                    openFenceLen = 0;
                    openFenceStartLine = -1;
                }
                continue;
            }

            if (trimmed.isEmpty()) {
                continue;
            }

            Matcher headingMatcher = ATX_HEADING.matcher(trimmed);
            if (headingMatcher.matches()) {
                int level = headingMatcher.group(1).length();
                String title = headingMatcher.group(2).trim();
                if (!isHistoricalOrCounterexample && prevHeadingLevel > 0 && !hasContentSinceHeading && level <= prevHeadingLevel) {
                    errors.add(relPath + ":" + prevHeadingLine + " contains an empty documentation section heading '" + prevHeadingTitle + "'.");
                }
                if (prevHeadingLevel > 0 && level > prevHeadingLevel) {
                    hasContentSinceHeading = true;
                }
                prevHeadingLevel = level;
                prevHeadingLine = lineNo;
                prevHeadingTitle = title;
                hasContentSinceHeading = false;
            } else if (!trimmed.startsWith("<!--")) {
                hasContentSinceHeading = true;
            }

            String withoutInlineCode = stripInlineCode(raw);

            // 未完成占位符检测
            if (!isHistoricalOrCounterexample && !insideBannedExamplesBlock) {
                Matcher enPh = EN_PLACEHOLDER.matcher(withoutInlineCode);
                if (enPh.find()) {
                    errors.add(relPath + ":" + lineNo + " contains unfinished documentation placeholder '" + enPh.group() + "'.");
                }
                Matcher zhPh = ZH_PLACEHOLDER.matcher(withoutInlineCode);
                if (zhPh.find()) {
                    errors.add(relPath + ":" + lineNo + " contains unfinished documentation placeholder '" + zhPh.group() + "'.");
                }
            }

        }

        if (openFenceLen > 0) {
            errors.add(relPath + ":" + openFenceStartLine + " has an unclosed Markdown fenced code block.");
        }
        if (!isHistoricalOrCounterexample && prevHeadingLevel > 0 && !hasContentSinceHeading) {
            errors.add(relPath + ":" + prevHeadingLine + " ends with an empty documentation section heading '" + prevHeadingTitle + "'.");
        }

        if ("docs/migration-ledger.md".equals(relPath)) {
            verifyMigrationLedgerTable(relPath, lines, errors);
        }
        if (isDatedAuditCandidatePath(relPath)) {
            verifyDatedAuditDocumentHeader(relPath, lines, errors);
        }
    }

    // All paths and contents come from one immutable tree, including unchanged incoming links.
    private record Reference(String from, int line, String target, boolean navigation) {}
    private static final Pattern EXPLICIT_ID = Pattern.compile("(?i)<(?:a|h[1-6])\\b[^>]*?\\b(?:name|id)=[\"']([^\"']+)[\"']");
    private record LangPlaceholderParseResult(List<String> argumentSlots, List<String> invalidTokens) {}

    /**
     * 统一解析 Minecraft {@code TranslatableContents} 实际支持的本地化占位符语法：
     * 仅允许转义字面量 {@code %%}、顺序字符串占位符 {@code %s} 与 1-based 显式位置占位符 {@code %<1-9><0-9>*$s}；
     * 其余任何未转义 {@code %} 序列（如 {@code %.2f}、{@code %02d}、{@code %1$04d}、{@code %b}、{@code %x}、{@code %0$s}、{@code %-4s} 或孤立 {@code %}）
     * 均视为不支持的格式符。
     */
    private static LangPlaceholderParseResult parseMinecraftLangPlaceholders(String value) {
        List<String> args = new ArrayList<>();
        List<String> invalid = new ArrayList<>();
        int implicit = 1;
        int len = value.length();
        int i = 0;
        while (i < len) {
            if (value.charAt(i) != '%') {
                i++;
                continue;
            }
            if (i + 1 >= len) {
                invalid.add("%");
                break;
            }
            char next = value.charAt(i + 1);
            if (next == '%') {
                i += 2;
                continue;
            }
            if (next == 's') {
                args.add((implicit++) + "s");
                i += 2;
                continue;
            }
            if (next >= '1' && next <= '9') {
                int j = i + 1;
                while (j < len && value.charAt(j) >= '0' && value.charAt(j) <= '9') {
                    j++;
                }
                if (j + 1 < len && value.charAt(j) == '$' && value.charAt(j + 1) == 's') {
                    String idxStr = value.substring(i + 1, j);
                    try {
                        int parsedIdx = Integer.parseInt(idxStr);
                        if (parsedIdx > 0) {
                            args.add(parsedIdx + "s");
                            i = j + 2;
                            continue;
                        }
                    } catch (NumberFormatException ignored) {
                        // 超出 Java 32 位有符号整数上限（Minecraft TranslatableContents 使用 Integer.parseInt 解析）
                    }
                }
            }
            int end = i + 1;
            while (end < len && !Character.isWhitespace(value.charAt(end))) {
                char c = value.charAt(end);
                end++;
                if (Character.isLetter(c) || c == '%') {
                    break;
                }
            }
            invalid.add(value.substring(i, end));
            i = end;
        }
        Collections.sort(args);
        return new LangPlaceholderParseResult(args, invalid);
    }

    private static boolean isManagedLangCatalogPath(String rel) {
        return rel.contains("/src/main/resources/assets/") && rel.matches(".*/lang/(en_us|zh_cn)\\.json");
    }

    private static void checkLanguages(Map<String,String> blobs, List<String> errors) {
        for (String file : blobs.keySet()) {
            if (!file.endsWith("/lang/en_us.json") && !file.endsWith("/lang/zh_cn.json")) continue;
            String prefix = file.substring(0, file.lastIndexOf('/') + 1);
            if (!blobs.containsKey(prefix + "en_us.json") || !blobs.containsKey(prefix + "zh_cn.json")) {
                errors.add(prefix + "missing paired en_us or zh_cn catalog");
                continue;
            }
            if (!file.endsWith("en_us.json")) continue;
            Map<?,?> en = (Map<?,?>) MiniJsonParser.parse(blobs.get(file));
            Map<?,?> zh = (Map<?,?>) MiniJsonParser.parse(blobs.get(prefix+"zh_cn.json"));
            Set<Object> keys = new LinkedHashSet<>(en.keySet());
            keys.addAll(zh.keySet());
            for (Object key : keys) {
                if (!(en.get(key) instanceof String a) || !(zh.get(key) instanceof String b)) {
                    errors.add(prefix + key + " missing translation or incompatible placeholders");
                    continue;
                }
                LangPlaceholderParseResult pa = parseMinecraftLangPlaceholders(a);
                LangPlaceholderParseResult pb = parseMinecraftLangPlaceholders(b);
                if (!pa.invalidTokens().isEmpty() || !pb.invalidTokens().isEmpty()) {
                    List<String> bad = new ArrayList<>(pa.invalidTokens());
                    bad.addAll(pb.invalidTokens());
                    errors.add(prefix + key + " uses non-%s printf specifier unsupported by Minecraft lang strings: " + bad);
                } else if (!pa.argumentSlots().equals(pb.argumentSlots())) {
                    errors.add(prefix + key + " missing translation or incompatible placeholders");
                }
            }
        }
    }

    private static String slug(String title) {
        return title.replaceAll("\\s+#+$", "").replaceAll("<[^>]*>", "")
            .replaceAll("\\[([^]]+)]\\([^)]*\\)", "$1")
            .replaceAll("(?<!\\w)_([^_]+)_(?!\\w)", "$1")
            .trim().toLowerCase(Locale.ROOT).replaceAll("[^\\p{L}\\p{M}\\p{N}_ -]", "").replace(' ', '-');
    }

    private static void indexPage(String name, String source, Map<String,Set<String>> anchors, List<Reference> links) {
        Set<String> ids = new LinkedHashSet<>();
        anchors.put(name, ids);
        FenceMarker open = null;
        int line = 0;
        boolean comment = false;
        for (String raw : source.split("\\R")) {
            line++;
            String text = raw.strip();
            FenceMarker fence = parseFenceMarker(text);
            if (open != null) {
                if (fence != null && open.ch == fence.ch && fence.len >= open.len && fence.hasNoInfoString) open = null;
                continue;
            }
            if (fence != null) { open = fence; continue; }
            if (comment) {
                int end = raw.indexOf("-->");
                if (end < 0) continue;
                raw = raw.substring(end + 3);
                comment = false;
            }
            raw = raw.replaceAll("<!--.*?-->", "");
            int start = raw.indexOf("<!--");
            if (start >= 0) { comment = true; raw = raw.substring(0,start); }
            Matcher h = ATX_HEADING.matcher(raw.strip());
            if (h.matches()) {
                String stem = slug(h.group(2));
                int suffix = 0;
                String id = stem;
                while (!ids.add(id)) id = stem + "-" + (++suffix);
            }
            String visible = stripInlineCode(raw);
            Matcher explicit = EXPLICIT_ID.matcher(visible);
            while (explicit.find()) ids.add(explicit.group(1));
            Matcher link = MD_LINK.matcher(maskInlineCodeForLinks(raw));
            while (link.find()) {
                boolean isImage = "!".equals(link.group(1));
                boolean hasVisibleLabel = !link.group(2).trim().isEmpty();
                links.add(new Reference(name, line, link.group(3).trim(), !isImage && hasVisibleLabel));
            }
        }
    }

    // Follow valid navigation backwards. Moving the guide or adding an index is harmless.
    private static void checkHandoff(Map<String,Set<String>> anchors, Map<String,Set<String>> incoming,
                                     List<String> errors) {
        Set<String> reachable = new LinkedHashSet<>();
        anchors.forEach((page, ids) -> {
            if (ids.contains("engineering-handoff")) reachable.add(page);
        });
        if (reachable.size() > 1) errors.add("Ambiguous engineering handoff pages: " + reachable);
        var queue = new java.util.ArrayDeque<>(reachable);
        while (!queue.isEmpty()) {
            for (String from : incoming.getOrDefault(queue.remove(), Set.of())) {
                if (reachable.add(from)) queue.add(from);
            }
        }
        for (String entry : List.of("CONTRIBUTING.md", "AGENTS.md", "README-LLM.md")) {
            if (!reachable.contains(entry)) errors.add(entry + ": unreachable engineering handoff");
        }
    }

    private static void checkTree(Path root, String tree, boolean full, List<String> errors)
        throws IOException, InterruptedException {
        Set<String> paths = new LinkedHashSet<>();
        Map<String,String> ids = new LinkedHashMap<>();
        int sources = 0, fileCount = 0;
        for (String row : runGit(root,"ls-tree","-rz",tree).stdout.split("\\x00")) {
            int sep = row.indexOf('\t');
            if (sep < 0) continue;
            String name = row.substring(sep+1);
            fileCount++;
            paths.add(name);
            for (int i=name.indexOf('/');i>=0;i=name.indexOf('/',i+1)) paths.add(name.substring(0,i));
            if (isProductionCodeFile(name)) sources++;
            if (name.toLowerCase(Locale.ROOT).endsWith(".md") || isManagedLangCatalogPath(name))
                ids.put(name,row.substring(row.lastIndexOf(' ',sep)+1,sep));
        }
        Map<String,String> blobs = new LinkedHashMap<>();
        Process batch = new ProcessBuilder("git","cat-file","--batch").directory(root.toFile())
            .redirectError(ProcessBuilder.Redirect.INHERIT).start();
        try (var in = new java.io.BufferedInputStream(batch.getInputStream()); var out = batch.getOutputStream()) {
            for (var e : ids.entrySet()) {
                out.write((e.getValue()+"\n").getBytes(StandardCharsets.US_ASCII));
                out.flush();
                StringBuilder header = new StringBuilder();
                for (int c; (c=in.read())!='\n'; ) {
                    if (c<0) throw new IOException("No Git blob for " + e.getKey());
                    header.append((char)c);
                }
                int len = Integer.parseInt(header.substring(header.lastIndexOf(" ")+1));
                byte[] data = in.readNBytes(len);
                if (data.length!=len || in.read()!='\n') throw new IOException("Incomplete blob " + e.getKey());
                blobs.put(e.getKey(),new String(data,StandardCharsets.UTF_8));
            }
        } finally {
            if (batch.waitFor()!=0) throw new IOException("Git object reader failed");
        }
        Map<String,Set<String>> anchors = new LinkedHashMap<>();
        List<Reference> links = new ArrayList<>();
        for(var e:blobs.entrySet()) {
            if(e.getKey().endsWith(".json")) continue;
            indexPage(e.getKey(),e.getValue(),anchors,links);
            if(full) {
                inspectStagedMarkdown(e.getKey(),e.getValue(),errors);
            } else if (isDatedAuditCandidatePath(e.getKey())) {
                verifyDatedAuditDocumentHeader(e.getKey(), e.getValue().split("\r?\n", -1), errors);
            }
        }
        checkLanguages(blobs,errors);
        Map<String,Set<String>> incoming = new LinkedHashMap<>();
        Map<String,Set<String>> outgoing = new LinkedHashMap<>();
        for(Reference link:links) {
            String s=link.target;
            int title=s.indexOf(" \"");
            if(title>=0) s=s.substring(0,title);
            if(s.startsWith("<") && s.endsWith(">")) s=s.substring(1,s.length()-1);
            if(s.matches("^[a-zA-Z][a-zA-Z0-9+.-]*:.*") || s.startsWith("//")) continue;
            int hash=s.indexOf('#');
            String frag=hash<0 ? "" : s.substring(hash+1);
            String path=(hash<0?s:s.substring(0,hash)).split("\\?",-1)[0];
            String at=link.from+":"+link.line+" ";
            try {
                path=java.net.URLDecoder.decode(path.replace("+","%2B"),StandardCharsets.UTF_8);
                frag=java.net.URLDecoder.decode(frag.replace("+","%2B"),StandardCharsets.UTF_8);
                Path base=Path.of(link.from);
                String target=path.isEmpty()?link.from:(path.startsWith("/")?Path.of(path.substring(1)):
                    base.resolveSibling(path)).normalize().toString().replace('\\','/');
                if (!target.isEmpty() && !paths.contains(target))
                    errors.add(at+"broken relative documentation link -> "+target);
                else if (!frag.isEmpty() && anchors.containsKey(target) && !anchors.get(target).contains(frag))
                    errors.add(at+"broken Markdown anchor -> "+target+"#"+frag);
                else if (link.navigation && anchors.containsKey(target)) {
                    incoming.computeIfAbsent(target, ignored -> new LinkedHashSet<>()).add(link.from);
                    outgoing.computeIfAbsent(link.from, ignored -> new LinkedHashSet<>()).add(target);
                }
            } catch(IllegalArgumentException ex) {
                errors.add(at+"invalid local link "+s);
            }
        }
        checkHandoff(anchors, incoming, errors);
        checkAuditArchiveIndex(anchors, outgoing, errors);
        if(full) System.out.printf("tree=%s files=%d sourceInventory=%d markdown=%d links=%d catalogs=%d%n",
            tree, fileCount,sources,anchors.size(),links.size(),blobs.size()-anchors.size());
    }

    private static void checkAuditArchiveIndex(
        Map<String, Set<String>> anchors,
        Map<String, Set<String>> outgoing,
        List<String> errors
    ) {
        Set<String> datedReports = new LinkedHashSet<>();
        Set<String> archiveIndexPages = new LinkedHashSet<>();
        Set<String> archiveSubindexPages = new LinkedHashSet<>();
        Set<String> handoffPages = new LinkedHashSet<>();
        anchors.forEach((page, ids) -> {
            if (isDatedAuditReportPath(page)) {
                datedReports.add(page);
            } else {
                if (ids.contains("audit-archive-index")) {
                    archiveIndexPages.add(page);
                }
                if (ids.contains("audit-archive-subindex")) {
                    archiveSubindexPages.add(page);
                }
            }
            if (ids.contains("engineering-handoff")) {
                handoffPages.add(page);
            }
        });
        if (datedReports.isEmpty()) {
            return;
        }
        if (archiveIndexPages.isEmpty()) {
            for (String report : datedReports) {
                errors.add(report + ": missing audit archive index page declaring anchor 'audit-archive-index'.");
            }
            return;
        }
        if (archiveIndexPages.size() > 1) {
            errors.add("Ambiguous audit archive index pages declaring 'audit-archive-index': " + archiveIndexPages);
            return;
        }
        String indexPage = archiveIndexPages.iterator().next();

        if (!handoffPages.isEmpty()) {
            Set<String> fromHandoff = new LinkedHashSet<>(handoffPages);
            var hq = new java.util.ArrayDeque<>(handoffPages);
            while (!hq.isEmpty()) {
                for (String next : outgoing.getOrDefault(hq.remove(), Set.of())) {
                    if (fromHandoff.add(next)) {
                        hq.add(next);
                    }
                }
            }
            if (!fromHandoff.contains(indexPage)) {
                errors.add(indexPage + ": audit archive index is unreachable from engineering-handoff.");
            }
        }

        Set<String> indexedReports = new LinkedHashSet<>();
        Set<String> visitedIndexNodes = new LinkedHashSet<>();
        visitedIndexNodes.add(indexPage);
        var iq = new java.util.ArrayDeque<String>();
        iq.add(indexPage);
        while (!iq.isEmpty()) {
            String cur = iq.remove();
            for (String next : outgoing.getOrDefault(cur, Set.of())) {
                if (isDatedAuditReportPath(next)) {
                    indexedReports.add(next);
                } else if (archiveSubindexPages.contains(next) && visitedIndexNodes.add(next)) {
                    iq.add(next);
                }
            }
        }
        for (String report : datedReports) {
            if (!indexedReports.contains(report)) {
                errors.add(report + ": dated audit report is missing from the audit archive index (" + indexPage + ").");
            }
        }
    }

    private static boolean touchesPriorTests(Path root, StagedSnapshot snap) throws IOException,InterruptedException {
        if(EMPTY_HEAD.equals(snap.head) || snap.allTouchedFiles.stream().noneMatch(EpiphyCommitGate::isTestCodeFile)) return false;
        String names=runGit(root,"diff","--no-renames","--diff-filter=MDT","--name-only","-z",snap.head,snap.tree).stdout;
        for(String name:names.split("\\x00")) if(isTestCodeFile(name)) return true;
        return false;
    }

    private static final List<String> CONTRACT_FIELDS =
        List.of("test-contract","reason","previous","replacement","evidence");

    private static void reviewContract(Map<String,?> fields,List<String> errors) {
        String mode=asString(fields.get("test-contract"));
        if(!"changed".equals(mode) && !"preserved".equals(mode)) {
            errors.add("Existing tests changed: use --test-contract preserved --reason ... or changed with --previous --reason --replacement --evidence.");
            return;
        }
        validateMeaningfulField("reason",asString(fields.get("reason")),errors);
        if("changed".equals(mode)) {
            for(String key:List.of("previous","replacement","evidence"))
                validateMeaningfulField(key,asString(fields.get(key)),errors);
            if(java.util.Objects.equals(fields.get("previous"),fields.get("replacement")))
                errors.add("Changed test contract must distinguish previous and replacement.");
        }
    }


    private static void verifyMigrationLedgerTable(String relPath, String[] lines, List<String> errors) {
        int dataRows = 0;
        for (int i = 0; i < lines.length; i++) {
            String trimmed = lines[i].trim();
            if (!trimmed.startsWith("|") || !trimmed.endsWith("|")) {
                continue;
            }
            String[] rawCells = trimmed.substring(1, trimmed.length() - 1).split("\\|", -1);
            List<String> cells = new ArrayList<>(rawCells.length);
            for (String c : rawCells) {
                cells.add(c.trim());
            }
            if (cells.isEmpty()) {
                continue;
            }
            boolean isSeparator = cells.stream().allMatch(c -> c.matches("^:?-{3,}:?$"));
            if (isSeparator || "ID".equalsIgnoreCase(cells.get(0))) {
                continue;
            }
            // 仅校验台账主表（首列以 ML- 或大写字母+连字符编号开头，或该表正好是 7 列迁移表）
            if (cells.size() != 7) {
                errors.add(relPath + ":" + (i + 1) + " migration ledger row must have exactly 7 columns, got " + cells.size() + ".");
                continue;
            }
            dataRows++;
            for (int col = 0; col < 7; col++) {
                String val = cells.get(col);
                if (val.isEmpty() || "TBD".equalsIgnoreCase(val) || "TODO".equalsIgnoreCase(val)) {
                    errors.add(relPath + ":" + (i + 1) + " column " + (col + 1) + " in migration ledger must not be empty or TBD/TODO.");
                }
            }
            String changeType = stripBackticks(cells.get(2));
            String reviewState = stripBackticks(cells.get(6));
            if (!LEDGER_TYPES.contains(changeType)) {
                errors.add(relPath + ":" + (i + 1) + " invalid migration change type '" + changeType + "' (expected REMOVED/CHANGED/REPLACED).");
            }
            if (!LEDGER_STATES.contains(reviewState)) {
                errors.add(relPath + ":" + (i + 1) + " invalid migration review status '" + reviewState + "' (expected VERIFIED/APPROVED_REMOVED/IN_PROGRESS).");
            }
        }
        if (dataRows == 0) {
            errors.add(relPath + " must contain at least one 7-column migration ledger data row.");
        }
    }

    private static void verifyCodeAndTestIntegrity(
        Path repoRoot,
        StagedSnapshot snap,
        List<String> errors
    ) throws IOException, InterruptedException {
        for (String relPath : snap.activeStagedFiles) {
            boolean prod = isProductionCodeFile(relPath);
            boolean test = isTestCodeFile(relPath);
            if (!prod && !test) {
                continue;
            }
            String diff = diffForPath(repoRoot,snap,relPath);
            for (String rawLine : diff.split("\r?\n")) {
                if (!rawLine.startsWith("+") || rawLine.startsWith("+++")) {
                    continue;
                }
                String body = rawLine.substring(1).trim();
                if (isCommentLine(body)) {
                    continue;
                }
                if (prod) {
                    if (body.contains("TODO(")
                        || body.contains("NotImplementedError")
                        || body.contains("UnsupportedOperationException(\"TODO")) {
                        errors.add(relPath + ": staged production code introduces unfinished stub (`TODO(...)` / `NotImplementedError`).");
                    }
                }
                if (test) {
                    if (body.startsWith("@Disabled")
                        || body.startsWith("@Ignore")
                        || body.contains("assertTrue(true)")
                        || body.contains("assertFalse(false)")) {
                        errors.add(relPath + ": staged test code introduces disabled test or tautological constant assertion.");
                    }
                }
            }
        }

        for (String deleted : snap.deletedFiles) {
            if (!isTestCodeFile(deleted)) {
                continue;
            }
            int slash = deleted.indexOf('/');
            String modulePrefix = slash > 0 ? deleted.substring(0, slash + 1) : "";
            boolean hasReplacementTestInModule = snap.activeStagedFiles.stream()
                .anyMatch(f -> f.startsWith(modulePrefix) && isTestCodeFile(f));
            if (!hasReplacementTestInModule) {
                errors.add("Deleted test file '" + deleted + "' without any active staged test update in the same module.");
            }
        }

        verifyInternalJvmTypeReferences(repoRoot, snap, errors);
    }

    private static void verifyInternalJvmTypeReferences(
        Path repoRoot,
        StagedSnapshot snap,
        List<String> errors
    ) throws IOException, InterruptedException {
        List<String> prodToInspect = new ArrayList<>();
        for (String relPath : snap.activeStagedFiles) {
            if (isProductionCodeFile(relPath)) {
                prodToInspect.add(relPath);
            }
        }
        if (prodToInspect.isEmpty()) {
            return;
        }
        Set<String> allTreeProdPaths = new LinkedHashSet<>();
        for (String row : runGit(repoRoot, "ls-tree", "-rz", snap.tree).stdout.split("\\x00")) {
            int sep = row.indexOf('\t');
            if (sep < 0) continue;
            String p = row.substring(sep + 1);
            if (isProductionCodeFile(p)) {
                allTreeProdPaths.add(p);
            }
        }
        for (String relPath : prodToInspect) {
            String content = readTreeBlobOrNull(repoRoot, snap.tree, relPath);
            if (content == null || content.isEmpty()) continue;
            int lineNo = 0;
            for (String rawLine : content.split("\r?\n", -1)) {
                lineNo++;
                String trimmed = rawLine.trim();
                if (isCommentLine(trimmed)) continue;
                Matcher m = INTERNAL_JVM_TYPE_REF.matcher(rawLine);
                while (m.find()) {
                    String ref = m.group(1);
                    boolean startsL = ref.startsWith("L");
                    boolean endsSemi = ref.endsWith(";");
                    if (startsL != endsSemi) continue;
                    String internalName = startsL ? ref.substring(1, ref.length() - 1) : ref;
                    int dollar = internalName.indexOf('$');
                    String topInternal = dollar > 0 ? internalName.substring(0, dollar) : internalName;
                    if (!internalJvmTypeExistsInTree(repoRoot, snap.tree, allTreeProdPaths, topInternal)) {
                        errors.add(
                            relPath + ":" + lineNo + " contains dangling internal JVM type reference '" + ref +
                                "' (target class '" + topInternal + "' not found in commit tree)."
                        );
                    }
                }
            }
        }
    }

    private static boolean internalJvmTypeExistsInTree(
        Path repoRoot,
        String tree,
        Set<String> allTreeProdPaths,
        String topInternalName
    ) throws IOException, InterruptedException {
        String javaSuffix = "/" + topInternalName + ".java";
        String ktSuffix = "/" + topInternalName + ".kt";
        String javaRoot = "src/main/java/" + topInternalName + ".java";
        String ktRoot = "src/main/kotlin/" + topInternalName + ".kt";
        for (String p : allTreeProdPaths) {
            if (p.endsWith(javaSuffix) || p.endsWith(ktSuffix) || p.equals(javaRoot) || p.equals(ktRoot)) {
                return true;
            }
        }
        // Fallback for Kotlin multi-declaration files in the same package directory
        int lastSlash = topInternalName.lastIndexOf('/');
        if (lastSlash > 0) {
            String pkgDir = "/" + topInternalName.substring(0, lastSlash + 1);
            String simpleName = topInternalName.substring(lastSlash + 1);
            Pattern ktDecl = Pattern.compile("\\b(?:class|interface|object)\\s+" + Pattern.quote(simpleName) + "\\b");
            for (String p : allTreeProdPaths) {
                if (p.endsWith(".kt") && p.contains(pkgDir)) {
                    String ktSrc = readTreeBlobOrNull(repoRoot, tree, p);
                    if (ktSrc != null && ktDecl.matcher(ktSrc).find()) {
                        return true;
                    }
                }
            }
        }
        return false;
    }

    private record MatchedAuditEntry(Path path, Map<String, Object> record) {
    }

    private static void verifyPreCommitAuditRecord(
        Path repoRoot,
        StagedSnapshot snap,
        String expectedScope,
        List<String> errors
    ) throws IOException, InterruptedException {
        Path auditDir = resolveAuditDir(repoRoot);
        if (!Files.isDirectory(auditDir)) {
            errors.add(
                "Missing `.git/epiphy-audit` directory `" + auditDir + "` for scope=" + expectedScope +
                    ", HEAD=" + snap.head + ", tree=" + snap.tree + "."
            );
            return;
        }

        List<MatchedAuditEntry> matchedForScope = new ArrayList<>();
        List<MatchedAuditEntry> matchedWrongScope = new ArrayList<>();
        List<Path> jsonFiles = new ArrayList<>();
        try (DirectoryStream<Path> stream = Files.newDirectoryStream(auditDir, "*.json")) {
            for (Path p : stream) {
                jsonFiles.add(p);
            }
        }
        jsonFiles.sort(java.util.Comparator.comparing(p -> p.getFileName().toString()));
        for (Path p : jsonFiles) {
            String raw = Files.readString(p, StandardCharsets.UTF_8);
            Map<String, Object> parsed;
            try {
                Object root = MiniJsonParser.parse(raw);
                if (!(root instanceof Map<?, ?>)) {
                    continue;
                }
                @SuppressWarnings("unchecked")
                Map<String, Object> map = (Map<String, Object>) root;
                parsed = map;
            } catch (RuntimeException ignored) {
                continue;
            }
            String base = asString(parsed.get("base"));
            String tree = asString(parsed.get("tree"));
            if (snap.head.equals(base) && snap.tree.equals(tree)) {
                String scope = asString(parsed.get("scope"));
                if (expectedScope.equals(scope)) {
                    matchedForScope.add(new MatchedAuditEntry(p, parsed));
                } else {
                    matchedWrongScope.add(new MatchedAuditEntry(p, parsed));
                }
            }
        }

        if (matchedForScope.isEmpty()) {
            if (!matchedWrongScope.isEmpty()) {
                List<String> wrongLabels = new ArrayList<>();
                for (MatchedAuditEntry wrong : matchedWrongScope) {
                    String foundScope = asString(wrong.record.get("scope"));
                    wrongLabels.add(wrong.path.getFileName() + " (scope=" + (foundScope.isEmpty() ? "<missing>" : foundScope) + ")");
                }
                errors.add(
                    "Audit stage isolation violation in `.git/epiphy-audit`: verification requires `" + expectedScope +
                        "` record for `(HEAD=" + snap.head + ", tree=" + snap.tree + ")`, but only found " + wrongLabels +
                        ". `WORKTREE` post-edit archives and `STAGED` pre-commit records belong to distinct lifecycle stages and cannot substitute for each other."
                );
            } else {
                errors.add(
                    "No `" + expectedScope + "` `.git/epiphy-audit/*.json` record matches current `(HEAD=" + snap.head +
                        ", tree=" + snap.tree + ")`. Every snapshot and stage requires its own matching `" + expectedScope + "` audit record."
                );
            }
            return;
        }

        boolean priorTestsTouched = touchesPriorTests(repoRoot, snap);
        for (MatchedAuditEntry entry : matchedForScope) {
            Path matchedPath = entry.path;
            Map<String, Object> matchedRecord = entry.record;
            String label = matchedPath.getFileName().toString();

            if (matchedRecord.containsKey("noteOnTiming") || label.contains("backfill")) {
                errors.add("Audit record `" + label + "` is marked as a post-commit backfill and cannot authorize a new snapshot.");
            }
            if (!AUDIT_FORMAT_ID.equals(asString(matchedRecord.get("format")))) {
                errors.add("Audit record `" + label + "` must follow fixed schema `format=\"" + AUDIT_FORMAT_ID + "\"`.");
            }
            String scope = asString(matchedRecord.get("scope"));
            if (!expectedScope.equals(scope)) {
                errors.add("Audit record `" + label + "` scope `" + scope + "` does not match required stage `" + expectedScope + "`.");
            }

            if (priorTestsTouched) {
                reviewContract(matchedRecord, errors);
            }
            validateActorIdentity(label + ":audit.ai", asString(matchedRecord.get("ai")), errors);
            validateMeaningfulField(label + ":audit.role", asString(matchedRecord.get("role")), errors);
            validateMeaningfulField(label + ":audit.time", asString(matchedRecord.get("time")), errors);
            validateMeaningfulField(label + ":audit.branch", asString(matchedRecord.get("branch")), errors);
            validateMeaningfulField(label + ":audit.modVersion", asString(matchedRecord.get("modVersion")), errors);
            validateMeaningfulField(label + ":audit.changes", asString(matchedRecord.get("changes")), errors);
            validateMeaningfulField(label + ":audit.removed", asString(matchedRecord.get("removed")), errors);
            validateMeaningfulField(label + ":audit.unfinished", asString(matchedRecord.get("unfinished")), errors);
            validateMeaningfulField(label + ":audit.docImpact", asString(matchedRecord.get("docImpact")), errors);
            validateMeaningfulField(label + ":audit.verification", asString(matchedRecord.get("verification")), errors);

            Set<String> recordedFiles = asSortedStringSet(matchedRecord.get("files"));
            if (!recordedFiles.equals(snap.allTouchedFiles)) {
                errors.add(
                    "Audit record `" + label + "` `files` list does not match snapshot files " +
                        "(expected=" + snap.allTouchedFiles + ", recorded=" + recordedFiles + ")."
                );
            }
            if (matchedRecord.containsKey("deleted")) {
                Set<String> recordedDeleted = asSortedStringSet(matchedRecord.get("deleted"));
                if (!recordedDeleted.equals(snap.deletedFiles)) {
                    errors.add(
                        "Audit record `" + label + "` `deleted` list does not match snapshot deletions " +
                            "(expected=" + snap.deletedFiles + ", recorded=" + recordedDeleted + ")."
                    );
                }
            } else if (!snap.deletedFiles.isEmpty()) {
                errors.add("Audit record `" + label + "` omits `deleted` list while deletions are present: " + snap.deletedFiles);
            }
        }
    }

    private static void validateMeaningfulField(String fieldName, String value, List<String> errors) {
        String clean = value == null ? "" : value.trim();
        if (clean.isEmpty()
            || TRIVIAL_FILLERS.contains(clean.toLowerCase(Locale.ROOT))
            || !clean.matches(".*[\\p{L}\\p{N}].*")) {
            errors.add("Field `" + fieldName + "` must provide non-placeholder substance; got '" + clean + "'.");
        }
    }

    private static void validateActorIdentity(String fieldName, String value, List<String> errors) {
        String clean = value == null ? "" : value.trim();
        Matcher m = STRUCTURED_ACTOR.matcher(clean);
        if (!m.matches()) {
            errors.add(
                "Field `" + fieldName + "` must follow fixed actor identity format `<Harness/Platform> / <Model-or-Agent-ID>` " +
                    "(e.g. `Google Antigravity / Antigravity Agent` or `OpenAI Codex / GPT-6`); got '" + clean + "'."
            );
            return;
        }
        String harness = m.group(1).trim();
        String model = (m.group(2) != null ? m.group(2) : m.group(3)).trim();
        if (harness.length() < 2 || model.length() < 2
            || ANONYMOUS_ACTORS.contains(harness.toLowerCase(Locale.ROOT))
            || ANONYMOUS_ACTORS.contains(model.toLowerCase(Locale.ROOT))) {
            errors.add(
                "Field `" + fieldName + "` must specify concrete harness and model/agent identifiers (non-anonymous); got '" + clean + "'."
            );
        }
    }

    private static void verifyDatedAuditDocumentHeader(String relPath, String[] lines, List<String> errors) {
        Matcher pathMatcher = DATED_AUDIT_PATH.matcher(relPath);
        if (!pathMatcher.matches()) {
            errors.add(relPath + ": shared audit document filename must follow `docs/audit-YYYY-MM-DD.md`.");
            return;
        }
        String expectedDate = pathMatcher.group(1);
        int limit = Math.min(lines.length, 10);
        for (int i = 0; i < limit; i++) {
            Matcher hm = DATED_AUDIT_HEADER.matcher(lines[i].trim());
            if (hm.matches()) {
                if (!expectedDate.equals(hm.group(1))) {
                    errors.add(relPath + ":" + (i + 1) + " header date '" + hm.group(1) + "' does not match filename date '" + expectedDate + "'.");
                }
                validateActorIdentity(relPath + ":" + (i + 1) + " audit header actor", hm.group(5).trim(), errors);
                return;
            }
        }
        errors.add(relPath + ": missing required 5-part provenance header `YYYY-MM-DD · <branch> · <base> · <version> · <harness / model>` in top 10 lines.");
    }

    @FunctionalInterface
    private interface CheckedIntSupplier {
        int getAsInt() throws IOException, InterruptedException;
    }

    private record LiveRepoState(String head, String realIndexTree, String liveWorktreeTree) {
    }

    private static Path resolveRealGitIndexPath(Path repoRoot) throws IOException, InterruptedException {
        String rawIdx = runGit(repoRoot, "rev-parse", "--git-path", "index").stdout.trim();
        Path realIndex = Paths.get(rawIdx);
        return realIndex.isAbsolute() ? realIndex.normalize() : repoRoot.resolve(realIndex).normalize();
    }

    private static LiveRepoState captureLiveRepoState(Path repoRoot) throws IOException, InterruptedException {
        Path savedOverride = OVERRIDE_INDEX_FILE.get();
        OVERRIDE_INDEX_FILE.remove();
        try {
            GitResult headRes = runGitAllowFailure(repoRoot, "rev-parse", "--verify", "HEAD");
            String head = headRes.exitCode == 0 ? headRes.stdout.trim() : EMPTY_HEAD;
            String realIndexTree = runGit(repoRoot, "write-tree").stdout.trim();
            Path realIndex = resolveRealGitIndexPath(repoRoot);
            Path probeIndex = Files.createTempFile("epiphy_gate_live_probe_", ".idx");
            try {
                if (Files.isRegularFile(realIndex)) {
                    Files.copy(realIndex, probeIndex, StandardCopyOption.REPLACE_EXISTING);
                } else {
                    Files.deleteIfExists(probeIndex);
                }
                OVERRIDE_INDEX_FILE.set(probeIndex);
                runGit(repoRoot, "add", "-A");
                String liveWorktreeTree = runGit(repoRoot, "write-tree").stdout.trim();
                return new LiveRepoState(head, realIndexTree, liveWorktreeTree);
            } finally {
                OVERRIDE_INDEX_FILE.remove();
                Files.deleteIfExists(probeIndex);
            }
        } finally {
            if (savedOverride != null) {
                OVERRIDE_INDEX_FILE.set(savedOverride);
            } else {
                OVERRIDE_INDEX_FILE.remove();
            }
        }
    }

    private static void maybeSignalMidVerifyHook() {
        String handshakeMode = System.getenv("EPIPHY_GATE_MID_VERIFY_HANDSHAKE");
        if ("stdio".equalsIgnoreCase(handshakeMode)) {
            System.out.println("[EPIPHY_GATE_SYNC] READY_FOR_MUTATION");
            System.out.flush();
            try {
                while (true) {
                    int b = System.in.read();
                    if (b < 0 || b == '\n') {
                        break;
                    }
                }
            } catch (IOException ignored) {
            }
        }
    }

    private static int maybeWithWorktreeIndex(Path repoRoot, boolean worktreeMode, String capturedTree, CheckedIntSupplier action)
        throws IOException, InterruptedException {
        if (!worktreeMode) {
            return action.getAsInt();
        }
        // Materialize the immutable tree captured at entry. The final live probe still checks concurrent edits.
        Path tempIndex = Files.createTempFile("epiphy_gate_worktree_", ".idx");
        try {
            Files.deleteIfExists(tempIndex);
            OVERRIDE_INDEX_FILE.set(tempIndex);
            runGit(repoRoot, "read-tree", capturedTree);
            return action.getAsInt();
        } finally {
            OVERRIDE_INDEX_FILE.remove();
            Files.deleteIfExists(tempIndex);
        }
    }

    private static String resolveBranchName(Path repoRoot) throws IOException, InterruptedException {
        GitResult res = runGitAllowFailure(repoRoot, "rev-parse", "--abbrev-ref", "HEAD");
        if (res.exitCode == 0 && !res.stdout.isBlank()) {
            String b = res.stdout.trim();
            return "HEAD".equals(b) ? "DETACHED" : b;
        }
        return "UNBORN";
    }

    private static String resolveModVersionFromTree(Path repoRoot, String tree) throws IOException, InterruptedException {
        String props = readTreeBlobOrNull(repoRoot, tree, "gradle.properties");
        if (props != null) {
            for (String ln : props.split("\\R")) {
                String t = ln.trim();
                if (t.startsWith("mod_version")) {
                    int eq = t.indexOf('=');
                    if (eq >= 0) {
                        String v = t.substring(eq + 1).trim();
                        if (!v.isEmpty()) return v;
                    }
                }
            }
        }
        return "UNSPECIFIED";
    }

    private static String readTreeBlobOrNull(Path repoRoot, String treeOrCommit, String relPath)
        throws IOException, InterruptedException {
        GitResult res = runGitAllowFailure(repoRoot, "cat-file", "-p", treeOrCommit + ":" + relPath);
        return res.exitCode == 0 ? res.stdout : null;
    }

    private static Set<String> extractFormalDocTargets(String fromPath, String markdown) {
        Map<String, Set<String>> anchors = new LinkedHashMap<>();
        List<Reference> refs = new ArrayList<>();
        indexPage(fromPath, markdown, anchors, refs);
        Set<String> targets = new LinkedHashSet<>();
        Path base = Path.of(fromPath);
        for (Reference ref : refs) {
            if (!ref.navigation) continue;
            String s = ref.target;
            int title = s.indexOf(" \"");
            if (title >= 0) s = s.substring(0, title);
            if (s.startsWith("<") && s.endsWith(">")) s = s.substring(1, s.length() - 1);
            if (s.matches("^[a-zA-Z][a-zA-Z0-9+.-]*:.*") || s.startsWith("//")) continue;
            int hash = s.indexOf('#');
            String path = (hash < 0 ? s : s.substring(0, hash)).split("\\?", -1)[0];
            if (path.isEmpty()) continue;
            try {
                path = java.net.URLDecoder.decode(path.replace("+", "%2B"), StandardCharsets.UTF_8);
                String target = (path.startsWith("/") ? Path.of(path.substring(1)) : base.resolveSibling(path))
                    .normalize().toString().replace('\\', '/');
                if (!"README.md".equals(target) && !"README_EN.md".equals(target) && isFormalDocumentationFile(target)) {
                    targets.add(target);
                }
            } catch (IllegalArgumentException ignored) {
            }
        }
        return targets;
    }

    private static Set<String> symmetricDifference(Set<String> a, Set<String> b) {
        Set<String> diff = new LinkedHashSet<>(a);
        diff.addAll(b);
        Set<String> common = new LinkedHashSet<>(a);
        common.retainAll(b);
        diff.removeAll(common);
        return diff;
    }

    private static void extractPublicSymbols(String relPath, String codeLine, Set<String> out) {
        collectMatches(PUBLIC_CMD_LITERAL, codeLine, "cmd:", out);
        collectMatches(PUBLIC_CONFIG_KEY, codeLine, "cfg:", out);
        collectMatches(PUBLIC_V7_CAP, codeLine, "v7cap:", out);
        collectMatches(PUBLIC_STUDIO_PARAM, codeLine, "studio-param:", out);
        collectMatches(PUBLIC_STUDIO_TARGET, codeLine, "studio-target:", out);
        // Both Java and Kotlin /api/ files are analyzed via unified contract snapshots in diffPublicApiContract.
    }

    private static void diffPublicApiContract(
        Path repoRoot,
        StagedSnapshot snap,
        String relPath,
        Set<String> apiAdded,
        Set<String> apiRemoved
    ) throws IOException, InterruptedException {
        String baseSrc = EMPTY_HEAD.equals(snap.head) ? null : readTreeBlobOrNull(repoRoot, snap.head, relPath);
        String stagedSrc = snap.deletedFiles.contains(relPath) ? null : readTreeBlobOrNull(repoRoot, snap.tree, relPath);
        Map<String, String> baseEntries;
        Map<String, String> stagedEntries;
        if (relPath.endsWith(".java")) {
            baseEntries = extractJavaPublicApiSnapshot(relPath, baseSrc);
            stagedEntries = extractJavaPublicApiSnapshot(relPath, stagedSrc);
        } else if (relPath.endsWith(".kt")) {
            baseEntries = extractKotlinPublicApiSnapshot(baseSrc);
            stagedEntries = extractKotlinPublicApiSnapshot(stagedSrc);
        } else {
            return;
        }
        diffPublicApiSnapshots(baseEntries, stagedEntries, apiAdded, apiRemoved);
    }

    private static void diffPublicApiSnapshots(
        Map<String, String> baseEntries,
        Map<String, String> stagedEntries,
        Set<String> apiAdded,
        Set<String> apiRemoved
    ) {
        for (Map.Entry<String, String> e : stagedEntries.entrySet()) {
            String key = e.getKey();
            String stagedSig = e.getValue();
            if (!baseEntries.containsKey(key)) {
                // For brand-new types, the enclosing type itself requires documentation; avoid requiring every initial enum constant/field/ctor verbatim.
                if (key.startsWith("enum-const:") || key.startsWith("field:") || key.startsWith("ctor:")) {
                    String ownerTypeKey = "type:" + extractOwnerQualifiedName(key);
                    if (!baseEntries.containsKey(ownerTypeKey)) {
                        continue;
                    }
                }
                apiAdded.add("api:" + extractDocSearchToken(key));
            } else if (!stagedSig.equals(baseEntries.get(key))) {
                // Breaking signature change (e.g., return/field type int -> long, static -> instance, throws/kind change)
                apiRemoved.add("api-changed:" + key + " [" + baseEntries.get(key) + " -> " + stagedSig + "]");
                apiAdded.add("api:" + extractDocSearchToken(key));
            }
        }
        for (String baseKey : baseEntries.keySet()) {
            if (!stagedEntries.containsKey(baseKey)) {
                apiRemoved.add("api-removed:" + baseKey);
            }
        }
    }

    private static String extractOwnerQualifiedName(String contractKey) {
        int colon = contractKey.indexOf(':');
        String body = colon >= 0 ? contractKey.substring(colon + 1) : contractKey;
        int paren = body.indexOf('(');
        if (paren >= 0) {
            body = body.substring(0, paren);
        }
        int dot = body.lastIndexOf('.');
        return dot >= 0 ? body.substring(0, dot) : body;
    }

    private static String extractDocSearchToken(String contractKey) {
        int colon = contractKey.indexOf(':');
        String body = colon >= 0 ? contractKey.substring(colon + 1) : contractKey;
        int paren = body.indexOf('(');
        if (paren >= 0) {
            body = body.substring(0, paren);
        }
        int dot = body.lastIndexOf('.');
        return dot >= 0 ? body.substring(dot + 1) : body;
    }

    private static final Set<String> JAVA_LANG_BUILTINS = Set.of(
        "Object", "String", "Boolean", "Byte", "Short", "Integer", "Long", "Float", "Double", "Character",
        "Number", "Void", "Throwable", "Exception", "RuntimeException", "Error", "CharSequence",
        "Comparable", "Iterable", "Class", "Enum", "Record", "Thread", "AutoCloseable", "Runnable"
    );

    private static final class JavaTypeResolver {
        final String packageName;
        final Map<String, String> explicitImports = new LinkedHashMap<>();
        final List<String> wildcardImports = new ArrayList<>();
        final Set<String> declaredTopLevelTypes = new LinkedHashSet<>();

        JavaTypeResolver(CompilationUnitTree cu) {
            this.packageName = cu.getPackageName() != null ? normalizeAstSnippet(cu.getPackageName().toString()) : "";
            for (ImportTree imp : cu.getImports()) {
                if (imp.isStatic()) continue;
                String qid = normalizeAstSnippet(imp.getQualifiedIdentifier().toString());
                if (qid.endsWith(".*")) {
                    wildcardImports.add(qid.substring(0, qid.length() - 2));
                } else {
                    int dot = qid.lastIndexOf('.');
                    if (dot > 0) {
                        explicitImports.put(qid.substring(dot + 1), qid);
                    }
                }
            }
            Collections.sort(wildcardImports);
            for (Tree decl : cu.getTypeDecls()) {
                if (decl instanceof ClassTree ct) {
                    String n = ct.getSimpleName().toString();
                    if (!n.isEmpty()) declaredTopLevelTypes.add(n);
                }
            }
        }

        String resolveType(Tree typeTree, Set<String> typeVars) {
            if (typeTree == null) return "";
            if (typeTree instanceof PrimitiveTypeTree pt) {
                return normalizeAstSnippet(pt.toString());
            }
            if (typeTree instanceof AnnotatedTypeTree at) {
                return resolveType(at.getUnderlyingType(), typeVars);
            }
            if (typeTree instanceof ArrayTypeTree arr) {
                return resolveType(arr.getType(), typeVars) + "[]";
            }
            if (typeTree instanceof WildcardTree wt) {
                if (wt.getBound() == null) return "?";
                String dir = wt.getKind() == Tree.Kind.EXTENDS_WILDCARD ? "extends" : "super";
                return "? " + dir + " " + resolveType(wt.getBound(), typeVars);
            }
            if (typeTree instanceof ParameterizedTypeTree pt) {
                StringBuilder sb = new StringBuilder(resolveType(pt.getType(), typeVars));
                sb.append('<');
                List<? extends Tree> args = pt.getTypeArguments();
                for (int i = 0; i < args.size(); i++) {
                    if (i > 0) sb.append(',');
                    sb.append(resolveType(args.get(i), typeVars));
                }
                sb.append('>');
                return sb.toString();
            }
            if (typeTree instanceof IdentifierTree id) {
                String name = id.getName().toString();
                if (typeVars.contains(name)) return name;
                String imported = explicitImports.get(name);
                if (imported != null) return imported;
                if (JAVA_LANG_BUILTINS.contains(name)) return "java.lang." + name;
                if (declaredTopLevelTypes.contains(name)) {
                    return packageName.isEmpty() ? name : (packageName + "." + name);
                }
                if (!wildcardImports.isEmpty()) {
                    return name + "@wild(" + String.join(",", wildcardImports) + ")";
                }
                return packageName.isEmpty() ? name : (packageName + "." + name);
            }
            if (typeTree instanceof MemberSelectTree ms) {
                String full = normalizeAstSnippet(ms.toString());
                int dot = full.indexOf('.');
                if (dot > 0) {
                    String head = full.substring(0, dot);
                    String importedHead = explicitImports.get(head);
                    if (importedHead != null) {
                        return importedHead + full.substring(dot);
                    }
                }
                return full;
            }
            return normalizeAstSnippet(typeTree.toString());
        }
    }

    private static Map<String, String> extractJavaPublicApiSnapshot(String relPath, String source) throws IOException {
        Map<String, String> out = new LinkedHashMap<>();
        if (source == null || source.isBlank()) {
            return out;
        }
        JavaCompiler compiler = ToolProvider.getSystemJavaCompiler();
        if (compiler == null) {
            throw new IllegalStateException("System JavaCompiler (JDK) is required for AST-based /api/ contract verification.");
        }
        JavaFileObject memFile = new SimpleJavaFileObject(
            URI.create("string:///" + relPath.replace('\\', '/')),
            JavaFileObject.Kind.SOURCE
        ) {
            @Override
            public CharSequence getCharContent(boolean ignoreEncodingErrors) {
                return source;
            }
        };
        JavacTask task = (JavacTask) compiler.getTask(
            null,
            null,
            diagnostic -> {},
            List.of("-proc:none"),
            null,
            List.of(memFile)
        );
        Iterable<? extends CompilationUnitTree> units = task.parse();
        for (CompilationUnitTree cu : units) {
            JavaTypeResolver resolver = new JavaTypeResolver(cu);
            for (Tree typeDecl : cu.getTypeDecls()) {
                if (typeDecl instanceof ClassTree ct) {
                    collectJavaPublicApiClass(ct, null, false, resolver, Set.of(), out);
                }
            }
        }
        return out;
    }

    private static void collectJavaPublicApiClass(
        ClassTree ct,
        String enclosingQualifiedName,
        boolean enclosingIsInterface,
        JavaTypeResolver resolver,
        Set<String> outerTypeVars,
        Map<String, String> out
    ) {
        Set<Modifier> flags = ct.getModifiers().getFlags();
        boolean effectivelyPublic = (enclosingQualifiedName == null)
            ? flags.contains(Modifier.PUBLIC)
            : (enclosingIsInterface || flags.contains(Modifier.PUBLIC));
        if (!effectivelyPublic) {
            return;
        }
        String simpleName = ct.getSimpleName().toString();
        if (simpleName.isEmpty()) {
            return;
        }
        String qName = (enclosingQualifiedName == null) ? simpleName : (enclosingQualifiedName + "." + simpleName);
        boolean isInterface = ct.getKind() == Tree.Kind.INTERFACE || ct.getKind() == Tree.Kind.ANNOTATION_TYPE;
        boolean isEnum = ct.getKind() == Tree.Kind.ENUM;
        boolean isRecord = ct.getKind() == Tree.Kind.RECORD;

        Set<String> classTypeVars = new LinkedHashSet<>(outerTypeVars);
        for (TypeParameterTree tp : ct.getTypeParameters()) {
            classTypeVars.add(tp.getName().toString());
        }

        StringBuilder typeSig = new StringBuilder();
        typeSig.append(ct.getKind().name());
        if (flags.contains(Modifier.ABSTRACT) && !isInterface) typeSig.append("|abstract");
        if (flags.contains(Modifier.FINAL) && !isRecord && !isEnum) typeSig.append("|final");
        if (flags.contains(Modifier.SEALED)) typeSig.append("|sealed");
        if (flags.contains(Modifier.NON_SEALED)) typeSig.append("|non-sealed");
        if (!ct.getTypeParameters().isEmpty()) {
            typeSig.append('<');
            for (int i = 0; i < ct.getTypeParameters().size(); i++) {
                if (i > 0) typeSig.append(',');
                typeSig.append(normalizeAstSnippet(ct.getTypeParameters().get(i).toString()));
            }
            typeSig.append('>');
        }

        List<String> recordComponentHeader = new ArrayList<>();
        List<String> recordCtorParamTypes = new ArrayList<>();
        if (isRecord) {
            for (Tree member : ct.getMembers()) {
                if (member instanceof VariableTree vt && !vt.getModifiers().getFlags().contains(Modifier.STATIC)) {
                    String resolvedType = resolver.resolveType(vt.getType(), classTypeVars);
                    recordComponentHeader.add(resolvedType + " " + vt.getName());
                    recordCtorParamTypes.add(resolvedType);
                }
            }
            typeSig.append('(').append(String.join(",", recordComponentHeader)).append(')');
            out.put("ctor:" + qName + "(" + String.join(",", recordCtorParamTypes) + ")", "record-canonical-ctor");
        }

        if (ct.getExtendsClause() != null) {
            typeSig.append("|ext:").append(resolver.resolveType(ct.getExtendsClause(), classTypeVars));
        }
        if (!ct.getImplementsClause().isEmpty()) {
            typeSig.append("|impl:");
            for (int i = 0; i < ct.getImplementsClause().size(); i++) {
                if (i > 0) typeSig.append(',');
                typeSig.append(resolver.resolveType(ct.getImplementsClause().get(i), classTypeVars));
            }
        }
        out.put("type:" + qName, typeSig.toString());

        boolean isClass = ct.getKind() == Tree.Kind.CLASS;
        int explicitCtorCount = 0;
        for (Tree member : ct.getMembers()) {
            if (member instanceof MethodTree mt && mt.getReturnType() == null) {
                explicitCtorCount++;
            }
        }
        if (isClass && explicitCtorCount == 0) {
            String implicitCtorSig = flags.contains(Modifier.ABSTRACT) ? "protected-ctor" : "public-ctor";
            out.put("ctor:" + qName + "()", implicitCtorSig);
        }

        for (Tree member : ct.getMembers()) {
            if (member instanceof ClassTree nested) {
                collectJavaPublicApiClass(nested, qName, isInterface, resolver, classTypeVars, out);
            } else if (member instanceof VariableTree vt) {
                String vName = vt.getName().toString();
                if (vName.isEmpty()) {
                    continue;
                }
                Set<Modifier> vFlags = vt.getModifiers().getFlags();
                String rawType = vt.getType() != null ? normalizeAstSnippet(vt.getType().toString()) : "";
                String resolvedType = resolver.resolveType(vt.getType(), classTypeVars);
                if (isEnum && vFlags.contains(Modifier.PUBLIC) && vFlags.contains(Modifier.STATIC)
                    && vFlags.contains(Modifier.FINAL) && simpleName.equals(rawType)) {
                    out.put("enum-const:" + qName + "." + vName, "ENUM_CONST");
                } else if (isRecord && !vFlags.contains(Modifier.STATIC)) {
                    out.put("field:" + qName + "." + vName, "record-component|readonly|" + resolvedType);
                } else {
                    boolean fieldPublic = isInterface
                        ? !vFlags.contains(Modifier.PRIVATE)
                        : vFlags.contains(Modifier.PUBLIC);
                    if (fieldPublic) {
                        String staticKind = (isInterface || vFlags.contains(Modifier.STATIC)) ? "static" : "instance";
                        String mutability = (isInterface || vFlags.contains(Modifier.FINAL)) ? "readonly" : "mutable";
                        out.put("field:" + qName + "." + vName, staticKind + "|" + mutability + "|" + resolvedType);
                    }
                }
            } else if (member instanceof MethodTree mt) {
                Set<Modifier> mFlags = mt.getModifiers().getFlags();
                Set<String> methodTypeVars = new LinkedHashSet<>(classTypeVars);
                for (TypeParameterTree tp : mt.getTypeParameters()) {
                    methodTypeVars.add(tp.getName().toString());
                }
                if (mt.getReturnType() == null) {
                    if (!isRecord && (mFlags.contains(Modifier.PUBLIC)
                        || (mFlags.contains(Modifier.PROTECTED) && !flags.contains(Modifier.FINAL)))) {
                        StringBuilder cParams = new StringBuilder();
                        List<? extends VariableTree> paramList = mt.getParameters();
                        for (int i = 0; i < paramList.size(); i++) {
                            if (i > 0) cParams.append(',');
                            cParams.append(resolver.resolveType(paramList.get(i).getType(), methodTypeVars));
                        }
                        String ctorSig = (mFlags.contains(Modifier.PUBLIC) && !flags.contains(Modifier.ABSTRACT))
                            ? "public-ctor" : "protected-ctor";
                        out.put("ctor:" + qName + "(" + cParams + ")", ctorSig);
                    }
                    continue;
                }
                boolean methodPublic = isInterface
                    ? !mFlags.contains(Modifier.PRIVATE)
                    : mFlags.contains(Modifier.PUBLIC);
                if (!methodPublic) {
                    continue;
                }
                String mName = mt.getName().toString();
                if (IGNORED_API_BOILERPLATE_NAMES.contains(mName)) {
                    continue;
                }
                StringBuilder params = new StringBuilder();
                List<? extends VariableTree> paramList = mt.getParameters();
                for (int i = 0; i < paramList.size(); i++) {
                    if (i > 0) params.append(',');
                    params.append(resolver.resolveType(paramList.get(i).getType(), methodTypeVars));
                }
                String staticKind = mFlags.contains(Modifier.STATIC) ? "static" : "instance";
                String implKind;
                if (isInterface) {
                    implKind = mFlags.contains(Modifier.STATIC) ? "concrete"
                        : mFlags.contains(Modifier.DEFAULT) ? "default" : "abstract";
                } else {
                    implKind = mFlags.contains(Modifier.ABSTRACT) ? "abstract"
                        : mFlags.contains(Modifier.FINAL) ? "final" : "concrete";
                }
                StringBuilder mSig = new StringBuilder();
                mSig.append(staticKind).append('|').append(implKind).append('|')
                    .append(resolver.resolveType(mt.getReturnType(), methodTypeVars));
                if (!mt.getTypeParameters().isEmpty()) {
                    mSig.append("|tp:");
                    for (int i = 0; i < mt.getTypeParameters().size(); i++) {
                        if (i > 0) mSig.append(',');
                        TypeParameterTree tp = mt.getTypeParameters().get(i);
                        mSig.append(normalizeAstSnippet(tp.toString()));
                    }
                }
                if (!mt.getThrows().isEmpty()) {
                    mSig.append("|throws:");
                    for (int i = 0; i < mt.getThrows().size(); i++) {
                        if (i > 0) mSig.append(',');
                        mSig.append(resolver.resolveType(mt.getThrows().get(i), methodTypeVars));
                    }
                }
                out.put("method:" + qName + "." + mName + "(" + params + ")", mSig.toString());
            }
        }
    }

    private static String normalizeAstSnippet(String raw) {
        return raw == null ? "" : raw.replaceAll("\\s+", " ").trim();
    }

    private record KtScope(String qualifiedName, String kind, int braceDepth, boolean effectivelyPublic, boolean enumConstSectionOpen) {
    }

    private static final Pattern KT_SCOPE_TYPE_DECL = Pattern.compile(
        "^(?:@\\w+(?:\\([^)]*\\))?\\s+)*(?:(private|internal|protected|public)\\s+)?" +
            "(?:(?:data|sealed|value|inline|open|abstract|enum|annotation|expect|actual|inner|companion)\\s+)*" +
            "(class|interface|object)\\s+([A-Z]\\w*)\\b(.*)$"
    );
    private static final Pattern KT_COMPANION_DECL = Pattern.compile(
        "^(?:@\\w+(?:\\([^)]*\\))?\\s+)*(?:(private|internal|protected|public)\\s+)?companion\\s+object(?:\\s+([A-Z]\\w*))?\\b"
    );
    private static final Pattern KT_SCOPE_FUN_DECL = Pattern.compile(
        "^(?:@\\w+(?:\\([^)]*\\))?\\s+)*(?:(private|internal|protected|public)\\s+)?" +
            "(?:(?:override|inline|suspend|operator|infix|tailrec|open|abstract|external|expect|actual)\\s+)*" +
            "fun\\s+(?:<[^>]+>\\s+)?(?:[\\w.$?<>]+\\.)?([a-zA-Z_]\\w*)\\s*\\(([^)]*)\\)(?:\\s*:\\s*([^={]+))?"
    );
    private static final Pattern KT_PRIMARY_PROP = Pattern.compile(
        "(?:(private|internal|protected|public)\\s+)?(?:override\\s+)?(val|var)\\s+([a-zA-Z_]\\w*)\\s*:\\s*([^=,)]+)"
    );
    private static final Pattern KT_ENUM_ENTRY = Pattern.compile("^([A-Z][A-Z0-9_]*)\\b");

    private static Map<String, String> extractKotlinPublicApiSnapshot(String source) {
        Map<String, String> out = new LinkedHashMap<>();
        if (source == null || source.isBlank()) {
            return out;
        }
        String stripped = stripCommentsAndStringsForKt(source);
        List<KtScope> scopeStack = new ArrayList<>();
        int braceDepth = 0;
        for (String rawLine : stripped.split("\r?\n")) {
            String line = rawLine.trim();
            while (!scopeStack.isEmpty() && braceDepth < scopeStack.get(scopeStack.size() - 1).braceDepth) {
                scopeStack.remove(scopeStack.size() - 1);
            }
            if (line.isEmpty()) {
                continue;
            }
            KtScope currentScope = scopeStack.isEmpty() ? null : scopeStack.get(scopeStack.size() - 1);
            boolean enclosingPublic = currentScope == null || currentScope.effectivelyPublic;
            int openBraces = countChar(line, '{');
            int closeBraces = countChar(line, '}');

            if (currentScope != null && "ENUM".equals(currentScope.kind) && currentScope.effectivelyPublic
                && currentScope.enumConstSectionOpen && braceDepth == currentScope.braceDepth) {
                String beforeSemi = line.contains(";") ? line.substring(0, line.indexOf(';')) : line;
                for (String part : beforeSemi.split(",")) {
                    String p = part.trim();
                    Matcher em = KT_ENUM_ENTRY.matcher(p);
                    if (em.find()) {
                        out.put("enum-const:" + currentScope.qualifiedName + "." + em.group(1), "ENUM_CONST");
                    }
                }
                if (line.contains(";")) {
                    scopeStack.set(scopeStack.size() - 1, new KtScope(
                        currentScope.qualifiedName, currentScope.kind, currentScope.braceDepth, true, false
                    ));
                }
            }

            Matcher cm = KT_COMPANION_DECL.matcher(line);
            if (cm.find()) {
                String vis = cm.group(1);
                boolean pub = enclosingPublic && (vis == null || "public".equals(vis));
                String compName = cm.group(2) != null ? cm.group(2) : "Companion";
                String qName = currentScope == null ? compName : (currentScope.qualifiedName + "." + compName);
                if (openBraces > closeBraces) {
                    scopeStack.add(new KtScope(qName, "COMPANION", braceDepth + 1, pub, false));
                }
                braceDepth = Math.max(0, braceDepth + openBraces - closeBraces);
                continue;
            }

            Matcher tm = KT_SCOPE_TYPE_DECL.matcher(line);
            if (tm.find()) {
                String vis = tm.group(1);
                String kw = tm.group(2);
                String typeName = tm.group(3);
                String rest = tm.group(4);
                boolean pub = enclosingPublic && (vis == null || "public".equals(vis));
                String kind = line.contains("enum class") ? "ENUM"
                    : line.contains("data class") ? "DATA_CLASS"
                    : kw.toUpperCase(Locale.ROOT);
                String qName = currentScope == null ? typeName : (currentScope.qualifiedName + "." + typeName);
                if (pub) {
                    out.put("type:" + qName, kind);
                    int pOpen = rest.indexOf('(');
                    int pClose = pOpen >= 0 ? findMatchingParen(rest, pOpen) : -1;
                    if (pOpen >= 0 && pClose > pOpen) {
                        String ctorParams = rest.substring(pOpen + 1, pClose);
                        Matcher pm = KT_PRIMARY_PROP.matcher(ctorParams);
                        while (pm.find()) {
                            String pVis = pm.group(1);
                            if (pVis == null || "public".equals(pVis)) {
                                String mutability = "var".equals(pm.group(2)) ? "mutable" : "readonly";
                                out.put("field:" + qName + "." + pm.group(3), "property|" + mutability + "|" + normalizeAstSnippet(pm.group(4)));
                            }
                        }
                    }
                }
                if (openBraces > closeBraces) {
                    scopeStack.add(new KtScope(qName, kind, braceDepth + 1, pub, "ENUM".equals(kind)));
                }
                braceDepth = Math.max(0, braceDepth + openBraces - closeBraces);
                continue;
            }

            if (enclosingPublic && (currentScope == null || braceDepth == currentScope.braceDepth)) {
                Matcher fm = KT_SCOPE_FUN_DECL.matcher(line);
                if (fm.find()) {
                    String vis = fm.group(1);
                    String funName = fm.group(2);
                    String rawParams = fm.group(3);
                    String rawRet = fm.group(4);
                    if ((vis == null || "public".equals(vis)) && !line.contains(" override ") && !line.startsWith("override ")
                        && !IGNORED_API_BOILERPLATE_NAMES.contains(funName)) {
                        String paramSig = normalizeKtParamTypes(rawParams);
                        String retType = (rawRet == null || rawRet.isBlank()) ? "Unit" : normalizeAstSnippet(rawRet);
                        String staticKind = (currentScope == null || "OBJECT".equals(currentScope.kind) || "COMPANION".equals(currentScope.kind))
                            ? "static" : "instance";
                        String owner = currentScope == null ? "TopLevel" : currentScope.qualifiedName;
                        out.put("method:" + owner + "." + funName + "(" + paramSig + ")", staticKind + "|" + retType);
                    }
                }
            }

            braceDepth = Math.max(0, braceDepth + openBraces - closeBraces);
            while (!scopeStack.isEmpty() && braceDepth < scopeStack.get(scopeStack.size() - 1).braceDepth) {
                scopeStack.remove(scopeStack.size() - 1);
            }
        }
        return out;
    }

    private static String normalizeKtParamTypes(String rawParams) {
        if (rawParams == null || rawParams.isBlank()) {
            return "";
        }
        List<String> parts = splitTopLevelCommas(rawParams);
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < parts.size(); i++) {
            String p = parts.get(i).trim();
            int colon = p.indexOf(':');
            if (colon < 0) continue;
            String t = p.substring(colon + 1);
            int eq = t.indexOf('=');
            if (eq >= 0) t = t.substring(0, eq);
            if (sb.length() > 0) sb.append(',');
            sb.append(normalizeAstSnippet(t));
        }
        return sb.toString();
    }

    private static List<String> splitTopLevelCommas(String s) {
        List<String> out = new ArrayList<>();
        int depth = 0;
        int start = 0;
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c == '<' || c == '(' || c == '[') depth++;
            else if (c == '>' || c == ')' || c == ']') depth = Math.max(0, depth - 1);
            else if (c == ',' && depth == 0) {
                out.add(s.substring(start, i));
                start = i + 1;
            }
        }
        out.add(s.substring(start));
        return out;
    }

    private static int findMatchingParen(String s, int openIdx) {
        int depth = 0;
        for (int i = openIdx; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c == '(') depth++;
            else if (c == ')') {
                depth--;
                if (depth == 0) return i;
            }
        }
        return -1;
    }

    private static int countChar(String s, char target) {
        int n = 0;
        for (int i = 0; i < s.length(); i++) {
            if (s.charAt(i) == target) n++;
        }
        return n;
    }

    private static String stripCommentsAndStringsForKt(String src) {
        StringBuilder sb = new StringBuilder(src.length());
        int n = src.length();
        int i = 0;
        boolean inLineComment = false;
        int blockCommentDepth = 0;
        boolean inString = false;
        while (i < n) {
            char c = src.charAt(i);
            char next = (i + 1 < n) ? src.charAt(i + 1) : '\0';
            if (inLineComment) {
                if (c == '\n') {
                    inLineComment = false;
                    sb.append('\n');
                }
                i++;
                continue;
            }
            if (blockCommentDepth > 0) {
                if (c == '/' && next == '*') {
                    blockCommentDepth++;
                    i += 2;
                } else if (c == '*' && next == '/') {
                    blockCommentDepth--;
                    i += 2;
                } else {
                    if (c == '\n') sb.append('\n');
                    i++;
                }
                continue;
            }
            if (inString) {
                if (c == '\\' && i + 1 < n) {
                    i += 2;
                } else if (c == '"') {
                    inString = false;
                    i++;
                } else {
                    if (c == '\n') sb.append('\n');
                    i++;
                }
                continue;
            }
            if (c == '/' && next == '/') {
                inLineComment = true;
                i += 2;
            } else if (c == '/' && next == '*') {
                blockCommentDepth = 1;
                i += 2;
            } else if (c == '"') {
                inString = true;
                i++;
            } else {
                sb.append(c);
                i++;
            }
        }
        return sb.toString();
    }

    private static boolean isPublicApiContractFile(String relPath) {
        return isProductionCodeFile(relPath) && relPath.contains("/api/");
    }

    private static boolean isAuditArchiveIndexDoc(String relPath, String content) {
        if ("docs/audits.md".equals(relPath)) {
            return true;
        }
        Matcher m = EXPLICIT_ID.matcher(content);
        while (m.find()) {
            String id = m.group(1);
            if ("audit-archive-index".equals(id) || "audit-archive-subindex".equals(id)) {
                return true;
            }
        }
        return false;
    }

    private static void collectMatches(Pattern pattern, String line, String prefix, Set<String> out) {
        Matcher m = pattern.matcher(line);
        while (m.find()) {
            out.add(prefix + m.group(1));
        }
    }

    private static boolean isProductionCodeFile(String relPath) {
        return (relPath.endsWith(".java") || relPath.endsWith(".kt"))
            && (relPath.contains("/src/main/") || relPath.startsWith("src/main/")
                || relPath.contains("/src/compat/") || relPath.startsWith("src/compat/"));
    }

    private static boolean isTestCodeFile(String relPath) {
        return (relPath.endsWith(".java") || relPath.endsWith(".kt"))
            && (relPath.contains("/src/test/") || relPath.startsWith("src/test/"));
    }

    private static boolean isDatedAuditCandidatePath(String relPath) {
        return DATED_AUDIT_CANDIDATE_PATH.matcher(relPath).matches();
    }

    private static boolean isDatedAuditReportPath(String relPath) {
        return DATED_AUDIT_PATH.matcher(relPath).matches();
    }

    private static boolean isFormalDocumentationFile(String relPath) {
        if ("README.md".equals(relPath) || "README_EN.md".equals(relPath) || "CONTRIBUTING.md".equals(relPath)) {
            return true;
        }
        return relPath.startsWith("docs/")
            && relPath.endsWith(".md")
            && !isDatedAuditCandidatePath(relPath)
            && !relPath.startsWith("docs/archive/");
    }

    private static boolean isCommentLine(String trimmed) {
        return trimmed.startsWith("//") || trimmed.startsWith("/*") || trimmed.startsWith("*") || trimmed.startsWith("*/");
    }

    private static int countChangedNonBlankLines(Path repoRoot, StagedSnapshot snap, String relPath) throws IOException, InterruptedException {
        String diff = diffForPath(repoRoot,snap,relPath);
        int count = 0;
        for (String ln : diff.split("\r?\n")) {
            if (ln.startsWith("+++") || ln.startsWith("---") || ln.startsWith("@@")) {
                continue;
            }
            if ((ln.startsWith("+") || ln.startsWith("-")) && !ln.substring(1).trim().isEmpty()) {
                count++;
            }
        }
        return count;
    }

    private static String stripBackticks(String cell) {
        String s = cell.trim();
        if (s.startsWith("`") && s.endsWith("`") && s.length() >= 2) {
            return s.substring(1, s.length() - 1).trim();
        }
        return s;
    }

    /**
     * 用于链接扫描的行内代码掩码：移除反引号内的伪链接/伪语法字符，但对非空行内代码保留单个可见占位符，
     * 使 `` [`docs/guide.md`](docs/guide.md) `` 仍被识别为带有非空可见标签的导航链接。
     */
    static String maskInlineCodeForLinks(String line) {
        return stripInlineCode(line, true);
    }

    /**
     * 剥除单行 Markdown 中的反引号行内代码片段，避免规则文档中用反引号引用的关键字（如 `` `TODO` ``）被误判为未完成正文占位符。
     */
    static String stripInlineCode(String line) {
        return stripInlineCode(line, false);
    }

    private static String stripInlineCode(String line, boolean keepVisiblePlaceholder) {
        StringBuilder out = new StringBuilder(line.length());
        int i = 0;
        int n = line.length();
        while (i < n) {
            char ch = line.charAt(i);
            if (ch != '`') {
                out.append(ch);
                i++;
                continue;
            }
            int tickCount = 0;
            int start = i;
            while (i < n && line.charAt(i) == '`') {
                tickCount++;
                i++;
            }
            String closing = "`".repeat(tickCount);
            int closeIdx = line.indexOf(closing, i);
            if (closeIdx < 0) {
                out.append(line, start, i);
            } else {
                if (keepVisiblePlaceholder && !line.substring(i, closeIdx).trim().isEmpty()) {
                    out.append('_');
                }
                i = closeIdx + tickCount;
            }
        }
        return out.toString();
    }

    private static FenceMarker parseFenceMarker(String trimmedLine) {
        if (trimmedLine.length() < 3) {
            return null;
        }
        char first = trimmedLine.charAt(0);
        if (first != '`' && first != '~') {
            return null;
        }
        int len = 0;
        while (len < trimmedLine.length() && trimmedLine.charAt(len) == first) {
            len++;
        }
        if (len < 3) {
            return null;
        }
        String rest = trimmedLine.substring(len).trim();
        if (first == '`' && rest.indexOf('`') >= 0) {
            return null;
        }
        return new FenceMarker(first, len, rest.isEmpty());
    }

    private record FenceMarker(char ch, int len, boolean hasNoInfoString) {
    }

    private record StagedSnapshot(
        String head,
        String tree,
        Set<String> allTouchedFiles,
        Set<String> activeStagedFiles,
        Set<String> deletedFiles,
        boolean hasProdSourceChanges
    ) {
    }

    private static StagedSnapshot collectStagedSnapshot(Path repoRoot) throws IOException, InterruptedException {
        GitResult headRes = runGitAllowFailure(repoRoot, "rev-parse", "--verify", "HEAD");
        String head = headRes.exitCode == 0 ? headRes.stdout.trim() : EMPTY_HEAD;
        String tree = runGit(repoRoot, "write-tree").stdout.trim();
        return collectDelta(repoRoot,head,tree);
    }

    private static String diffForPath(Path root, StagedSnapshot snap, String path) throws IOException, InterruptedException {
        return EMPTY_HEAD.equals(snap.head)
            ? runGit(root,"diff","--cached","-U0","--",path).stdout
            : runGit(root,"diff","--no-renames","-U0",snap.head,snap.tree,"--",path).stdout;
    }

    // Require one newly added, complete block. Never combine fragments across reports or hunks.
    private static void reviewPublicContract(Path root, StagedSnapshot snap, List<String> errors)
            throws IOException, InterruptedException {
        int count = 0;
        for (String path : snap.activeStagedFiles) {
            if (!path.startsWith("docs/") || !path.endsWith(".md")) continue;
            Map<String,String> block = null;
            for (String line : diffForPath(root,snap,path).split("\\R")) {
                if (!line.startsWith("+")) { block = null; continue; }
                String body = line.substring(1).trim();
                if (body.equals("```epiphy-contract")) {
                    block = new java.util.HashMap<>();
                } else if (block != null && body.equals("```")) {
                    reviewContract(block,errors);
                    count++;
                    block = null;
                } else if (block != null) {
                    int sep = body.indexOf(':');
                    if (sep < 1 || !CONTRACT_FIELDS.contains(body.substring(0,sep))
                        || block.put(body.substring(0,sep),body.substring(sep+1).trim()) != null)
                        errors.add(path + ": invalid test-contract field");
                }
            }
        }
        if (count == 0) errors.add("Existing tests changed: add an epiphy-contract block with test-contract and rationale under docs/.");
    }

    private static StagedSnapshot collectDelta(Path repoRoot, String head, String tree) throws IOException, InterruptedException {
        String nameStatus = EMPTY_HEAD.equals(head)
            ? runGit(repoRoot,"diff","--cached","--no-renames","--name-status","-z").stdout
            : runGit(repoRoot,"diff","--no-renames","--name-status","-z",head,tree).stdout;


        Set<String> allTouched = new TreeSet<>();
        Set<String> active = new TreeSet<>();
        Set<String> deleted = new TreeSet<>();

        String[] fields = nameStatus.split("\\x00");
        for (int i=0; i+1<fields.length; i+=2) {
            String path = fields[i+1];
            allTouched.add(path);
            if ("D".equals(fields[i])) deleted.add(path);
            else active.add(path);
        }
        boolean hasProd = allTouched.stream().anyMatch(EpiphyCommitGate::isProductionCodeFile);
        return new StagedSnapshot(
            head,
            tree,
            Collections.unmodifiableSet(allTouched),
            Collections.unmodifiableSet(active),
            Collections.unmodifiableSet(deleted),
            hasProd
        );
    }

    private static String normalizeRel(String raw) {
        return raw.trim().replace('\\', '/');
    }

    private static String readStagedBlobText(Path repoRoot, String relPath) throws IOException, InterruptedException {
        return runGit(repoRoot, "cat-file", "-p", ":" + relPath).stdout;
    }

    private static Path resolveAuditDir(Path repoRoot) throws IOException, InterruptedException {
        String raw = runGit(repoRoot, "rev-parse", "--git-path", "epiphy-audit").stdout.trim();
        Path p = Paths.get(raw);
        return p.isAbsolute() ? p.normalize() : repoRoot.resolve(p).normalize();
    }

    private static Path resolveRepoRoot(String explicitOpt) {
        Path start = (explicitOpt != null && !explicitOpt.isBlank())
            ? Paths.get(explicitOpt.trim()).toAbsolutePath().normalize()
            : Paths.get("").toAbsolutePath().normalize();
        try {
            GitResult res = runGitAllowFailure(start, "rev-parse", "--show-toplevel");
            if (res.exitCode == 0 && !res.stdout.isBlank()) {
                return Paths.get(res.stdout.trim()).toAbsolutePath().normalize();
            }
        } catch (Exception ignored) {
        }
        return Files.isDirectory(start.resolve(".git")) ? start : null;
    }

    private static Map<String, String> parseOptions(String[] args, int startIdx) {
        Map<String, String> map = new LinkedHashMap<>();
        int i = startIdx;
        while (i < args.length) {
            String key = args[i];
            if (key.startsWith("--")) {
                if (i + 1 < args.length && !args[i + 1].startsWith("--")) {
                    map.put(key, args[i + 1]);
                    i += 2;
                } else {
                    map.put(key, "true");
                    i++;
                }
            } else {
                i++;
            }
        }
        return map;
    }

    private record GitResult(int exitCode, String stdout, String stderr) {
    }

    private static GitResult runGit(Path repoRoot, String... gitArgs) throws IOException, InterruptedException {
        GitResult res = runGitAllowFailure(repoRoot, gitArgs);
        if (res.exitCode != 0) {
            throw new IOException("git " + String.join(" ", gitArgs) + " failed (" + res.exitCode + "): " + res.stderr.trim());
        }
        return res;
    }

    private static GitResult runGitAllowFailure(Path repoRoot, String... gitArgs) throws IOException, InterruptedException {
        List<String> cmd = new ArrayList<>(gitArgs.length + 1);
        cmd.add("git");
        Collections.addAll(cmd, gitArgs);
        ProcessBuilder pb = new ProcessBuilder(cmd);
        pb.directory(repoRoot.toFile());
        Path overrideIdx = OVERRIDE_INDEX_FILE.get();
        if (overrideIdx != null) {
            pb.environment().put("GIT_INDEX_FILE", overrideIdx.toAbsolutePath().toString());
        }
        Process proc = pb.start();
        byte[] outBytes;
        try (InputStream in = proc.getInputStream()) {
            outBytes = in.readAllBytes();
        }
        byte[] errBytes;
        try (InputStream err = proc.getErrorStream()) {
            errBytes = err.readAllBytes();
        }
        int code = proc.waitFor();
        return new GitResult(
            code,
            new String(outBytes, StandardCharsets.UTF_8),
            new String(errBytes, StandardCharsets.UTF_8)
        );
    }

    private static String asString(Object o) {
        return o == null ? "" : o.toString().trim();
    }

    private static Set<String> asSortedStringSet(Object o) {
        Set<String> out = new TreeSet<>();
        if (o instanceof List<?> list) {
            for (Object item : list) {
                if (item != null) {
                    out.add(normalizeRel(item.toString()));
                }
            }
        }
        return out;
    }

    private static void appendJsonStringField(StringBuilder sb, String key, String value, boolean trailingComma) {
        sb.append("  \"").append(escapeJson(key)).append("\": \"").append(escapeJson(value)).append("\"");
        if (trailingComma) {
            sb.append(',');
        }
        sb.append('\n');
    }

    private static void appendJsonArrayField(StringBuilder sb, String key, List<String> items, boolean trailingComma) {
        sb.append("  \"").append(escapeJson(key)).append("\": [");
        if (!items.isEmpty()) {
            sb.append('\n');
            for (int i = 0; i < items.size(); i++) {
                sb.append("    \"").append(escapeJson(items.get(i))).append("\"");
                if (i + 1 < items.size()) {
                    sb.append(',');
                }
                sb.append('\n');
            }
            sb.append("  ");
        }
        sb.append(']');
        if (trailingComma) {
            sb.append(',');
        }
        sb.append('\n');
    }

    private static String escapeJson(String s) {
        StringBuilder out = new StringBuilder(s.length() + 16);
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            switch (c) {
                case '"' -> out.append("\\\"");
                case '\\' -> out.append("\\\\");
                case '\b' -> out.append("\\b");
                case '\f' -> out.append("\\f");
                case '\n' -> out.append("\\n");
                case '\r' -> out.append("\\r");
                case '\t' -> out.append("\\t");
                default -> {
                    if (c < 0x20) {
                        out.append(String.format(Locale.ROOT, "\\u%04x", (int) c));
                    } else {
                        out.append(c);
                    }
                }
            }
        }
        return out.toString();
    }

    /**
     * 轻量递归 JSON 解析器（仅依赖 JDK 17 标准库，用于读取 `.git/epiphy-audit/*.json`）。
     */
    static final class MiniJsonParser {
        private final String src;
        private int pos;

        private MiniJsonParser(String src) {
            this.src = src;
        }

        static Object parse(String text) {
            MiniJsonParser p = new MiniJsonParser(text);
            Object v = p.readValue();
            p.skipWs();
            if (p.pos != p.src.length()) {
                throw new IllegalArgumentException("Trailing JSON content at pos " + p.pos);
            }
            return v;
        }

        private Object readValue() {
            skipWs();
            if (pos >= src.length()) {
                throw new IllegalArgumentException("Unexpected end of JSON");
            }
            char c = src.charAt(pos);
            return switch (c) {
                case '{' -> readObject();
                case '[' -> readArray();
                case '"' -> readString();
                case 't', 'f' -> readBoolean();
                case 'n' -> readNull();
                default -> readNumber();
            };
        }

        private Map<String, Object> readObject() {
            expect('{');
            Map<String, Object> map = new LinkedHashMap<>();
            skipWs();
            if (peek('}')) {
                pos++;
                return map;
            }
            while (true) {
                skipWs();
                String key = readString();
                skipWs();
                expect(':');
                Object val = readValue();
                map.put(key, val);
                skipWs();
                if (peek(',')) {
                    pos++;
                } else if (peek('}')) {
                    pos++;
                    break;
                } else {
                    throw new IllegalArgumentException("Expected ',' or '}' at pos " + pos);
                }
            }
            return map;
        }

        private List<Object> readArray() {
            expect('[');
            List<Object> list = new ArrayList<>();
            skipWs();
            if (peek(']')) {
                pos++;
                return list;
            }
            while (true) {
                list.add(readValue());
                skipWs();
                if (peek(',')) {
                    pos++;
                } else if (peek(']')) {
                    pos++;
                    break;
                } else {
                    throw new IllegalArgumentException("Expected ',' or ']' at pos " + pos);
                }
            }
            return list;
        }

        private String readString() {
            expect('"');
            StringBuilder sb = new StringBuilder();
            while (pos < src.length()) {
                char c = src.charAt(pos++);
                if (c == '"') {
                    return sb.toString();
                }
                if (c == '\\') {
                    if (pos >= src.length()) {
                        throw new IllegalArgumentException("Unterminated escape in JSON string");
                    }
                    char esc = src.charAt(pos++);
                    switch (esc) {
                        case '"', '\\', '/' -> sb.append(esc);
                        case 'b' -> sb.append('\b');
                        case 'f' -> sb.append('\f');
                        case 'n' -> sb.append('\n');
                        case 'r' -> sb.append('\r');
                        case 't' -> sb.append('\t');
                        case 'u' -> {
                            if (pos + 4 > src.length()) {
                                throw new IllegalArgumentException("Invalid unicode escape");
                            }
                            int code = Integer.parseInt(src.substring(pos, pos + 4), 16);
                            sb.append((char) code);
                            pos += 4;
                        }
                        default -> throw new IllegalArgumentException("Unknown escape \\" + esc);
                    }
                } else {
                    sb.append(c);
                }
            }
            throw new IllegalArgumentException("Unterminated JSON string");
        }

        private Boolean readBoolean() {
            if (src.startsWith("true", pos)) {
                pos += 4;
                return Boolean.TRUE;
            }
            if (src.startsWith("false", pos)) {
                pos += 5;
                return Boolean.FALSE;
            }
            throw new IllegalArgumentException("Invalid boolean token at pos " + pos);
        }

        private Object readNull() {
            if (src.startsWith("null", pos)) {
                pos += 4;
                return null;
            }
            throw new IllegalArgumentException("Invalid null token at pos " + pos);
        }

        private Number readNumber() {
            int start = pos;
            if (pos < src.length() && (src.charAt(pos) == '-' || src.charAt(pos) == '+')) {
                pos++;
            }
            while (pos < src.length()) {
                char c = src.charAt(pos);
                if ((c >= '0' && c <= '9') || c == '.' || c == 'e' || c == 'E' || c == '+' || c == '-') {
                    pos++;
                } else {
                    break;
                }
            }
            String token = src.substring(start, pos);
            return token.contains(".") || token.contains("e") || token.contains("E")
                ? Double.parseDouble(token)
                : Long.parseLong(token);
        }

        private void skipWs() {
            while (pos < src.length() && Character.isWhitespace(src.charAt(pos))) {
                pos++;
            }
        }

        private boolean peek(char expected) {
            return pos < src.length() && src.charAt(pos) == expected;
        }

        private void expect(char expected) {
            skipWs();
            if (pos >= src.length() || src.charAt(pos) != expected) {
                throw new IllegalArgumentException("Expected '" + expected + "' at pos " + pos);
            }
            pos++;
        }
    }
}
