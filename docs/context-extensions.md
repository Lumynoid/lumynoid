# Extending model context

`ContextAssembler` builds each model request from pinned instructions and complete conversation turns. It projects tool results into messages before estimating prompt size or dropping older turns. The request may contain a shortened result; the event log and **Log** details always keep the full output.

Live tool calls and results add only their model messages to the current turn. Truncation policies receive the full outcome at projection time; after that, the event log is the source for the original output.

## Epic 5: web tool output

Return the complete captured result in `ToolOutcome.output` and use `ToolOutcome.truncationHint` to tell `TruncationPolicy` where it may shorten a copy for the model:

- `TEXT` accepts plain text, such as extracted page text. Put exact source URLs in `ToolOutcome.sourceUrls`; the model gets them separately from the text excerpt, and the action log shows them alongside the full output.
- `FILE_CONTENT` accepts a JSON object with a string `content` field, as returned by `shell_read_file`. The model gets valid JSON; `sha256` still describes the full file, not the excerpt.
- `null` means no result-level shortening. The enclosing turn still counts toward the budget and can be dropped if it is historical.

Both policies keep up to 4,096 UTF-16 code units without splitting a surrogate pair and append a marker when they omit content. If the web tool needs another structured format, add a hint and matching policy in `:core`; don't shorten the stored outcome or apply `TEXT` to serialized JSON. Keep the tool call/result pair intact even when the projected result is shortened. If the required context is still too large, the existing context-limit failure applies.

## Epic 6: pinned skill instructions

In **Settings → Skills → Install skill**, pick a local npm package and check the ID and version on the approval card in the new chat. **Approve** stores that `SKILL.md` revision and its SHA-256 in the app-private catalog; **Decline** leaves the catalog unchanged. Both decisions appear in the originating conversation's **Log**. The install is not a model tool and runs no CLI.

The catalog publishes the complete revision atomically and syncs it before the runner records success. If an audit write fails after publication, the runner retries the same result or terminal event without replaying the installation.

An installed skill applies to new tasks in any conversation, not only the one where it was installed.

`SkillArtifact` rejects instruction bodies longer than 4,096 UTF-16 code units; the front matter is not part of this limit. An accepted body is kept verbatim. Catalog records whose saved SHA-256 does not match the document are excluded from new tasks.
If the catalog cannot be read due to a storage error, the task stops with a local error before any provider request. It does not proceed with only the records that happened to be readable.

At the start of each chat task, `ContextAssembler.capture` pins the project instruction followed by the approved skill bodies in skill-ID order. The runner reloads the catalog for a new task, but the same `ContextRequest` retains its snapshot across tool rounds, repair, provider failover, and approval resume.

Pinned messages count toward the context limit before historical turns are fitted. They are never shortened. If required context exceeds the available window, the task fails before sending a provider request.

## Epic 6: local CLI skills

On arm64 Android, open **Settings → Skills → Install skill** and pick a local `.tgz` or `.tar.gz` npm package. The app opens a new chat titled after the file with one install card showing the source, exact revision, digest, entrypoint, and reusable permissions. Approve or decline it there. Approval uses the inspected bytes; it does not download anything or start a runtime call.

A package must contain `SKILL.md`, match its declared version, and declare a JavaScript entrypoint. Self-contained packages install offline without lifecycle scripts; registry dependencies and native addons are not supported. In `package.json`, a skill may propose an exact argument list under `lumynoid.offlineCommands`, for example `{"lumynoid":{"offlineCommands":[["status","--brief"]]}}`. If the install is approved, that exact command can run again on that revision without another card, and without network access. An older installation does not gain permission from a proposal on disk.

Calls outside an approved offline command still require their own card showing the revision, exact arguments, and network access, or are blocked. The isolated worker has no access to project files. Its output can enter the model context and action log.

Inside the skill, the app brokers `lumynoid.request({op: "get", url})` for HTTPS GET (reply has `status` and `bodyBase64`), and `wss-open`, `wss-send` (`text`), `wss-receive`, and `wss-close` for secure WebSocket text. Replies have `ok` or an error. The grant lasts for the displayed run only; direct sockets, redirects, private network routes, and account credentials are not available.

Install the **Lumynoid Skill Test** APK on an arm64 handset, open it, and select **Run Test**. All three checks need internet but no ADB, account, or hosted fixture. Select **Salin laporan** to copy the result and device information. Record the APK digest with the report and keep handset evidence separate from emulator results.

For the separate Android runtime instrumentation test, **Ekspor fixture npm** exports the fixture package for that test to pick.
