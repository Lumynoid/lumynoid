#!/usr/bin/env python3
"""Replay hand-written tasks through the harness of any commit and compare two commits.

  replay.py run --commits 9e8e85e HEAD --providers providers.json --out ~/replay-results
  replay.py compare --out ~/replay-results --base 9e8e85e --head HEAD
  replay.py build-image            the Docker image shell commands run in
  replay.py smoke --commits ...    the same, against two scripted providers on localhost (no tokens, no network)
  replay.py self-test

Standard library only. The harness is Kotlin in userland/src/test/.../replay; this script puts a copy of it into a git worktree
of each commit, runs it through Gradle there, and reads the result files. Nothing here talks to a provider itself.
"""
import argparse
import json
import os
import re
import shutil
import subprocess
import sys
import tempfile
import threading
import unittest
from pathlib import Path

sys.dont_write_bytecode = True  # importing fake_provider must not leave a __pycache__ in the repository

REPO = Path(__file__).resolve().parents[2]
HERE = Path(__file__).resolve().parent
HARNESS = Path("userland/src/test/kotlin/dev/lusalhi/lumynoid/userland/replay")
TEST_CLASS = "dev.lusalhi.lumynoid.userland.replay.ReplayRun"
IMAGE = "lumynoid-replay:trixie"
DEPS_MARKER = 'project(":llm")'
DEPS_BLOCK = """
dependencies {
    testImplementation(project(":llm"))
    testImplementation(libs.ktor.client.okhttp)
    testImplementation(libs.ktor.client.mock)
}
"""


class ReplayError(Exception):
    """A problem to tell the user in one message; the script then exits with status 2."""


def git(*args, cwd=REPO, check=True):
    done = subprocess.run(["git", *args], cwd=cwd, capture_output=True, text=True)
    if check and done.returncode != 0:
        raise ReplayError(f"git {' '.join(args)} failed: {done.stderr.strip()}")
    return done.stdout.strip()


def resolve_commit(rev, cwd=REPO):
    return git("rev-parse", "--verify", f"{rev}^{{commit}}", cwd=cwd)


# ---------------------------------------------------------------- folders and worktrees

def check_out_dir(path, repo=REPO):
    """Results must never go inside a git working tree: they hold what models answered to the owner's kind of work."""
    real = Path(os.path.realpath(path))
    top = Path(os.path.realpath(git("rev-parse", "--show-toplevel", cwd=repo)))
    for candidate in [real, *real.parents]:
        if (candidate / ".git").exists() or candidate == top:
            raise ReplayError(f"{path} is inside a git repository ({candidate}); use a folder outside it")
    return real


def ensure_deps(build_file):
    """Old commits lack the harness's test dependencies; HEAD has them. Appends the same block once."""
    text = Path(build_file).read_text()
    if DEPS_MARKER in text:
        return False
    Path(build_file).write_text(text.rstrip("\n") + "\n" + DEPS_BLOCK)
    return True


def copy_harness(source_repo, worktree):
    """The harness source (not its own unit tests) goes into the worktree unchanged: one source for every commit."""
    source = Path(source_repo) / HARNESS
    if not source.is_dir():
        raise ReplayError(f"the harness source is missing: {source}")
    target = Path(worktree) / HARNESS
    if target.exists():
        shutil.rmtree(target)
    target.mkdir(parents=True)
    names = sorted(p.name for p in source.glob("*.kt") if not p.name.endswith("Test.kt"))
    for name in names:
        shutil.copy2(source / name, target / name)
    return names


def make_worktree(sha, path, repo=REPO, keep=False):
    path = Path(path)
    if path.exists():
        same = (path / ".git").exists() and git("rev-parse", "HEAD", cwd=path, check=False) == sha
        if keep and same:
            return path
        git("worktree", "remove", "--force", str(path), cwd=repo, check=False)
        shutil.rmtree(path, ignore_errors=True)
        git("worktree", "prune", cwd=repo, check=False)
    path.parent.mkdir(parents=True, exist_ok=True)
    git("worktree", "add", "--detach", str(path), sha, cwd=repo)
    local = Path(repo) / "local.properties"  # not in git; the Android SDK location
    if local.is_file():
        shutil.copy2(local, path / "local.properties")
    return path


