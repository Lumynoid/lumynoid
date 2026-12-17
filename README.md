<h1 align="center">
  <picture>
    <source media="(prefers-color-scheme: dark)" srcset="design/logo/api-bot/lockup-dark.svg">
    <img src="design/logo/api-bot/lockup-light.svg" width="340" alt="Lumynoid">
  </picture>
</h1>

<p align="center"><strong>Your AI agent. In your pocket.</strong><br>
  It installs and runs Debian Linux tools directly on your Android phone, with no PC or Linux server.</p>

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
  <img src="design/landing/art/screens/code.webp" width="48%" alt="Lumy creates moon.html in chat">
  <img src="design/landing/art/screens/offline.webp" width="48%" alt="Moon Dial running in the offline preview"><br>
  <img src="design/landing/art/screens/browse.webp" width="48%" alt="An answer about lunar rotation citing NASA Science">
  <img src="design/landing/art/screens/schedule.webp" width="48%" alt="Approval request for a daily sky report in Jakarta">
</p>

## What you can do

- **Work with files.** Create and edit files in chat, preview HTML offline, and share a workspace across chats in a project.
- **Run Linux tools on your phone.** Install Debian packages such as Python or Node.js when a task needs them. Review the command before it runs.
- **Research with sources.** Search the public web, inspect the destination before approving a request, and follow citations from the answer.
- **Schedule recurring tasks.** Ask for a daily report and review the schedule before enabling it.
- **Choose your model.** Connect Anthropic or an OpenAI-compatible endpoint. Configure optional backup providers for rate limits or rejected keys.

## Quick start

1. **Install the [signed APK](https://github.com/Lumynoid/lumynoid/releases/download/v0.7.0/lumynoid-v0.7.0.apk)** on an arm64 device running Android 10 or newer. Open it from Downloads and allow installation from that source if prompted. You don't need to download the Debian archive yourself.
2. **Connect a model.** Open **AI providers**, select a provider, enter your API key, and choose a model. For web search and coding, choose one that supports tool calls. [See free API options](docs/usage.md#free-api-options).
3. **Start a chat.** Try the prompt below. Review the proposed file operation, then tap **Offline preview** on the resulting file.

> Create a single HTML file called `moon.html` that shows the phases of the Moon. Use inline CSS and SVG so it works offline.

**Where your data goes:** Lumynoid sends model requests directly to the provider you choose, without a Lumynoid server. Enabled backup providers can receive the same request. Web searches send the query to a search service. Review [provider settings and tool permissions](docs/usage.md) before enabling automatic approvals.

## Updates and verification

Install a newer signed APK over the current app to update. Lumynoid does not update automatically. Compare the APK's SHA-256 checksum with the entry in [SHA256SUMS](https://github.com/Lumynoid/lumynoid/releases/download/v0.7.0/SHA256SUMS) for the same release. To check the signing certificate too, see [Verify the Android signing certificate](docs/usage.md#verify-the-android-signing-certificate).

## Documentation

The guides track `main`. For features in a specific APK, see its [release notes](https://github.com/Lumynoid/lumynoid/releases/tag/v0.7.0).

- [Using Lumynoid](docs/usage.md) — free API options, providers, web search, projects, approvals, attachments, and APK verification
- [Roadmap](docs/roadmap.md) — what each release added and what comes next
- [Development and contributing](docs/development.md) — local builds, Android tests, and pull requests
- [Extending model context](docs/context-extensions.md) — instructions and tool output
- [Release guide](docs/release.md) — signing, verification, and publishing

## Roadmap

Lumynoid is in pre-release. The latest release, v0.7, added project memory and goals, attachments, choices in chat, and permission rules per tool.

- **Planned:** voice input, connectors for the phone's calendar and contacts and for accounts such as email, multiple agents, faster package installs, and renaming projects. No order or dates yet.
- **Toward v1.0:** the first stable release. It has no date yet.

See the [full roadmap](docs/roadmap.md) for what each release added and what may come after v1.0.

## Contributing

Bug reports, questions, and pull requests are welcome. Start with the [contributing guide](CONTRIBUTING.md).

- [Issues](https://github.com/Lumynoid/lumynoid/issues): report a bug or pick up planned work. [Good first issues](https://github.com/Lumynoid/lumynoid/labels/good%20first%20issue) are a good place to start.
- [Discussions](https://github.com/Lumynoid/lumynoid/discussions): ask a question or share an idea.

## License

Copyright 2026 The Lumynoid Authors. Licensed under the [Apache License, Version 2.0](LICENSE).
