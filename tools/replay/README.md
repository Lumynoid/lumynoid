# Replay: measure what a harness change does to real tasks

A dev tool that runs a set of hand-written tasks through the app's real `TaskRunner`, `ContextAssembler`, router and adapters
at any commit, against real providers, and prints one table per provider that compares two commits: did each task pass, how many
provider requests it took, how many tokens. It lives in the `:userland` unit-test source set, so nothing of it is in an APK.

No LLM judges anything. A task passes when it finished and every check you gave holds.

## What you need

- Docker, and the image the shell commands run in: `python3 tools/replay/replay.py build-image` (Debian trixie with bash, python3,
  pytest, node, git; the network is used while the image is built, never while it runs).
- The Android SDK and Gradle as for the normal build (`local.properties` is copied into each worktree).
- A providers file and, for a real provider, its API key in the environment.

Without Docker the run stops with a message. A command never runs on the host. Before anything is sent, the run starts one container
through the same command line as a real command (`true`); if Docker refuses (exit 125, for example), it stops with a message, so such a
refusal is never scored as a command that failed. It also refuses to run as root (uid 0): commands run as your own user id.

## Run

```
python3 tools/replay/replay.py run \
    --commits 9e8e85e 5a721e8 HEAD \
    --providers ~/replay/providers.json \
    --out ~/replay/results
```

`--out` must be outside the repository; the script and the harness both refuse a folder inside any git working tree.
For each commit the script makes a git worktree under `<out>/worktrees`, copies the harness into it (the same source for every
commit; old commits also get the test dependencies appended to `userland/build.gradle.kts`), and runs Gradle there. The first
build of a commit takes minutes; `--keep-worktrees` keeps and reuses them. When two or more commits ran, the table for the first
and the last follows. Compare any pair later:

```
python3 tools/replay/replay.py compare --out ~/replay/results --base 9e8e85e --head HEAD [--provider id]
```

Other options: `--repeat N` (run each task N times; the table then shows pass counts and means, because one run per task is noisy),
`--only id,id`, `--tasks DIR` (a private task folder), `--retry-errors`, `--image`.

Results are one JSON file per attempt: `<out>/results/<full commit sha>/<provider>/<task>#<repeat>.json`. Started again, a run keeps
the rows it already has and runs only the missing ones; `progress.log` of the commit shows only what the latest run did. A row stores a
digest of the task (its file and workspace) and of the provider's kind, base URL and model (never the key). A row with another digest is
run again, and writing a row deletes the other rows of that provider and task that have another digest, so results of different versions
are never mixed. `compare` names every task whose rows come from different versions, within one commit or between the two, and tells you
to run it again. A row that ended in a provider error is kept unless `--retry-errors` is given.

Every commit keeps its own defaults, so a call limit (20 before story 12.3, 256 after) or a context limit is part of what is measured.
The harness counts calls and tokens itself from the router's `Routed` and `Usage` chunks, and asks every OpenAI-style request for stream
usage (the first commits do not), so the numbers are comparable. A count a provider did not send is shown as missing (`-`, or a number
with `?` when only some requests sent one), never as 0. (At 9e8e85e a count the provider left out arrives as 0; the harness reads a 0 as not sent, for input and for output.)

## The providers file

```json
{"providers": [
  {"id": "openrouter", "name": "OpenRouter", "kind": "openai_compatible",
   "baseUrl": "https://openrouter.ai/api/v1", "model": "vendor/model", "apiKeyEnv": "OPENROUTER_API_KEY"},
  {"id": "anthropic", "kind": "anthropic", "baseUrl": "https://api.anthropic.com/v1", "model": "a-model", "apiKeyEnv": "ANTHROPIC_API_KEY"}
]}
```

`kind` is `openai_compatible` (default) or `anthropic`. The key is read from the environment variable named by `apiKeyEnv`; it is
never written to a file. A provider on localhost may leave `apiKeyEnv` out. Each provider is replayed alone, with no backups, so a
rate limit never moves calls to another provider.

Do not replay against a real provider before you have chosen the providers and set the keys. A normal `./gradlew test` never replays: the
entry test is skipped unless `LUMYNOID_REPLAY_DIR` is set, which only `replay.py run` does.

## How to write a task

A task is a folder `tasks/<id>/` with `task.json` and, optionally, `workspace/` (files the task starts with). The folder name is the id
(lower-case letters, digits, hyphens).