def drop_worktree(path, repo=REPO):
    git("worktree", "remove", "--force", str(path), cwd=repo, check=False)
    shutil.rmtree(path, ignore_errors=True)
    git("worktree", "prune", cwd=repo, check=False)


# ---------------------------------------------------------------- run

def run_commit(sha, args, out):
    work = out / "worktrees" / sha[:12]
    results = out / "results" / sha
    logs = out / "logs"
    logs.mkdir(parents=True, exist_ok=True)
    results.mkdir(parents=True, exist_ok=True)
    print(f"== {sha[:12]}: preparing a worktree")
    make_worktree(sha, work, keep=args.keep_worktrees)
    try:
        copy_harness(REPO, work)
        ensure_deps(work / "userland" / "build.gradle.kts")
        env = dict(os.environ)
        env.update({
            "LUMYNOID_REPLAY_DIR": str(results),
            "LUMYNOID_REPLAY_TASKS": str(Path(args.tasks).resolve()),
            "LUMYNOID_REPLAY_PROVIDERS": str(Path(args.providers).resolve()),
            "LUMYNOID_REPLAY_COMMIT": sha,
            "LUMYNOID_REPLAY_REPEAT": str(args.repeat),
            "LUMYNOID_REPLAY_IMAGE": args.image,
            "LUMYNOID_REPLAY_RETRY_ERRORS": "1" if args.retry_errors else "0",
        })
        if args.only:
            env["LUMYNOID_REPLAY_ONLY"] = args.only
        # Environment variables are no Gradle inputs: --rerun makes the test run again instead of reusing an earlier result.
        command = ["./gradlew", ":userland:testDebugUnitTest", "--tests", TEST_CLASS, "--rerun", "--console=plain"]
        log = logs / f"{sha[:12]}.log"
        (results / "progress.log").write_text("")  # a resumed run must not show the lines of the earlier one as new
        print(f"== {sha[:12]}: replaying (Gradle log: {log})")
        with open(log, "w") as handle:
            done = subprocess.run(command, cwd=work, env=env, stdout=handle, stderr=subprocess.STDOUT)
        progress = results / "progress.log"
        if progress.is_file():
            print(progress.read_text().rstrip())
        if done.returncode != 0:
            tail = "\n".join(log.read_text().splitlines()[-40:])
            raise ReplayError(f"the replay at {sha[:12]} failed (Gradle exit {done.returncode}). End of the log:\n{tail}")
    finally:
        if not args.keep_worktrees:
            drop_worktree(work)


def cmd_run(args):
    out = check_out_dir(args.out)
    out.mkdir(parents=True, exist_ok=True)
    if not Path(args.providers).is_file():
        raise ReplayError(f"{args.providers}: no such providers file")
    if not Path(args.tasks).is_dir():
        raise ReplayError(f"{args.tasks}: no such task folder")
    shas = [resolve_commit(rev) for rev in args.commits]
    for sha in shas:
        run_commit(sha, args, out)
    if len(shas) >= 2:
        print()
        print(render_all(out, shas[0], shas[-1]))
    return 0


# ---------------------------------------------------------------- compare

def load_rows(folder):
    """provider -> task -> rows (by repeat) from `<folder>/<provider>/<task>#<repeat>.json`."""
    found = {}
    folder = Path(folder)
    if not folder.is_dir():
        return found
    for file in sorted(folder.glob("*/*.json")):
        try:
            row = json.loads(file.read_text())
        except ValueError:
            continue
        if not isinstance(row, dict) or "task" not in row or "status" not in row:
            continue
        found.setdefault(file.parent.name, {}).setdefault(row["task"], []).append(row)
    for tasks in found.values():
        for rows in tasks.values():
            rows.sort(key=lambda r: r.get("repeat", 0))
    return found


