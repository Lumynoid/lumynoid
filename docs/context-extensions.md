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

## Epic 6: local skill packages

Open **Settings → Skills → Install skill** and pick a local `.tgz` or `.tar.gz` npm package. The app opens a new chat titled after the file with one install card showing the skill, its version and SKILL.md digest, the source, the file name, the npm package name and the archive digest. Approve or decline it there. Approval uses the inspected bytes; nothing is downloaded or run.

A package must contain `package/SKILL.md` and `package/package.json`, with a valid npm name and a `version` equal to the SKILL.md `metadata.version`. npm is only the packaging format: `bin`, `main`, dependencies and scripts are not read, and nothing runs at install. The installed skill adds its instructions to new tasks; the app has no skill runtime and no `skill_run` tool (decision of 2026-12-09). Skill scripts will run through PRoot from Story 6.13.

Skills installed by an older version keep their instructions and archive. Their approved offline commands are dropped, and chats that hold old skill run, account or financial cards still show them.
