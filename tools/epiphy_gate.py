"""Epiphy commit evidence. Run from the repository root with Python 3.10+."""
import argparse
import ast
import datetime as dt
import hashlib
import json
import os
from pathlib import Path
import re
import subprocess
import sys
import tempfile
import xml.etree.ElementTree as ET


def require(condition, reason):
    if not condition:
        raise ValueError(reason)


def git(*args):
    return subprocess.check_output(["git", *args]).decode("utf-8").rstrip("\n")


def snapshot():
    head = git("rev-parse", "--verify", "HEAD")
    tree = git("write-tree")
    return head, tree


def changes(base, tree):
    files = git("diff", "--no-renames", "--name-only", "-z", base, tree)
    return [name for name in files.split("\0") if name]


def production(name):
    return "/src/" in name and "/test/" not in name and name.endswith((".kt", ".java"))


def invalid_python_test(source):
    """Inspect Python calls and decorators. String fixtures are test data."""
    for node in ast.walk(ast.parse(source)):
        if isinstance(node, (ast.FunctionDef, ast.ClassDef, ast.AsyncFunctionDef)):
            for decorator in node.decorator_list:
                item = decorator.func if isinstance(decorator, ast.Call) else decorator
                if ast.unparse(item).split(".")[-1] in {"skip", "skipIf", "skipUnless", "expectedFailure"}:
                    return True
        if isinstance(node, ast.Call) and isinstance(node.func, ast.Attribute):
            if node.func.attr in {"assertTrue", "assertFalse"} and node.args and isinstance(node.args[0], ast.Constant):
                return True
            if node.func.attr == "assertEqual" and len(node.args) >= 2 and isinstance(node.args[0], ast.Name):
                if ast.dump(node.args[0]) == ast.dump(node.args[1]):
                    return True
    return False


def policy(base, tree):
    files = changes(base, tree)
    errors = []
    removed_tests = set()
    added_tests = set()
    for name in files:
        if not name.endswith((".kt", ".java", ".gradle.kts", ".py")):
            continue
        patch = git("diff", "--no-ext-diff", "--no-textconv", "-U0", base, tree, "--", name)
        if "/test/" in name or name.startswith("tools/test_"):
            module = name.split("/")[0]
            if re.search(r"^-\s*(?:@Test\b|def test_)", patch, re.M):
                removed_tests.add(module)
            if re.search(r"^\+\s*(?:@Test\b|def test_)", patch, re.M):
                added_tests.add(module)
        if name.startswith("tools/test_") and name.endswith(".py"):
            if git("ls-tree", tree, "--", name) and invalid_python_test(git("show", f"{tree}:{name}")):
                errors.append(f"{name}: skipped or constant test")
            continue
        for line in patch.splitlines():
            if not line.startswith("+") or line.startswith("+++"):
                continue
            code = line[1:].strip()
            if code.startswith(("//", "/*", "*", "#")):
                continue
            if production(name) and re.search(r'\bTODO\s*\(|\bthrow\s+(?:new\s+)?NotImplementedError\b', code):
                errors.append(f"{name}: executable unfinished branch")
            if "/test/" in name:
                if re.search(r'@(?:[\w.]+\.)?(?:Disabled|Ignore|skip|skipIf|skipUnless|expectedFailure)\b'
                             r'|(?:assertTrue|assertFalse|check|require)\s*\(\s*(?:true|false|True|False)\s*[,)]'
                             r'|\b(?:assertEquals|assertEqual)\s*\(\s*(\w+)\s*,\s*\1\s*[,)]', code):
                    errors.append(f"{name}: skipped or constant test")
            if name.endswith(".gradle.kts") and re.search(
                    r'\b(?:ignoreFailures\s*=\s*true|onlyIf\s*\{\s*false\s*}|(?:test|check)\.enabled\s*=\s*false)', code):
                errors.append(f"{name}: review disabled task or ignored failures")
    for module in removed_tests - added_tests:
        errors.append(f"{module}: test removal needs replacement coverage in the same module")
    require(not errors, "\n".join(sorted(set(errors))))
    return files


FIELDS = ("actor", "done", "removed", "remaining", "evidence", "review")


def validate(note, files, deleted):
    require(isinstance(note, dict) and set(note) == set(FIELDS),
            "Expected fields: " + ", ".join(FIELDS))
    for key, value in note.items():
        require(isinstance(value, str) and value.strip() and not re.fullmatch(
            r"(?i)(?:todo|tbd|n/?a|待填|待补|略|同上|占位|[-.。…]+)", value.strip()), "Fill " + key)
    for key in ("actor", "done", "evidence", "review"):
        require(note[key].strip().lower() not in ("无", "none", "ok", "完成", "通过", "ai", "未知"), "Explain " + key)
    require(len({note[k].strip() for k in ("done", "evidence", "review")}) == 3,
            "Describe changes, evidence and review separately")
    if deleted:
        require(note["removed"].strip().lower() not in ("无", "none", "没有"), "Explain deleted files")
    if any(production(f) for f in files):
        require(re.search(r"\b[\w$]+Test(?:s)?\b", note["evidence"]), "Cite a passing behavior test class")