```json
{"id": "csv-summary", "scope": "chat", "prompt": "…",
 "history": [["user", "…"], ["assistant", "…"]],
 "instructions": "…",
 "web": {"search": [{"url": "https://…", "title": "…", "snippet": "…"}], "pages": {"https://…": "page text"}},
 "check": {"files": ["out.md"], "answerContains": ["42"], "command": "python3 -m pytest -q"},
 "timeoutMinutes": 10}
```

- `prompt` is the new message. `scope` is `chat` (default; a plain chat's scratch workspace) or `project`.
- `history` is earlier turns, alternating, starting with the user and ending with the assistant. They are in the conversation before
  the prompt; no tool calls in them.
- `instructions` are the project's instructions; they need `"scope": "project"`.
- `web` answers `web_search` (always with all its entries) and `web_read` (only for the listed URLs; any other URL fails and is
  counted as unmatched). Nothing reaches the network. A task without `web` gets failed results that say there is no fixture.
- `check` needs at least one of: `files` (workspace-relative paths that must exist), `answerContains` (texts the final answer must contain,
  ignoring case) and `command` (a shell command that must exit 0, run in the finished workspace in the same box as the task's own commands).
  The task must also have finished. A path that is absolute or leaves the workspace is refused.
- Every attempt starts from a fresh copy of `workspace/`. A link inside it is refused.

Not replayed: attachments, schedules, skills, background processes, package installs. A task file with an unknown key, no check, or a bad
path stops the whole run before anything is sent, and the message names the file and the problem.

The committed tasks are synthetic. To replay tasks that look like your own work, write them in a folder outside the repository (never
copy text, names or files out of your chats into the repository) and pass `--tasks`.

## The box

Each `shell_exec` runs as one `docker run --rm` container: no network, not root (your user id), all capabilities dropped,
no new privileges, read-only system, limits on memory (1 GB), processes (256) and CPUs (2), and only three mounts: the workspace copy at
`/workspace`, the task's own HOME at `/home/lumynoid` and its own `/tmp`. A command over its time limit, and a cancelled task, remove the container. If a run is killed
hard, `docker ps -a --filter name=lumynoid-replay-` shows what is left.

Every approval card is approved automatically: the replay measures the harness, not the owner.

## Reading the table

Smoke-test data from two scripted providers (not a real provider's numbers):

```
Provider fake-a
task            9e8e85ec6f83: result  calls      in  out  5544937e806a: result  calls      in  out
needs-25-calls  fail*                    20  37,228  240  pass                     26  67,666  303
total           0/1 pass                 20  37,228  240  1/1 pass                 26  67,666  303
```

- `pass`: finished and every check held. `fail`: a check failed (named in the row file), or the commit stopped the task (`*` after the
  result: the call limit was reached; the first commits end the task at 20 requests). `error`: the provider could not answer (auth, rate
  limit, quota, network, server): no verdict about the commit; a fault of the tool itself is an `error` too, with a reason that starts
  with `harness:`. `timeout`: no end in time, task cancelled.
- Under each table, every row that is not a pass is listed with commit, task, repeat, reason and the failed checks by name.
- `calls` are provider requests (every `Routed`, so a resend after a refusal counts). `in` and `out` are summed from the provider's usage
  reports. With `--repeat`, results read `2/3 pass` and numbers are means.

## What one run costs

Counted, not measured against a real provider: a task takes at least one provider request per model reply. The two web-chain tasks
(24 and 22 notes, each naming only the next URL, the pages outside the workspace) cannot be shortened, so they need at least 25 and 23
requests; the first commits stop a task at 20, which is the point of them. The other 14 tasks are a handful of requests each. The only
measured figure is from the smoke test: a 26-request task whose context stays tiny sent about 68,000 input tokens in all, because every
request resends the conversation. The 16 tasks therefore need on the order of 150 requests and a few hundred thousand to a few million
input tokens per commit and provider (an estimate; prompt caching, where a commit has it, is counted inside the input figure). `--repeat N`
and every extra commit or provider multiply it. Start with `--only` on a few tasks and one provider.

## Smoke test without any provider

```
python3 tools/replay/replay.py smoke --commits 9e8e85e 5a721e8 HEAD --out ~/replay/smoke
```

starts two scripted providers on localhost (`fake_provider.py`: one wants 25 tool calls before it answers, one wants 3; both first run a
shell command in the box, search, and read a fixture page), replays the synthetic task in `smoke-tasks/` at each commit, and prints the
table. The 25-call task fails at the first commit (its limit is 20 requests) and passes at the others, and the task's file, command and
answer checks hold at all three, so the box, the fixture web tools, the card approval and the checks run at every commit. `python3 tools/replay/replay.py self-test` checks the script itself and needs neither Gradle nor Docker.
