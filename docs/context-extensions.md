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

Capture instructions from active skills when the task starts, alongside the existing project instruction snapshot in `ContextAssembler.capture`. Add them to `ContextContributor.Pinned` as ordered system messages (currently it holds one project message). Carry the snapshot with the same `ContextRequest` across tool rounds, repair, and approval resume rather than reloading instructions mid-task.

Include every pinned message in the size estimate before deciding which historical turns fit. Never route skill instructions through `Trimmable` or shorten them to fit. If pinned instructions and other required context exceed the window, fail before calling the provider.
