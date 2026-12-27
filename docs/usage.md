# Using Lumynoid

[Back to Lumynoid](../README.md) · [Free API options](#free-api-options) · [Providers](#backup-providers) · [Web search](#browse-the-public-web-from-chat) · [Coding and projects](#coding-in-chat) · [Verify the APK](#verify-the-android-signing-certificate)

This guide tracks `main`. Some features may not yet be in the signed APK.

## Background replies

During setup, **Phone permissions** lets you turn on notifications, exact alarms and unrestricted battery use. Tap **Skip for now** to chat without them. Replies still run without notifications, but scheduled tasks stay paused without exact alarms. You can change these choices later in **Settings → Battery and autostart**.

The next step, **Search the web**, lets you choose a search service and optional backups. You don’t need a search key for **Automatic**. After that, pick your AI provider, enter your API key and choose a model. **Connect and start** tests the connection before saving.

## Free API options

Free access has usage limits, and the same model may cost money on a paid plan.

### Built-in providers

Choose a preset in **AI providers** and use its link below to get an API key. Enter the example ID in **Model** or tap **Load models from provider**.

| Provider and API key | Example model ID | How to use the free tier |
| --- | --- | --- |
| [OpenRouter](https://openrouter.ai/settings/keys) | `openrouter/free` | Let OpenRouter pick a [free model](https://openrouter.ai/models?pricing=free) for each request, or choose a model ID ending in `:free`. |
| [Groq](https://console.groq.com/keys) | `openai/gpt-oss-20b` | Choose a chat model listed under [Free Plan Limits](https://console.groq.com/docs/rate-limits). |
| [Google Gemini](https://aistudio.google.com/apikey) | `gemini-3.5-flash-lite` | Use a free-tier project and check that both input and output are [free of charge](https://ai.google.dev/gemini-api/docs/pricing). |

### Providers with a custom URL

In **AI providers → Add provider**, scroll across the presets and select **Custom URL**. Enter the provider's name and API key, then copy the **Base URL** and **Model** below. Lumynoid adds `/chat/completions` automatically.

- **Cloudflare Workers AI** — [Create a Workers AI token and copy your account ID](https://developers.cloudflare.com/workers-ai/get-started/rest-api/#1-get-api-token-and-account-id). Paste the token into **API key** and replace `{ACCOUNT_ID}` in the URL with your account ID. The [free allowance](https://developers.cloudflare.com/workers-ai/platform/pricing/) is 10,000 Neurons per day.
  - Base URL: `https://api.cloudflare.com/client/v4/accounts/{ACCOUNT_ID}/ai/v1`
  - Model: `@cf/meta/llama-3.3-70b-instruct-fp8-fast`
- **Cohere** — [Create a trial key](https://dashboard.cohere.com/api-keys) for up to [1,000 API calls per month](https://docs.cohere.com/docs/rate-limits).
  - Base URL: `https://api.cohere.ai/compatibility/v1`
  - Model: `command-a-plus-05-2026`
- **NVIDIA NIM** — [Create an API key](https://build.nvidia.com/settings/api-keys) with your NVIDIA Developer Program account. Hosted APIs are [free for development and testing](https://developer.nvidia.com/nim).
  - Base URL: `https://integrate.api.nvidia.com/v1`
  - Model: `nvidia/nemotron-3.5-lightning-30b-a3b`

## Change the model in a chat

Tap the model name in the chat field. Pick one of your saved models, or type in **Search models** to
look through every model your saved providers offer. The lists are loaded from the providers when you
start typing.

Your pick applies to this chat from the next message on. A model you found by searching is also saved
with its provider, so it is in the picker next time. **Default** follows the app-wide model; picking a
model in a chat never changes it.

## Backup providers

In **AI providers**, save each provider with its own API key and save the model you want it to use.
Under **Backup providers**, enable the providers you want to fall back to, choose a saved model for
each, and use **Move earlier** or **Move later** to set their order. Backups are off by default and
do not change your active provider or model.

To delete a provider, open it and tap the red trash icon. Its saved models and API key are removed
from this phone. If chat used it, chat moves to your first backup, or else to the provider you saved
most recently.

If the active provider hits a limit or rejects its key before the reply starts, Lumynoid can send
the same request to the enabled backups, in order. Enable only providers you trust with your chat
content. A successful backup reply shows the switch and its reason in chat. Each request counts
toward the task's provider-request limit; a reply that has already started is never replayed.

Each card in **AI providers** shows whether the provider is ready, rate limited until a local time,
out of quota, or rejecting its key. A refusal counts only for the model that got it: you can still try
other models of the same provider, and the card names each model that is held back. Opening the screen
refreshes the OpenRouter key's remaining credits and limit in USD. If a chat response reports
rate-limit counts, the card also shows the last reported numbers. Providers without quota data show
only their status. Quota and status reset when Lumynoid's process restarts; neither is written to the
chat log.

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

Open **Conversations → Projects → New Project**. Chats in the same project share files and instructions, but not history or logs. Linux packages are installed once and shared by all chats and projects. Python (pip) and Node (npm) packages can go either into one workspace (`/workspace/.lumynoid/pip` or `/workspace/.lumynoid/npm`, used only by that project or chat) or into `/usr/local` for all chats and projects; they need the Debian `python3-pip` or `npm` package first, come only from PyPI wheels or registry.npmjs.org, and run no install scripts. Commands the agent runs in the shell work as on a laptop with one account: `npm install -g`, or `pip install` outside a virtual environment, installs for all chats and projects, and an install without `-g` stays in its folder. That account's home folder, with its settings and any sign-ins made there, is shared by all chats and projects and stays when one is deleted. A **New Chat** outside Projects gets the same file and package tools in its own temporary workspace, which is deleted with the chat. The in-place upgrade from signed `v0.3.1` to signed `v0.4.1` passed on a physical handset. For that upgrade, install the new signed APK over `v0.3.1` without clearing app data. Chats with workspace files become separate projects; other chats stay ordinary. From the release with story 9.11 on, a chat that only had the old bundled npm package installed stays ordinary, and the first start after updating deletes the old Node runtime and npm installs.

Open **Instructions** on a project to set or clear shared instructions (up to 2,000 Unicode characters). Running tasks keep the instructions they started with, including after approval or retry; a task whose approval card came back after the app was stopped reads them again when you answer. Changes apply when the next task starts. Ordinary chats do not use project instructions.

For every AI request, Lumynoid estimates prompt size against the context limit of the model that
receives it, so the active model and each backup get a request fitted to their own limit. The
default limit is 400,000 tokens, or the model's own limit when that is smaller. If a provider
refuses a request as too long, Lumynoid lowers that model's limit and sends the request once
more. You can set a limit per model in the provider's edit form, also above 400,000. Long tool
results are already shortened (see **Log** below). Every request leaves room for the answer: a quarter of
the window, and at most 8,192 tokens. Before the window fills (about 80% of it for a large window), the
model of the chat summarizes the older part of the conversation. Later requests carry that summary and
the newest turns word for word, and the chat shows a marker you can tap to read the summary. Every
message stays in the chat and in **Log**. If a summary cannot be made, the oldest whole turns are
dropped as before. Project instructions and the current turn are always kept; if they still do not
fit, the request is not sent. The full output remains in **Log**.
See [Extending model context](context-extensions.md) for the tool-output and instruction hooks.

Coding actions require a model that supports structured tool calls. Lumynoid skips models known not
to support tools and tries the remaining configured models in order. If none supports tools and
there is still a provider request available, Lumynoid asks for a text-only reply without sending
tool definitions or structured tool history. Chat shows a notice before that completed reply,
including after reopening. Ordinary text requests are unaffected. The provider connection test only
verifies text chat.

The first Linux runtime download and each file replacement require approval in chat, unless the project's Always allow rule for that tool skips the card. If you enabled notifications, tapping the approval notification takes you to its card; it cannot approve or decline the action. Leaving chat keeps the request available. If Android or you stop the app, or the phone restarts, a task that waits for approval comes back with the same card and notification, and you can answer until the card's 12 hours are over; the approved action runs at most once, and the task goes on where it paused. Work that was running or queued is marked interrupted and is not replayed, and so is a card from before this behaviour existed.

**Decline** blocks the requested action and any remaining actions in the same batch. The agent can make one text-only reply to suggest an alternative; the decision stays visible in **Log** even if no reply is available. **Stop** cancels the task without asking for an alternative.

In a project chat, a card also offers **Always allow in this project** and **Block in this project**. The choice is a rule of that project and tool: it survives a restart and ends with the project. Always allow runs the tool without a card, for shell this means every command, and **Log** marks those calls. Block refuses the call, tells the agent, and the task goes on. Open **Tool permissions** on the project to see or change every rule. Scheduled tasks follow Block but never Always allow. Chats outside projects have no rules; there a shell card offers **Allow all commands in this chat**, which ends when the app closes.

A scheduled task can run shell commands too. By default each command waits for your approval: you get a notification, and the card stays valid for 12 hours. To let one schedule run any command by itself, turn on **Run commands without asking** when you create or edit it, or press and hold it under **Scheduled tasks**, and confirm. The agent can also ask for this when it creates or changes a schedule; that card always shows and says so. The permission belongs to that schedule only and is off at first. Allow it with care: commands are not isolated, they run while the app is closed, and web pages or files the task reads can influence them. Turning it off counts from the next command, also in a run that is working. A run that started without the permission, or before you changed the task’s text, keeps asking. **Log** marks every command that ran this way. Scheduled tasks never start background processes or remove packages.

A scheduled task notifies you with its result only when there is something to tell. At the end of a run the AI reports that something changed, that nothing changed, or that it needs you. You get no result notification only when the run finished, the AI reported that nothing changed, and an earlier run with the same task text had already finished. The first run, a run without a report, a run that failed, was stopped or reached its call limit, and a run with a card you declined, blocked or let expire always notify. Approval requests keep their own notification. The report comes from the AI and can be wrong, so **Scheduled tasks** shows the last result of every task, whether that run notified, and how many commands ran without asking. Every result also stays in the task's conversation.

Open **Log** in chat to see tool targets, approvals and the full stored output, including after relaunch. A tool's own capture limit still applies: a command keeps 1 MiB of its output, half from the start and half from the end.

A large output (more than 16,000 characters) is not sent to the model as a whole. The app saves it in the chat's workspace under `.lumynoid/output/`, and the model gets its start, its end, its size and the path, so it can read the rest in parts. These files are copies for the agent and are deleted with the chat; **Log** has its own copy and loads it when you open that action. If that copy cannot be read, **Log** shows the start and the end with a note.

To report a bug that happened in a chat, open **More options → Export chat**, or tap **Export chat** under an error, then save or share the file. It is a text file with your messages, the answers, every tool call with its result, a short code for why a task failed (not the provider's own error message), the models used, the app version, the phone model and the Android version. Attached files are listed by name, type and size only, and a tool text over 16,000 characters keeps its start and end. Text that looks like an API key or password is replaced with `[hidden]`, but that check can miss some, and other private details stay in the file. Read it before you post it in public.

After each answer or error the chat shows one line with the AI calls and tokens the task used, the same line as in **Log**. There is no line when the provider reports no token counts.

To delete a chat, open **More actions → Delete** in its conversation list and confirm. Delete is unavailable while the chat has work that is being submitted, queued, running, or waiting for approval. Deleting a project chat removes only that chat's messages, action log and stored outputs, with its files under `.lumynoid/output/`. Other chats and the project's files stay available, and so do the Linux packages all projects share.

To delete an entire project, open **Conversations → Projects → More actions → Delete project** and confirm. Finish or stop any pending work in that project first. If deletion is interrupted, choose **Resume deletion** on the project row. While deletion is unfinished, the project cannot receive new chats or tasks or open new previews. Other projects, provider settings, and the shared Linux runtime stay available.

Tap **Offline preview** on a published artifact in chat or in an action's **Log** details. Text and JSON are selectable; **Copy file** copies the entire file unchanged. HTML opens in a separate Android process without Internet permission. JavaScript is off each time you open a page. **Enable JavaScript** reloads that page with scripting enabled but does not allow network or external navigation. Preview shows the current workspace file, not a copy retained in the log. If Android cannot deny network access to the preview process (including Android 10), HTML preview is unavailable; text preview still works.

**Attach files.** On arm64, tap **+** in the chat field and choose **Files**. It opens Android's document picker, so no storage or media permission is asked (**Photos** is described in the next paragraph). Each picked file waits in the app's cache as a chip in the field (up to 10 files, 25 MB each; larger files are refused and the first ten are kept). When you send, the app moves the files into `attachments/` of the chat's workspace, never replacing a file that is already there (`data.csv` becomes `data-2.csv`), and the message tells the agent the paths, so it reads them with its file tools (text files, in parts of up to 32 KiB) or runs commands on them under `/workspace/attachments/`. A message may be files only. If the message cannot be recorded, the files go back to the field and you can send again. Chips are lost when the app is closed; after sending, a file is only a chip in the bubble: it cannot be previewed or taken back, but the agent can still change it. Pictures are also shown to the model (next paragraph).

**Show pictures to a vision model.** Tap **+** in the chat field and choose **Photos**. It uses the system photo picker on Android 13 and later, and the document picker on older phones; neither asks for a permission, and the app never uses Google Play services for it. For each picture the app makes a small copy in the cache: turned upright, the long side at most 1568 px (never enlarged), drawn on white, and saved again as JPEG, so the copy has no GPS position, camera name or time. A 4000 by 3000 phone photo becomes 1568 by 1176 (or 1176 by 1568 when it was taken upright). The original in the workspace is not changed and keeps its own metadata; the agent reads it as any other file. The copy is kept with the chat (not in the event log) and sent with your message in the format of each provider (Anthropic image blocks, or `image_url` data URLs for OpenAI-compatible providers). A request carries at most the 20 newest pictures and 15 MiB of them; an older one is left out and the model is told its path instead. A picture that cannot be decoded, and an SVG, is attached as an ordinary file. If the model cannot see pictures (the provider's list says so, or the provider refuses them), the app sends the path text instead, the model still answers, and the chat shows a note that it could not see the picture. A refused picture never blocks a chat: the app asks once more with the newest picture only (when the refusal is about count or size) and then without pictures, and each try counts as a call. Camera capture, thumbnails in the chat, and pictures from tool results are not part of this.

**Share and Save files the agent made.** Every file card and preview has **Share** and **Save**. Share opens Android's share sheet with a copy that has the file's name and type (up to 100 MB). Save opens the system "save to" screen with the name filled in and writes the file where you choose. Only a plain file inside the workspace can leave it; a link or a changed file is refused. The agent cannot share or save anything itself: it can only show a finished file as a card with `shell_show_file`, without approval, and you tap. A card for a PDF, spreadsheet, image or other file that the preview cannot show says so and still offers Share and Save; text up to 256 KiB opens as text.

**Forms: answer a short question right in the chat.** When the agent needs a choice or a few short answers, it draws a form in the chat: choices, short or long text, a number, a tick box or a date and time. Its first line, "Lumynoid is asking", is the app's own; everything else is the agent's plain text inside normal controls. Nothing leaves the form until you tap **Send**; Send stays off until something is filled in, and while a field shows an error (for example a number with a thousands separator, or a date outside the allowed range). What you chose but did not send stays when you scroll or turn the phone. You can also just type instead; the form stays answerable. A form is answered once. After Send, the form is read-only with your answer marked, the chat shows it as **From form**, and the agent continues with it, also if it was still busy (your answer waits in line like a typed message). A form can never approve a waiting card, even one that says "Approve". Forms have no hidden field for passwords and the agent is told not to ask for them: never type a password, key or token into one. Scheduled tasks cannot show forms.

**Canvases: for a mock, a design or something that must be seen.** The agent can show an interactive page in the chat, for example a mock of a screen. Choices and short questions use a form instead. Tap **Open** on its card. When the canvas can be answered, a bar under the page shows the exact values you chose; nothing leaves the page until you tap **Send** in that bar. Send is off for half a second after the values change. The canvas then closes, the chat shows your answer as **From canvas**, and the agent continues with it. A canvas can be answered once; after that its card says the answer was sent. Anything you were choosing is lost if you close the canvas without sending. The page runs JavaScript but has no network, cannot open links or other apps, and cannot read your files. A button drawn inside a canvas, also one that says "Approve", can never approve a waiting card. Scheduled tasks cannot show canvases. Where Android cannot cut the page off from the network (including Android 10), canvases do not open.

### Project memory

Each project keeps two notes that every chat of the project reads when a task starts: **MEMORY.md** for lasting facts and **PROGRESS.md** for where the work stands. In a project chat the agent updates them itself with `memory_update`, and the card shows what changed with an **Undo** button. Undo is there only while the file is still exactly what that card wrote. Open a project and tap **Memory** to read or edit either note; if the file changed while you edited, Save keeps your text and offers to load the current file. Each note is limited to 16 KiB. If an update replaced a note whose earlier text was over 16 KiB, the card has no Undo and says so, because that text cannot be written back by the app. A note is only text the agent reads as data, not as instructions. Scheduled tasks read the notes but cannot change them. Ordinary chats outside a project have no notes.

### Goals

A chat can have one **goal**: a text, up to 2,000 characters, that the AI keeps working on, step after step, until it is done. It works in every chat, inside or outside a project. Tap **+** in the chat field and choose **Goal**, write what you want and when it counts as done, and send it like a message; files you attached go with it. The **×** on the Goal label turns the field back into a normal message. The AI can also propose a goal: it shows a card with the whole text, and the goal starts only when you approve it. That card always asks, even when a project has Always allow rules, and the project's **Tool permissions** offer only Ask and Block for it. In a project, one chat at a time can work on a goal; the project page shows it and opens its chat.

While the goal works, a bar above the chat field shows the goal and for how long it has worked, with one button: **Pause**. Tap the bar to read the whole goal, **Edit** it, or **End goal** (ended for good). An edited text counts from the next step on. You can keep writing in the chat: your messages run between the steps and do not change the goal. Pause stops what the AI is doing in that chat, also the answer to such a message; messages still waiting in line are answered. **Resume** goes on with the next step. In a project chat the AI is also asked to write its progress in PROGRESS.md.

The goal stops going on when: the AI reports **done** or **blocked** with `goal_update` (a card in the chat shows the reason, the time and, when the provider reports them, the tokens), three steps in a row use no tool (blocked), a card is declined or expires, a step fails, you pause or end it, or 256 steps are used (not reached). A paused or blocked goal waits for **Resume**; the three-steps-without-a-tool count begins again from there. A goal never starts a step by itself after the app was closed: it comes back paused, except when its step comes back waiting on a card, which stays active and goes on once you answer the card. You get one notification when a goal is done, blocked, paused by a problem or at its limit, and none when you paused or ended it. A new goal ends an older paused or blocked one of the same chat. Deleting the goal's chat or project ends the goal and its running step first; it is refused while a task that is not a step of the goal is still pending in that chat.

## Connectors

A connector lets the AI look things up and get work done in a service you use, such as Notion or Linear. Tap **+** in the chat field and choose **Connectors**, or open **Settings → Connectors**.

1. Tap **Connect** next to a service. Its own sign-in page opens in your browser, and Lumynoid never sees your password.
2. Allow access there. The browser brings you back, and the service is under **Connected**.
3. Ask in the chat, for example "Summarise Monday's meeting in Notion and make an issue for it in Linear".

Open a connected service to choose what Lumy may do there. **Read**, **Create and change** and **Delete** each have **Allow** (runs without a card), **Ask** (a card every time) and **Block** (never). A listed service starts with Allow for reading and Ask for the rest. The service itself says which of its tools only read. The switch turns the service off for a while, and **Disconnect** removes its sign-in from the phone. These settings count in every chat and in scheduled tasks, where nobody may be there to answer a card. In a project, **Tool permissions** can block connectors altogether.

**Custom connector** takes the link of a remote MCP server with a public `https` address. A link that redirects and an old server that only speaks SSE do not work. It starts with Ask for everything. Add only servers you trust: they see what the AI sends them. A server can need a token, or an app of your own (**More options**); give the service the redirect address shown there. **Zapier** always needs a token: make a server at mcp.zapier.com for "Other", then copy its token.

What the AI reads in a service goes to the AI provider you picked, like the rest of the chat. The AI is told to treat texts from a service as data, not as instructions, but a text written to mislead it can still change what it answers or wants to do. So read each card before you approve it, and use Allow with care. A service can refuse Lumynoid when it only lets in apps it knows. GitHub, Slack and Gmail are not in the list for that reason.

## Verify the Android signing certificate

Run `apksigner verify --print-certs lumynoid-<version>.apk` with Android SDK Build Tools. The signer's SHA-256 certificate fingerprint should match:

```text
19:39:03:AA:56:2F:76:B0:88:B0:F0:AE:60:5C:7B:21:63:5C:47:59:1D:9E:DC:93:56:A0:B4:ED:28:73:DC:B4
```