def _mean(values):
    return sum(values) / len(values)


def _token_cell(rows, key):
    """The mean count over the rows that have one; '?' marks that some rows did not send one, '-' that none did. Never 0 by default."""
    missing_key = "inputMissing" if key == "inputTokens" else "outputMissing"
    values = [r[key] for r in rows if r.get(key) is not None]
    partial = any(r.get(key) is None or r.get(missing_key, 0) > 0 for r in rows)
    return (_mean(values) if values else None), partial


def _fmt_number(value, partial):
    if value is None:
        return "-"
    return f"{round(value):,}" + ("?" if partial else "")


def summarize(rows):
    """One cell group of the table for a task at one commit, or None when the commit has no row."""
    if not rows:
        return None
    n = len(rows)
    passes = sum(1 for r in rows if r["status"] == "pass")
    if n == 1:
        result = rows[0]["status"]
    else:
        result = f"{passes}/{n} pass"
        for status in ("error", "timeout"):
            count = sum(1 for r in rows if r["status"] == status)
            if count:
                result += f" {count}{status[:3]}"
    if any(r.get("budgetReached") for r in rows):
        result += "*"
    calls = _mean([r.get("calls", 0) for r in rows])
    inp, in_partial = _token_cell(rows, "inputTokens")
    out, out_partial = _token_cell(rows, "outputTokens")
    return {"result": result, "passes": passes, "n": n, "calls": calls,
            "in": inp, "in_partial": in_partial, "out": out, "out_partial": out_partial}


def _total(cells, key):
    present = [c for c in cells if c is not None]
    values = [c[key] for c in present if c[key] is not None]
    partial = any(c[key] is None or c[key + "_partial"] for c in present)
    return (sum(values) if values else None), partial


def render_table(provider, base_label, head_label, base_rows, head_rows):
    tasks = sorted(set(base_rows) | set(head_rows))
    header = ["task", f"{base_label}: result", "calls", "in", "out", f"{head_label}: result", "calls", "in", "out"]
    lines = []
    cells = {"base": [], "head": []}
    for task in tasks:
        line = [task]
        for side, source in (("base", base_rows), ("head", head_rows)):
            cell = summarize(source.get(task, []))
            cells[side].append(cell)
            if cell is None:
                line += ["-", "-", "-", "-"]
            else:
                calls = f"{cell['calls']:.1f}" if cell["n"] > 1 else f"{cell['calls']:.0f}"
                line += [cell["result"], calls, _fmt_number(cell["in"], cell["in_partial"]), _fmt_number(cell["out"], cell["out_partial"])]
        lines.append(line)
    total = ["total"]
    for side in ("base", "head"):
        side_cells = cells[side]
        present = [c for c in side_cells if c is not None]
        passes = sum(1 for c in present if c["passes"] == c["n"])
        calls = sum(c["calls"] for c in present)
        tin, tin_partial = _total(side_cells, "in")
        tout, tout_partial = _total(side_cells, "out")
        total += [f"{passes}/{len(tasks)} pass", f"{calls:.0f}" if present else "-", _fmt_number(tin, tin_partial), _fmt_number(tout, tout_partial)]
    widths = [max(len(str(row[i])) for row in [header, *lines, total]) for i in range(len(header))]

    def fmt(row):
        return "  ".join(str(cell).ljust(widths[i]) if i in (0, 1, 5) else str(cell).rjust(widths[i]) for i, cell in enumerate(row))

    rule = "  ".join("-" * w for w in widths)
    return "\n".join([f"Provider {provider}", fmt(header), rule, *map(fmt, lines), rule, fmt(total)])


