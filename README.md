<img src="design/logo/api-bot/icon-light-512.png" alt="" width="88" height="88">

# Lumynoid

Lumynoid is an open-source AI agent for Android. Chat with a model, search the web, or work on files and run Linux tools on your phone. Bring your own API key for Anthropic or an OpenAI-compatible provider. The app sends model requests directly to your chosen endpoint. No Lumynoid account or server is involved.

**[Download APK · v0.6.0](https://github.com/Lumynoid/lumynoid/releases/download/v0.6.0/lumynoid-v0.6.0.apk)** · Android 10+ · arm64 · [Pre-release notes](https://github.com/Lumynoid/lumynoid/releases/tag/v0.6.0)

[Install](#install) · [Backup providers](#backup-providers) · [Web search](#browse-the-public-web-from-chat) · [Coding and projects](#coding-in-chat) · [Build](#build) · [Contributing](#contributing)

## Install

1. Download the signed APK from [GitHub Releases](https://github.com/Lumynoid/lumynoid/releases). You only need the `.apk` file, not the Debian archive.
2. Open the APK from Downloads. If Android prompts you, allow installation from that source, then tap **Install**.
3. Open **AI providers**, add your provider and API key, and select a model. For web search and coding, choose a model that supports tool calls.

To update, install the newer signed APK over the existing app. Lumynoid does not update automatically and is not distributed through Google Play or F-Droid.

The sections below describe `main`. Some features may not yet be in the signed APK.

New releases carry the signed `lumynoid-<version>.apk`, a versioned arm64 Debian (glibc) rootfs, source provenance, and a `SHA256SUMS` file. Release signing-key SHA-256 fingerprint:

```
19:39:03:AA:56:2F:76:B0:88:B0:F0:AE:60:5C:7B:21:63:5C:47:59:1D:9E:DC:93:56:A0:B4:ED:28:73:DC:B4
```

Verify an APK with `apksigner verify --print-certs` and the release's `SHA256SUMS`. Maintainers: see [docs/release.md](docs/release.md).

## Background replies

On Android 13+, Lumynoid asks for notification permission the first time you open chat with a provider configured. Allow it to see the in-progress reply notification. Replies still run if you decline; you can enable notifications later in Android's app settings.

## Backup providers

In **AI providers**, save each provider with its own API key and save the model you want it to use.
Under **Backup providers**, enable the providers you want to fall back to, choose a saved model for
each, and use **Move earlier** or **Move later** to set their order. Backups are off by default and
do not change your active provider or model.

If the active provider hits a limit or rejects its key before the reply starts, Lumynoid can send
the same request to the enabled backups, in order. Enable only providers you trust with your chat
content. A successful backup reply shows the switch and its reason in chat. Each request counts
toward the task's provider-request limit; a reply that has already started is never replayed.

Each card in **AI providers** shows whether the provider is ready, rate limited until a local time,
out of quota, or rejecting its key. Opening the screen refreshes the OpenRouter key's remaining
credits and limit in USD. If a chat response reports rate-limit counts, the card also shows the
last reported numbers. Providers without quota data show only their status. Quota and status reset
when Lumynoid's process restarts; neither is written to the chat log.

## Browse the public web from chat

Web browsing is available in ordinary and project chats. It searches without a separate API key
and reads public HTML directly on the device. You still need to configure your chat model.

In **Web Search** settings, **Automatic (no API key)** rotates the starting service across Exa,
Parallel, Firecrawl, and Keenable. If an attempt fails, the remaining services are offered one at
a time. Choose a fixed service to skip rotation. Tavily and DuckDuckGo HTML are available as fixed
choices. Anonymous services have usage limits.

The search card shows the exact query and destination before sending it. Only exact URLs supplied
in the current message or returned by a search in the same task can be read without another card.
Lumynoid checks every redirect before sending a request. If the next URL is outside that scope,
the read stops and a separate call needs approval for that exact destination. Approval does not
carry over to other calls or tasks. Source links show the full URL before opening externally.

For backup search, open **Web Search** from chat settings. Enable SearXNG and enter its public HTTPS
`/search` endpoint (for example, `https://search.example.org/search`); the instance must allow JSON
search. Enable Brave and enter a Brave Search API key to use its fixed API endpoint. Save your
settings. The app stores the key encrypted and never shows it again. Leave the key field blank when
saving to keep the existing key, or enter a new one to replace it.

After the selected route, Lumynoid offers enabled backups in order: SearXNG, then Brave. Each
attempt has its own approval card with the same query and its exact endpoint. The query goes
nowhere else unless you approve that card. In a project that always allows web search, these
attempts run without a card. A valid empty search does not trigger a backup.
Denying or letting a card expire stops the route; so does changing its approved destination
before it runs. **Log** shows each attempt and its outcome. If all available attempts fail,
chat shows **Open Web Search settings** instead of a model-generated answer.

Search shows up to four results, with titles capped at 120 characters and snippets at 240. URLs
longer than 1,024 characters are omitted, never shortened. Only shown result URLs grant read access.

Each page read allows up to six requests (including redirects) and 30 seconds total. Lumynoid
extracts the title and readable text locally without running scripts or loading images or other
page assets. Unsupported responses and HTML larger than 2 MiB after decompression produce an
error rather than a partial result. For long pages, the model receives a marked excerpt with the
source URL. **Log** keeps the full captured page text and URL, including after relaunch.

**Owner check on Android:** Install the debug APK, leave Android on its default DNS, and select a
chat model that supports tools. In **Web Search**, leave **Automatic (no API key)** selected and
disable SearXNG and Brave. Ask Lumynoid to find a current public fact, read one result, and cite it
as a clickable link. Verify each card's query and destination before approving. Check that the read
uses a returned URL, then tap the cited link, compare the full URL, and choose **Open**.
Record the installed version name and code, Android version, query, provider, source URL, and
outcome. If an attempt fails, record **Log → Output**; it shows a network error category or HTTP
status when known. An offline fixture does not replace this live check.

## Coding in chat

On arm64, coding chat can create, read and replace workspace files, install Debian arm64 Linux packages after approval, and run their programs on workspace files. The app bundles no packages or language runtime for coding work: install what the task needs, such as `nodejs` or `python3`, from chat. Activity cards show each operation and its result.

Open **Conversations → Projects → New Project**. Chats in the same project share files and instructions, but not history or logs. Linux packages are installed once and shared by all chats and projects. Python (pip) and Node (npm) packages can go either into one workspace (`/workspace/.lumynoid/pip` or `/workspace/.lumynoid/npm`, used only by that project or chat) or into `/usr/local` for all chats and projects; they need the Debian `python3-pip` or `npm` package first, come only from PyPI wheels or registry.npmjs.org, and run no install scripts. A **New Chat** outside Projects gets the same file and package tools in its own temporary workspace, which is deleted with the chat. The in-place upgrade from signed `v0.3.1` to signed `v0.4.1` passed on a physical handset. For that upgrade, install the new signed APK over `v0.3.1` without clearing app data. Chats with workspace files become separate projects; other chats stay ordinary. From the release with story 9.11 on, a chat that only had the old bundled npm package installed stays ordinary, and the first start after updating deletes the old Node runtime and npm installs.

Open **Instructions** on a project to set or clear shared instructions (up to 2,000 Unicode characters). Running tasks keep the instructions they started with, including after approval or retry; a task whose approval card came back after the app was stopped reads them again when you answer. Changes apply when the next task starts. Ordinary chats do not use project instructions.

For every AI request, Lumynoid estimates prompt size against the context limit of the model that
receives it, so the active model and each backup get a request fitted to their own limit. The
default limit is 400,000 tokens, or the model's own limit when that is smaller. If a provider
refuses a request as too long, Lumynoid lowers that model's limit and sends the request once
more. You can set a limit per model in the provider's edit form, also above 400,000. It shortens long
tool results that opt in, such as file reads, then drops the oldest whole turns if needed. It keeps
project instructions and the current turn and leaves 20% of the window free. If the required inputs
still do not fit, the request is not sent. The full output remains in **Log**.
See [Extending model context](docs/context-extensions.md) for the tool-output and instruction hooks.

Coding actions require a model that supports structured tool calls. Lumynoid skips models known not
to support tools and tries the remaining configured models in order. If none supports tools and
there is still a provider request available, Lumynoid asks for a text-only reply without sending
tool definitions or structured tool history. Chat shows a notice before that completed reply,
including after reopening. Ordinary text requests are unaffected. The provider connection test only
verifies text chat.

The first Linux runtime download and each file replacement require approval in chat, unless the project's Always allow rule for that tool skips the card. If you enabled notifications, tapping the approval notification takes you to its card; it cannot approve or decline the action. Leaving chat keeps the request available. If Android or you stop the app, or the phone restarts, a task that waits for approval comes back with the same card and notification, and you can answer until the card's 12 hours are over; the approved action runs at most once, and the task goes on where it paused. Work that was running or queued is marked interrupted and is not replayed, and so is a card from before this behaviour existed.

**Decline** blocks the requested action and any remaining actions in the same batch. The agent can make one text-only reply to suggest an alternative; the decision stays visible in **Log** even if no reply is available. **Stop** cancels the task without asking for an alternative.

In a project chat, a card also offers **Always allow in this project** and **Block in this project**. The choice is a rule of that project and tool: it survives a restart and ends with the project. Always allow runs the tool without a card, for shell this means every command, and **Log** marks those calls. Block refuses the call, tells the agent, and the task goes on. Open **Tool permissions** on the project to see or change every rule. Scheduled tasks follow Block but never Always allow. Chats outside projects have no rules; there a shell card offers **Allow all commands in this chat**, which ends when the app closes.

Open **Log** in chat to see tool targets, approvals and the full stored output, including after relaunch. A tool's own capture limit still applies.

To delete a chat, open **More actions → Delete** in its conversation list and confirm. Delete is unavailable while the chat has work that is being submitted, queued, running, or waiting for approval. Deleting a project chat removes only that chat's messages, action log and stored outputs. Other chats and the project's files stay available, and so do the Linux packages all projects share.

To delete an entire project, open **Conversations → Projects → More actions → Delete project** and confirm. Finish or stop any pending work in that project first. If deletion is interrupted, choose **Resume deletion** on the project row. While deletion is unfinished, the project cannot receive new chats or tasks or open new previews. Other projects, provider settings, and the shared Linux runtime stay available.

Tap **Offline preview** on a published artifact in chat or in an action's **Log** details. Text and JSON are selectable; **Copy file** copies the entire file unchanged. HTML opens in a separate Android process without Internet permission. JavaScript is off each time you open a page. **Enable JavaScript** reloads that page with scripting enabled but does not allow network or external navigation. Preview shows the current workspace file, not a copy retained in the log. If Android cannot deny network access to the preview process (including Android 10), HTML preview is unavailable; text preview still works.

**Attach files.** On arm64, the chat field has a paperclip. It opens a menu; **Files** opens Android's document picker, so no storage or media permission is asked (**Photos** is described in the next paragraph). Each picked file waits in the app's cache as a chip in the field (up to 10 files, 25 MB each; larger files are refused and the first ten are kept). When you send, the app moves the files into `attachments/` of the chat's workspace, never replacing a file that is already there (`data.csv` becomes `data-2.csv`), and the message tells the agent the paths, so it reads them with its file tools (text files up to 256 KiB) or runs commands on them under `/workspace/attachments/`. A message may be files only. If the message cannot be recorded, the files go back to the field and you can send again. Chips are lost when the app is closed; after sending, a file is only a chip in the bubble: it cannot be previewed or taken back, but the agent can still change it. Pictures are also shown to the model (next paragraph).

**Show pictures to a vision model.** The paperclip opens a menu with **Photos** and **Files**. Photos uses the system photo picker on Android 13 and later, and the document picker on older phones; neither asks for a permission, and the app never uses Google Play services for it. For each picture the app makes a small copy in the cache: turned upright, the long side at most 1568 px (never enlarged), drawn on white, and saved again as JPEG, so the copy has no GPS position, camera name or time. A 4000 by 3000 phone photo becomes 1568 by 1176 (or 1176 by 1568 when it was taken upright). The original in the workspace is not changed and keeps its own metadata; the agent reads it as any other file. The copy is kept with the chat (not in the event log) and sent with your message in the format of each provider (Anthropic image blocks, or `image_url` data URLs for OpenAI-compatible providers). A request carries at most the 20 newest pictures and 15 MiB of them; an older one is left out and the model is told its path instead. A picture that cannot be decoded, and an SVG, is attached as an ordinary file. If the model cannot see pictures (the provider's list says so, or the provider refuses them), the app sends the path text instead, the model still answers, and the chat shows a note that it could not see the picture. A refused picture never blocks a chat: the app asks once more with the newest picture only (when the refusal is about count or size) and then without pictures, and each try counts as a call. Camera capture, thumbnails in the chat, and pictures from tool results are not part of this.

**Share and Save files the agent made.** Every file card and preview has **Share** and **Save**. Share opens Android's share sheet with a copy that has the file's name and type (up to 100 MB). Save opens the system "save to" screen with the name filled in and writes the file where you choose. Only a plain file inside the workspace can leave it; a link or a changed file is refused. The agent cannot share or save anything itself: it can only show a finished file as a card with `shell_show_file`, without approval, and you tap. A card for a PDF, spreadsheet, image or other file that the preview cannot show says so and still offers Share and Save; text up to 256 KiB opens as text.

## Build

Build with JDK 17, Android SDK platform 37, Build Tools 37.0.0, and NDK 28.2.13676358. The native build also uses GNU Make, Python 3, curl, unzip, and patch. On an arm64 Linux host it uses a native Clang and LLD with the pinned NDK sysroot.
For a macOS app build, install GNU Make as `gmake`.

```
./gradlew :app:assembleDebug          # debug APK, package dev.lusalhi.lumynoid.debug
./gradlew :core:test :llm:test :scheduler:test :data:testDebugUnitTest :app:testDebugUnitTest :userland:testDebugUnitTest
./gradlew :app:assembleRelease        # unsigned arm64-v8a APK unless the release key env vars are set
```

The arm64 instrumentation suite exercises the runtime installer, the workspace listing, TaskRunner process cleanup, workspace file operations and deletion, and overwrite approval. It runs on the Debian rootfs, which the APK never bundles: stage it first with `./gradlew :userland:stageGlibcFixture` (it lands in `userland/build/userland/glibc-test-assets` and is packaged by `assembleDebugAndroidTest`).
`stageGlibcFixture` builds the rootfs with `tools/userland/build-debian-rootfs.sh`, which needs `mmdebstrap`, passwordless sudo, curl and, off arm64, `qemu-user-static`.

`shell_runtime_probe` (`list_workspace`) runs on that Debian rootfs with the project workspace at `/workspace`. `shell_runtime_setup` downloads the release's Debian rootfs after one approval. The app bundles no Node, npm, built-in script or skill runtime (AD-14, AD-28). At the next start, an update deletes what older versions left: the earlier musl rootfs (`files/userland`), the pinned Node download (`files/userland-node`), the per-project npm installs (`files/coding-installs`) and the isolated skill runtime's files (`files/skill-runtime`, `cache/skill-*.snapshot`). Workspaces and installed skills stay.

Run the same instrumentation APK on a connected arm64 device. Use an API 37 handset for the device check and the arm64 emulator for the separate emulator check.

```sh
./gradlew :userland:assembleDebugAndroidTest
adb install -t -r userland/build/outputs/apk/androidTest/debug/userland-debug-androidTest.apk
adb shell am instrument -w dev.lusalhi.lumynoid.userland.test/androidx.test.runner.AndroidJUnitRunner
```

For a phone-only check, build `./gradlew :userland-check:assembleDebug`. Install `tools/userland-check/build/outputs/apk/debug/userland-check-debug.apk`, open **Lumynoid Test**, and tap **Jalankan tes 9.1 (glibc)** for the six Debian runtime and package checks, or **Jalankan semua tes** for every check it holds, including the runtime and coding checks, pip and npm packages and the npm one-worker checks. The Debian and package checks need internet. Each result shows the check's findings beside it. Run the instrumentation suite above for workspace deletion. **Hapus fixture lama** opens Android's uninstall confirmation for the instrumentation APK, not for the main Lumynoid app.

### Projects: one-tap handset checks

Build `./gradlew :app:assembleProjectsCheck` and install
`app/build/outputs/apk/projectsCheck/app-projectsCheck.apk` on an arm64 phone.
Open **Lumynoid Projects Test**, then tap **Jalankan semua tes**. The APK ships its fixture data and
runtime, needs no provider credentials, and runs under a separate package without changing Lumynoid's data.
The APK runs six fixture scenarios (8.1–8.6); 8.7 and the fixture portion of 8.8 summarize those results.
The official signed upgrade is still a separate check in the
[Projects handset acceptance runbook](docs/release.md#projects-handset-acceptance-story-88).

## Checks that gate every change

CI runs on every pull request and on pushes to `main`, and these gates fail the build:

| Gate | What it enforces | Run it locally |
| --- | --- | --- |
| `:core` stays pure | `:core` has no Android, Ktor or Room dependency (AD-1) | see `.github/workflows/ci.yml` |
| Dependency policy | The release runtime classpath, transitive dependencies included, has no `com.google.android.gms`, `com.google.firebase`, `com.google.mlkit` or `com.google.android.play`, and every dependency declares an OSI-approved licence. Exceptions go in `config/license-allowlist.txt` with a reason (AD-17) | `./gradlew :app:checkDependencyPolicy` |
| Schema versions | A pull request may not edit an exported Room schema, reuse a version already on the base branch, or claim a version another open pull request claims (AD-19) | `python3 .github/scripts/check_schema_claims.py --base origin/main` |
| Release tags | A `v*` tag must be on `main`, equal `versionName`, raise `versionCode` over every earlier tag and keep Room schemas on main's migration line; the signed APK must match the committed certificate fingerprint (AD-25) | `python3 .github/scripts/check_release.py --self-test` |
| Persisted names | Every persisted subtype and enum entry has an explicit snake_case `@SerialName` (AD-19) | `./gradlew :core:test` |

## Contributing

- Branch from the latest `main`, one short-lived branch per story, and open a pull request to `main`. CI must pass before merging.
- Rebase on `main` often and right before merging. Parallel epics touch the same core files (`TaskRunner.kt`, `Ports.kt`, `TaskEvent.kt`, `LumynoidApp.kt`), so small pull requests keep conflicts small.
- Room migrations: the first pull request to merge takes the next database version; the other rebases and renumbers its migration. The schema-version gate rejects a pull request that claims a version already on `main` or claimed by another open pull request.
- Merging to `main` does not release anything. Signed APKs are built only from `v*` tags on `main` by the maintainer (see [docs/release.md](docs/release.md)).

## License

Copyright 2026 lusalhi. Licensed under the [Apache License, Version 2.0](LICENSE).
