<h1 align="center">
  <picture>
    <source media="(prefers-color-scheme: dark)" srcset="design/logo/api-bot/lockup-dark.svg">
    <img src="design/logo/api-bot/lockup-light.svg" width="340" alt="Lumynoid">
  </picture>
</h1>

<p align="center"><strong>Your AI agent. In your pocket.</strong></p>

<p align="center">
  <a href="https://lumynoid.github.io/video/lumynoid-launch.mp4"><img src="design/readme/demo.gif" width="100%" alt="Lumynoid on an Android phone: asked to install ffmpeg, it asks for approval, installs it from the Debian packages, and shows the ffmpeg version"></a>
</p>

<p align="center">
  <a href="https://github.com/Lumynoid/lumynoid/releases/tag/v0.7.0"><img alt="Pre-release v0.7.0" src="https://img.shields.io/badge/pre--release-v0.7.0-ff5c9a"></a>
  <img alt="Android 10 and newer" src="https://img.shields.io/badge/Android-10%2B-3ddc84">
  <a href="LICENSE"><img alt="Apache License 2.0" src="https://img.shields.io/badge/license-Apache_2.0-555555"></a>
  <a href="https://github.com/Lumynoid/lumynoid/actions/workflows/ci.yml"><img alt="CI status" src="https://github.com/Lumynoid/lumynoid/actions/workflows/ci.yml/badge.svg?branch=main"></a>
</p>

<p align="center">
  Build a web page, check a source, or schedule a daily report from an Android chat.<br>
  Bring your own API key. No Lumynoid account required.
</p>

<p align="center">
  <a href="https://github.com/Lumynoid/lumynoid/releases/download/v0.7.0/lumynoid-v0.7.0.apk"><img alt="Download APK for arm64 · v0.7.0" src="https://img.shields.io/badge/Download_APK-arm64_%C2%B7_v0.7.0-ff5c9a?style=for-the-badge&amp;logo=android&amp;logoColor=white"></a><br>
  <a href="#quick-start">Quick start</a> · <a href="#roadmap">Roadmap</a> · <a href="https://github.com/Lumynoid/lumynoid/releases">All releases</a> · <a href="docs/development.md">Build from source</a>
</p>

> [!WARNING]
> **Review each shell command before approving it.** A workspace is not a security sandbox. Commands can read or change files in other Lumynoid projects and send private app data over the internet.
>
> Keep passwords and sensitive files out of chat. Web pages, files, and skills can influence which commands the AI suggests. Leave shell permissions on **Ask** rather than **Always allow** when working with untrusted content.

<p align="center">
  <a href="https://lumynoid.github.io/video/lumynoid-launch.mp4"><img src="design/landing/video/readme-thumb.webp" width="80%" alt="Play the Lumynoid launch video"></a><br>
  <a href="https://lumynoid.github.io/video/lumynoid-launch.mp4">▶ Watch the launch video (60 seconds)</a>
</p>

<p align="center">
  <img src="design/landing/art/screens/code.webp" width="23%" alt="Lumy creates moon.html in chat">
  <img src="design/landing/art/screens/offline.webp" width="23%" alt="Moon Dial running in the offline preview">
  <img src="design/landing/art/screens/browse.webp" width="23%" alt="An answer about lunar rotation citing NASA Science">
  <img src="design/landing/art/screens/schedule.webp" width="23%" alt="Approval request for a daily sky report in Jakarta">
</p>

## What you can do

- **Work with files.** Create and edit files in chat, preview HTML offline, and share a workspace across chats in a project.
- **Run Linux tools on your phone.** Install Debian packages such as Python or Node.js when a task needs them. Review the command before it runs.
- **Research with sources.** Search the public web, inspect the destination before approving a request, and follow citations from the answer.
- **Schedule recurring tasks.** Ask for a daily report and review the schedule before enabling it.
- **Choose your model.** Connect Anthropic or an OpenAI-compatible endpoint. Configure optional backup providers for rate limits or rejected keys.

## Quick start