def digest_warnings(*row_sets):
    """Tasks whose rows were made from different versions of the task (or model): within one commit or between commits."""
    digests = {}
    for rows in row_sets:
        for task, task_rows in rows.items():
            digests.setdefault(task, set()).update(r.get("digest") for r in task_rows)
    return sorted(task for task, found in digests.items() if len(found) > 1)


def render_problems(*row_sets):
    """Every row that is not a pass, with commit, task, repeat, reason and the failed checks."""
    lines = []
    for rows in row_sets:
        for task in sorted(rows):
            for r in rows[task]:
                if r["status"] == "pass":
                    continue
                text = f"  {r.get('commit', '?')[:12]} {task}#{r.get('repeat', '?')} {r['status']}"
                if r.get("reason"):
                    text += f": {r['reason']}"
                lines.append(text)
                for check in r.get("failedChecks", []):
                    lines.append(f"      - {check}")
    return "Rows that are not a pass:\n" + "\n".join(lines) if lines else ""


LEGEND = (
    "pass = every check held and the task finished; fail = a check failed or the commit stopped the task (* = call limit reached); "
    "error = the provider could not answer (no verdict), or the tool itself failed (reason 'harness: ...'); timeout = no end in time.\n"
    "Tokens are summed from the provider's own usage reports; '?' = some requests sent none, '-' = none did. Several repeats show the mean."
)


def render_all(out, base_sha, head_sha, provider=None):
    base = load_rows(Path(out) / "results" / base_sha)
    head = load_rows(Path(out) / "results" / head_sha)
    providers = sorted(set(base) | set(head))
    if provider:
        providers = [p for p in providers if p == provider]
    if not providers:
        raise ReplayError(f"no results for {base_sha[:12]} or {head_sha[:12]} under {out}/results")
    tables = []
    for p in providers:
        base_rows, head_rows = base.get(p, {}), head.get(p, {})
        parts = [render_table(p, base_sha[:12], head_sha[:12], base_rows, head_rows)]
        problems = render_problems(base_rows, head_rows)
        if problems:
            parts.append(problems)
        stale = digest_warnings(base_rows, head_rows)
        if stale:
            parts.append("Not comparable: " + ", ".join(stale) + " were made from different versions of the task or model; "
                         "run them again (delete their rows, or run again with the same --tasks and providers).")
        tables.append("\n\n".join(parts))
    return "\n\n".join(tables) + "\n\n" + LEGEND


def _result_dir_name(out, rev):
    """A full SHA from git when the revision exists in the repository, else the name of an existing result folder."""
    try:
        return resolve_commit(rev)
    except ReplayError:
        if (Path(out) / "results" / rev).is_dir():
            return rev
        raise


def cmd_compare(args):
    out = Path(args.out)
    print(render_all(out, _result_dir_name(out, args.base), _result_dir_name(out, args.head), args.provider))
    return 0


# ---------------------------------------------------------------- image and smoke test

def cmd_build_image(args):
    return subprocess.run(["docker", "build", "-t", args.image, str(HERE)]).returncode


def cmd_smoke(args):
    """Two scripted providers on localhost (one asks for 25 tool calls, one for 3) and the synthetic smoke tasks."""
    sys.path.insert(0, str(HERE))
    import fake_provider

    servers = [fake_provider.make_server(0, calls, "REPLAY-OK-42") for calls in (25, 3)]
    for server in servers:
        threading.Thread(target=server.serve_forever, daemon=True).start()
    out = check_out_dir(args.out)
    out.mkdir(parents=True, exist_ok=True)
    providers = {"providers": [
        {"id": f"fake-{name}", "baseUrl": f"http://127.0.0.1:{server.server_address[1]}/v1", "model": "fake-model"}
        for name, server in zip("ab", servers)
    ]}
    file = out / "smoke-providers.json"
    file.write_text(json.dumps(providers))
    args.providers = str(file)
    args.tasks = str(HERE / "smoke-tasks")
    try:
        return cmd_run(args)
    finally:
        for server in servers:
            server.shutdown()