def junit(root):
    passed = set()
    for report in root.glob("epiphy-*/build/test-results/test/TEST-*.xml"):
        for case in ET.parse(report).iter("testcase"):
            require(case.find("failure") is None and case.find("error") is None,
                    f"Failed test in {report.name}")
            if case.find("skipped") is None:
                passed.add(case.attrib["classname"].split(".")[-1])
    expected = {f.stem for f in root.glob("epiphy-*/src/test/**/*Test.*")
                if f.suffix in (".java", ".kt") and "@Test" in f.read_text(encoding="utf-8")}
    require(expected <= passed, f"Missing test suites: {sorted(expected - passed)}")
    return sorted(passed)


def attest(files, note, passed):
    require("EngineeringCharterGuardTest" in passed, "Missing engineering guard results")
    if any(production(f) for f in files):
        cited = set(re.findall(r"\b[\w$]+Test(?:s)?\b", note["evidence"]))
        require(cited and cited <= set(passed), f"No passing results for {sorted(cited - set(passed))}")
        require(cited - {"EngineeringCharterGuardTest"}, "Cite behavior beyond structural guards")


def archive():
    return Path(git("rev-parse", "--absolute-git-dir")) / "epiphy-audit"


def digest(data):
    return hashlib.sha256(json.dumps(data, sort_keys=True, ensure_ascii=False).encode()).hexdigest()


def record(note, offline):
    head, tree = snapshot()
    files = policy(head, tree)
    deleted = changes_deleted(head, tree)
    validate(note, files, deleted)
    # Export only the index. Unstaged edits and old build results cannot supply evidence.
    with tempfile.TemporaryDirectory(prefix="epi-") as tmp:
        root = Path(tmp)
        git("checkout-index", "--all", "--prefix=" + root.as_posix() + "/")
        env = {k: v for k, v in os.environ.items() if not k.startswith("GIT_")}
        cmd = [str(root / "gradlew.bat")] if os.name == "nt" else ["sh", "./gradlew"]
        if offline:
            home = Path(env.get("GRADLE_USER_HOME", Path.home() / ".gradle"))
            dists = home / "wrapper/dists"
            wrapper = (root / "gradle/wrapper/gradle-wrapper.properties").read_text()
            executable = "gradle.bat" if os.name == "nt" else "gradle"
            if "gradle-8.10.2-bin.zip" in wrapper and not any(dists.glob(
                    f"gradle-8.10.2-bin/*/gradle-8.10.2/bin/{executable}")):
                cached = next(dists.glob(f"gradle-8.12.1-bin/*/gradle-8.12.1/bin/{executable}"), None)
                if cached:
                    print("Offline fallback: cached Gradle 8.12.1", flush=True)
                    cmd = [str(cached)]
        cmd += ["check", "build", "--no-build-cache", "--console=plain"]
        if offline:
            cmd.append("--offline")
        subprocess.run([sys.executable, "-B", "tools/test_epiphy_gate.py"], cwd=root, env=env, check=True)
        subprocess.run(cmd, cwd=root, env=env, check=True)
        passed = junit(root)
        attest(files, note, passed)
    require(snapshot() == (head, tree), "Index or HEAD changed. Record again.")
    data = dict(head=head, tree=tree, files=files, deleted=deleted, note=note,
                passed=passed, command=cmd, time=dt.datetime.now(dt.timezone.utc).isoformat())
    folder = archive()
    folder.mkdir(exist_ok=True)
    path = folder / f"{head}-{tree}-{digest(data)}.json"
    with path.open("x", encoding="utf-8") as out:
        json.dump(data, out, ensure_ascii=False, indent=2)
    print(path)


def changes_deleted(head, tree):
    raw = git("diff", "--no-renames", "--diff-filter=D", "--name-only", "-z", head, tree)
    return [name for name in raw.split("\0") if name]


def verify():
    head, tree = snapshot()
    files = policy(head, tree)
    paths = list(archive().glob(f"{head}-{tree}-*.json"))
    require(paths, "Missing current local evidence. Run python tools/epiphy_gate.py record <note.json>")
    path = max(paths, key=lambda p: p.stat().st_mtime_ns)
    data = json.loads(path.read_text(encoding="utf-8"))
    require(path.stem == f"{head}-{tree}-{digest(data)}", "Record changed")
    deleted = changes_deleted(head, tree)
    require((data["head"], data["tree"], data["files"], data["deleted"]) ==
            (head, tree, files, deleted), "Record mismatch")
    validate(data["note"], files, deleted)
    attest(files, data["note"], data["passed"])
    print("Epiphy evidence:", path)


def main():
    parser = argparse.ArgumentParser()
    sub = parser.add_subparsers(dest="action", required=True)
    put = sub.add_parser("record")
    put.add_argument("note", type=Path)
    put.add_argument("--offline", action="store_true")
    sub.add_parser("verify")
    ci = sub.add_parser("diff")
    ci.add_argument("base")
    ci.add_argument("tree")
    sub.add_parser("reports")
    args = parser.parse_args()
    if args.action == "record":
        record(json.loads(args.note.read_text(encoding="utf-8-sig")), args.offline)
    elif args.action == "verify":
        verify()
    elif args.action == "reports":
        attest([], {}, junit(Path.cwd()))
    else:
        policy(args.base, args.tree)


if __name__ == "__main__":
    try:
        main()
    except (ValueError, OSError, KeyError, subprocess.CalledProcessError) as error:
        sys.exit(f"Epiphy gate: {error}")