1. **Install the [signed APK](https://github.com/Lumynoid/lumynoid/releases/download/v0.7.0/lumynoid-v0.7.0.apk)** on an arm64 device running Android 10 or newer. Open it from Downloads and allow installation from that source if prompted. You don't need to download the Debian archive yourself.
2. **Connect a model.** Open **AI providers**, select a provider, enter your API key, and choose a model. For web search and coding, choose one that supports tool calls. [See free API options](#free-api-options).
3. **Start a chat.** Try the prompt below. Review the proposed file operation, then tap **Offline preview** on the resulting file.

> Create a single HTML file called `moon.html` that shows the phases of the Moon. Use inline CSS and SVG so it works offline.

**Where your data goes:** Lumynoid sends model requests directly to the provider you choose, without a Lumynoid server. Enabled backup providers can receive the same request. Web searches send the query to a search service. Review [provider settings and tool permissions](docs/usage.md) before enabling automatic approvals.

### Free API options

Free access has usage limits, and the same model may cost money on a paid plan.

#### Built-in providers

Choose a preset in **AI providers** and use its link below to get an API key. Enter the example ID in **Model** or tap **Load models from provider**.

| Provider and API key | Example model ID | How to use the free tier |
| --- | --- | --- |
| [OpenRouter](https://openrouter.ai/settings/keys) | `openrouter/free` | Let OpenRouter pick a [free model](https://openrouter.ai/models?pricing=free) for each request, or choose a model ID ending in `:free`. |
| [Groq](https://console.groq.com/keys) | `openai/gpt-oss-20b` | Choose a chat model listed under [Free Plan Limits](https://console.groq.com/docs/rate-limits). |
| [Google Gemini](https://aistudio.google.com/apikey) | `gemini-3.5-flash-lite` | Use a free-tier project and check that both input and output are [free of charge](https://ai.google.dev/gemini-api/docs/pricing). |

#### Providers with a custom URL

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

## Updates and verification

Install a newer signed APK over the current app to update. Lumynoid does not update automatically. Compare the APK's SHA-256 checksum with the entry in [SHA256SUMS](https://github.com/Lumynoid/lumynoid/releases/download/v0.7.0/SHA256SUMS) for the same release.

<details>
<summary>Verify the Android signing certificate</summary>

Run `apksigner verify --print-certs lumynoid-v0.7.0.apk` with Android SDK Build Tools. The signer's SHA-256 certificate fingerprint should match:

```text
19:39:03:AA:56:2F:76:B0:88:B0:F0:AE:60:5C:7B:21:63:5C:47:59:1D:9E:DC:93:56:A0:B4:ED:28:73:DC:B4
```

</details>

## Documentation

The guides track `main`. For features in a specific APK, see its [release notes](https://github.com/Lumynoid/lumynoid/releases/tag/v0.7.0).

- [Using Lumynoid](docs/usage.md) — providers, web search, projects, approvals, and attachments
- [Development and contributing](docs/development.md) — local builds, Android tests, and pull requests
- [Extending model context](docs/context-extensions.md) — instructions and tool output
- [Release guide](docs/release.md) — signing, verification, and publishing

## Roadmap

Lumynoid is in pre-release. This list shows what each release added and what comes next. See [all releases](https://github.com/Lumynoid/lumynoid/releases) for details.

### Released

- [x] Chat with your own API key, with answers that finish in the background (v0.1)
- [x] Coding in chat, with approval cards, an action log, and offline preview (v0.3)
- [x] Projects, where several chats share one workspace (v0.4)
- [x] Scheduled tasks, web search with sources, and backup providers for rate limits (v0.5)
- [x] Linux packages and third-party skills (v0.5, reworked in v0.6)
- [x] Any shell command, background servers with a live preview, and the new design (v0.6)
- [x] Project memory and goals, attachments, choices in chat, and permission rules per tool (v0.7)

### Planned

No order or dates yet.

- [ ] Voice input: speak a message instead of typing it
- [ ] Connectors for the phone's calendar and contacts, and for accounts such as email
- [ ] Multiple agents: a lead agent splits a big task and hands parts to helper agents
- [ ] Faster package installs with a shared download cache
- [ ] Renaming projects

### Toward v1.0

Version 1.0 will be the first stable release. It has no date yet. Before it ships:

- [ ] A first-time user installs the APK, connects their own key, and finishes a chat, a coding task, a web answer, and a scheduled task without docs or a terminal.
- [ ] One signed APK passes every feature check on a real phone, including an update from an earlier version.

### After v1.0

Not scheduled yet:

- Message Lumynoid from Telegram and other chat apps, even while the app is closed
- Sign in with ChatGPT instead of an API key, if that works for an Android app
- Browse for you in a built-in browser: open pages, click, and fill in forms, with your approval
- Control other apps on the phone, with your approval
- Connect a model that runs on your phone, so simple chats work without internet
- Releases on Google Play and F-Droid, if store policies allow it

### Not planned

- An iOS app
- Signing in with a Claude subscription — Anthropic doesn't allow it in third-party apps

## Contributing

Bug reports, questions, and pull requests are welcome. Start with the [contributing guide](CONTRIBUTING.md).

- [Issues](https://github.com/Lumynoid/lumynoid/issues): report a bug or pick up planned work. [Good first issues](https://github.com/Lumynoid/lumynoid/labels/good%20first%20issue) are a good place to start.
- [Discussions](https://github.com/Lumynoid/lumynoid/discussions): ask a question or share an idea.

## License

Copyright 2026 The Lumynoid Authors. Licensed under the [Apache License, Version 2.0](LICENSE).
