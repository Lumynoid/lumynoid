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

In chat, open **Settings → Install sample skill** and check the ID and version on the approval card. **Approve** stores that bundled `SKILL.md` revision and its SHA-256 in the app-private catalog; **Decline** leaves the catalog unchanged. Both decisions appear in the originating conversation's **Log**. The install is not a model tool and runs no CLI.

The catalog publishes the complete revision atomically and syncs it before the runner records success. If an audit write fails after publication, the runner retries the same result or terminal event without replaying the installation.

After reopening the app, ask for the sample skill's confirmation marker. A provider following the instruction replies `LUMYNOID_SAMPLE_SKILL_OK`. The sample applies to new tasks in any conversation, not only the one where it was installed.

`SkillArtifact` rejects instruction bodies longer than 4,096 UTF-16 code units; the front matter is not part of this limit. An accepted body is kept verbatim. Catalog records whose saved SHA-256 does not match the document are excluded from new tasks.
If the catalog cannot be read due to a storage error, the task stops with a local error before any provider request. It does not proceed with only the records that happened to be readable.

At the start of each chat task, `ContextAssembler.capture` pins the project instruction followed by the approved skill bodies in skill-ID order. The runner reloads the catalog for a new task, but the same `ContextRequest` retains its snapshot across tool rounds, repair, provider failover, and approval resume.

Pinned messages count toward the context limit before historical turns are fitted. They are never shortened. If required context exceeds the available window, the task fails before sending a provider request.

## Epic 6: local CLI skills

On arm64 Android, open chat's **Settings → Install skill by name or link**. Enter a name, approve the displayed search query and destination, then pick a `.tgz` or `.tar.gz` source from the results. If a search backup is offered, it needs its own approval. A direct public HTTPS archive URL skips search and does not need an archive suffix. The selected URL is downloaded once, up to 2 MiB, without redirects, credentials, query strings, or fragments.

For a local `.tgz`, choose **Install local npm skill** instead. Both paths show one install card with the source, exact revision, digest, entrypoint, and reusable permissions. Approval uses the inspected bytes; it does not download the archive again or start a runtime call.

A package must contain `SKILL.md`, match its declared version, and declare a JavaScript entrypoint. Self-contained packages install offline without lifecycle scripts; registry dependencies and native addons are not supported. In `package.json`, a skill may propose an exact argument list under `lumynoid.offlineCommands`, for example `{"lumynoid":{"offlineCommands":[["status","--brief"]]}}`. If the install is approved, that exact command can run again on that revision without another card, without a selected file, and without network access. An older installation does not gain permission from a proposal on disk.

Optional: use **Select file for next skill run** before sending a chat message. The app snapshots up to 1 MiB for that message only. Calls outside an approved offline command still require their own card showing the revision, exact arguments, selected file, and network access, or are blocked. The isolated worker receives a read-only copy, not the file path or access to the project. Its output can enter the model context and action log.

Inside the skill, `lumynoid.readInput()` returns a `Buffer` or `null`. The app brokers `lumynoid.request({op: "get", url})` for HTTPS GET (reply has `status` and `bodyBase64`), and `wss-open`, `wss-send` (`text`), `wss-receive`, and `wss-close` for secure WebSocket text. Replies have `ok` or an error. The grant lasts for the displayed run only; direct sockets, redirects, private network routes, and account credentials are not available.

### Skill account access

For an app-registered skill revision, **Connect account** shows a separate card listing exact read operations and their fixed HTTPS destinations. Approving that card allows those reads across tasks for up to 15 minutes in the running app. To end access immediately, use **Revoke account access**. Replacing the skill or closing the app process also ends its session. A package cannot register a destination or request this grant itself.

Account reads return only a typed result or a general failure. Credentials and raw service responses are never shared with the skill, model, or action log. Account access cannot authorize uploads, writes, general internet access, or financial actions. Financial execution still requires a matching preview and separate approval.

Install the **Lumynoid Skill Test** APK on an arm64 handset, open it, and select **Run Test**. All three checks need internet but no ADB, account, or hosted fixture. To exercise real HTTPS installation, the diagnostic asks HTTPBingo to return the exact synthetic archive generated on the device; it sends only those example bytes as part of the URL. Select **Salin laporan** to copy the result and device information. Record the APK digest with the report and keep handset evidence separate from emulator results.

For the separate Android runtime instrumentation test, **Ekspor fixture npm** still exports the fixture. Host the exported bytes at a direct public HTTPS URL and pass that URL as the `skillArchiveUrl` instrumentation argument.