# ---------------------------------------------------------------- self-test

def _row(task, status="pass", calls=1, input_tokens=100, output_tokens=10, repeat=1, in_missing=0, out_missing=0, budget=False):
    return {"commit": "c", "provider": "p", "task": task, "repeat": repeat, "status": status, "reason": None, "failedChecks": [],
            "calls": calls, "inputTokens": input_tokens, "inputMissing": in_missing, "outputTokens": output_tokens,
            "outputMissing": out_missing, "cacheReadTokens": None, "budgetReached": budget, "webSearches": 0, "webUnmatched": 0,
            "elapsedMillis": 1, "digest": "d"}


def render_all_from(base, head):
    """render_all over rows kept in memory, for the self-test."""
    with tempfile.TemporaryDirectory() as tmp:
        for name, side in (("base", base), ("head", head)):
            for provider, tasks in side.items():
                folder = Path(tmp) / "results" / name / provider
                folder.mkdir(parents=True, exist_ok=True)
                for task, rows in tasks.items():
                    for row in rows:
                        (folder / f"{task}#{row['repeat']}.json").write_text(json.dumps(row))
        return render_all(tmp, "base", "head")


class SelfTest(unittest.TestCase):
    def test_a_results_folder_inside_a_repository_is_refused(self):
        with tempfile.TemporaryDirectory() as tmp:
            repo = Path(tmp) / "repo"
            repo.mkdir()
            subprocess.run(["git", "init", "-q", str(repo)], check=True)
            with self.assertRaises(ReplayError):
                check_out_dir(repo / "deep" / "results", repo=repo)
            link = Path(tmp) / "link"
            link.symlink_to(repo)
            with self.assertRaises(ReplayError):
                check_out_dir(link / "results", repo=repo)
            outside = Path(tmp) / "outside" / "results"
            self.assertEqual(check_out_dir(outside, repo=repo), Path(os.path.realpath(outside)))

    def test_commits_resolve_to_full_shas(self):
        with tempfile.TemporaryDirectory() as tmp:
            subprocess.run(["git", "init", "-q", tmp], check=True)
            for n in (1, 2):
                (Path(tmp) / "f").write_text(str(n))
                subprocess.run(["git", "-C", tmp, "add", "f"], check=True)
                subprocess.run(["git", "-C", tmp, "-c", "user.name=t", "-c", "user.email=t@t", "commit", "-q", "-m", str(n)], check=True)
            head = resolve_commit("HEAD", cwd=tmp)
            self.assertEqual(len(head), 40)
            self.assertEqual(resolve_commit(head[:8], cwd=tmp), head)
            self.assertNotEqual(resolve_commit("HEAD~1", cwd=tmp), head)
            with self.assertRaises(ReplayError):
                resolve_commit("no-such-rev", cwd=tmp)

    def test_test_dependencies_are_appended_once(self):
        with tempfile.TemporaryDirectory() as tmp:
            file = Path(tmp) / "build.gradle.kts"
            file.write_text("plugins {}\n")
            self.assertTrue(ensure_deps(file))
            once = file.read_text()
            self.assertIn('testImplementation(project(":llm"))', once)
            self.assertFalse(ensure_deps(file))
            self.assertEqual(file.read_text(), once)

    def test_the_harness_copy_leaves_out_its_own_unit_tests(self):
        with tempfile.TemporaryDirectory() as tmp:
            source = Path(tmp) / "src"
            (source / HARNESS).mkdir(parents=True)
            for name in ("ReplayRun.kt", "ReplayTask.kt", "ReplayHarnessTest.kt", "notes.txt"):
                (source / HARNESS / name).write_text("x")
            names = copy_harness(source, Path(tmp) / "work")
            self.assertEqual(names, ["ReplayRun.kt", "ReplayTask.kt"])
            self.assertFalse((Path(tmp) / "work" / HARNESS / "ReplayHarnessTest.kt").exists())

    def test_the_table_shows_missing_counts_as_missing_and_never_as_zero(self):
        base = {"a": [_row("a", input_tokens=None, output_tokens=None, in_missing=1, out_missing=1)],
                "b": [_row("b", "fail", calls=20, budget=True, input_tokens=1000, output_tokens=50)],
                "c": [_row("c", "error", calls=0)]}
        head = {"a": [_row("a", calls=3, input_tokens=300, output_tokens=30)],
                "b": [_row("b", calls=25, input_tokens=2000, output_tokens=80)],
                "c": [_row("c", "timeout")]}
        text = render_table("prov", "old", "new", base, head)
        lines = {line.split()[0]: line for line in text.splitlines() if line and line.split()[0] in ("a", "b", "c", "total")}
        self.assertIn("fail*", lines["b"])
        self.assertIn("error", lines["c"])
        self.assertIn("timeout", lines["c"])
        # Task a at the old commit: both counts missing -> '-', not 0.
        cells = [cell.strip() for cell in lines["a"].split("  ") if cell.strip()]
        self.assertEqual(cells[:5], ["a", "pass", "1", "-", "-"])
        # The old column's token totals cover only what was reported, and say so.
        self.assertIn("1,100?", lines["total"])
        self.assertIn("1/3 pass", lines["total"])
        self.assertIn("2/3 pass", lines["total"])

    def test_every_row_that_is_not_a_pass_is_listed_with_its_reason_and_checks(self):
        failed = dict(_row("a", "fail"), reason="checks failed", failedChecks=["file x is missing", 'answer lacks "42"'])
        errored = dict(_row("b", "error"), reason="harness: IOException: boom", repeat=2)
        text = render_problems({"a": [failed], "b": [errored], "c": [_row("c")]})
        self.assertIn("a#1 fail: checks failed", text)
        self.assertIn("- file x is missing", text)
        self.assertIn('- answer lacks "42"', text)
        self.assertIn("b#2 error: harness: IOException: boom", text)
        self.assertNotIn("c#1", text)
        self.assertEqual(render_problems({"c": [_row("c")]}), "")
        table = render_all_from({"p": {"a": [failed]}}, {"p": {"a": [_row("a")]}})
        self.assertIn("file x is missing", table)
        self.assertIn("harness: ...", LEGEND)

    def test_tasks_made_from_different_versions_are_named(self):
        old = {"a": [dict(_row("a"), digest="v1")], "b": [dict(_row("b"), digest="v1"), dict(_row("b", repeat=2), digest="v2")]}
        new = {"a": [dict(_row("a"), digest="v2")], "c": [dict(_row("c"), digest="v1")]}
        self.assertEqual(digest_warnings(old, new), ["a", "b"])
        self.assertEqual(digest_warnings(new, {"c": [dict(_row("c"), digest="v1")]}), [])
        text = render_all_from({"p": old}, {"p": new})
        self.assertIn("Not comparable: a, b", text)
        self.assertIn("run them again", text)

    def test_repeats_show_pass_counts_and_means(self):
        rows = [_row("a", "pass", calls=2, repeat=1), _row("a", "fail", calls=4, repeat=2), _row("a", "error", calls=1, repeat=3)]
        cell = summarize(rows)
        self.assertEqual(cell["result"], "1/3 pass 1err")
        self.assertAlmostEqual(cell["calls"], 7 / 3)
        self.assertIsNone(summarize([]))

    def test_results_are_read_by_provider_and_task(self):
        with tempfile.TemporaryDirectory() as tmp:
            for repeat in (2, 1):
                folder = Path(tmp) / "prov"
                folder.mkdir(exist_ok=True)
                (folder / f"a#{repeat}.json").write_text(json.dumps(_row("a", repeat=repeat)))
            (Path(tmp) / "prov" / "broken#1.json").write_text("{")
            rows = load_rows(tmp)
            self.assertEqual([r["repeat"] for r in rows["prov"]["a"]], [1, 2])
            self.assertEqual(load_rows(Path(tmp) / "nothing"), {})

    def test_the_fake_provider_runs_its_script_then_reads_until_enough_and_sends_usage_only_on_request(self):
        sys.path.insert(0, str(HERE))
        import fake_provider

        def body(results, usage=True):
            made = {"tools": [{}], "messages": [{"role": "user"}] + [{"role": "tool"}] * results}
            if usage:
                made["stream_options"] = {"include_usage": True}
            return made

        for results, name in enumerate(["shell_exec", "web_search", "web_read", "shell_read_file", "shell_read_file"]):
            self.assertIn(name, fake_provider.reply(body(results), 5, "ANS"))
        self.assertIn("usage", fake_provider.reply(body(0), 5, "ANS"))
        self.assertNotIn("usage", fake_provider.reply(body(0, usage=False), 5, "ANS"))
        text = fake_provider.reply(body(3), 3, "ANS")  # three results seen, three wanted: the answer
        self.assertIn("ANS", text)
        self.assertNotIn("tool_calls", text)

    def test_the_committed_tasks_are_well_formed_json_with_a_check(self):
        for folder in (HERE / "tasks", HERE / "smoke-tasks"):
            for task in sorted(folder.glob("*/task.json")):
                data = json.loads(task.read_text())
                self.assertEqual(data["id"], task.parent.name, task)
                self.assertTrue(data.get("check"), task)


def cmd_self_test(args):
    suite = unittest.defaultTestLoader.loadTestsFromTestCase(SelfTest)
    result = unittest.TextTestRunner(verbosity=1).run(suite)
    return 0 if result.wasSuccessful() else 1


# ---------------------------------------------------------------- entry

def build_parser():
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    sub = parser.add_subparsers(dest="command", required=True)

    def add_run_options(p):
        p.add_argument("--commits", nargs="+", required=True, help="commits to replay, oldest first (any git revision)")
        p.add_argument("--out", required=True, help="results folder, outside the repository")
        p.add_argument("--repeat", type=int, default=1, help="runs of each task; more than one gives pass counts")
        p.add_argument("--only", help="comma-separated task ids")
        p.add_argument("--image", default=IMAGE, help="Docker image for shell commands")
        p.add_argument("--retry-errors", action="store_true", help="run again the rows that ended in a provider error")
        p.add_argument("--keep-worktrees", action="store_true", help="keep (and reuse) the worktrees, to skip rebuilding")

    run = sub.add_parser("run", help="replay the tasks at each commit")
    add_run_options(run)
    run.add_argument("--providers", required=True, help="providers file (see README)")
    run.add_argument("--tasks", default=str(HERE / "tasks"), help="task folder (default: the committed synthetic tasks)")
    run.set_defaults(func=cmd_run)

    smoke = sub.add_parser("smoke", help="replay against two scripted providers on localhost")
    add_run_options(smoke)
    smoke.set_defaults(func=cmd_smoke)

    compare = sub.add_parser("compare", help="print one table per provider for two commits")
    compare.add_argument("--out", required=True)
    compare.add_argument("--base", required=True)
    compare.add_argument("--head", required=True)
    compare.add_argument("--provider")
    compare.set_defaults(func=cmd_compare)

    image = sub.add_parser("build-image", help="build the Docker image")
    image.add_argument("--image", default=IMAGE)
    image.set_defaults(func=cmd_build_image)

    test = sub.add_parser("self-test", help="check this script")
    test.set_defaults(func=cmd_self_test)
    return parser


def main(argv=None):
    args = build_parser().parse_args(argv)
    try:
        return args.func(args)
    except ReplayError as error:
        print(f"replay: {error}", file=sys.stderr)
        return 2


if __name__ == "__main__":
    sys.exit(main())
