# Contributing to Lumynoid

Thanks for your interest in Lumynoid. Bug reports, questions, and pull requests are all welcome.

## Questions and ideas

Ask in [Discussions](https://github.com/Lumynoid/lumynoid/discussions). It is also the place to share ideas and things you built with Lumynoid.

## Report a bug

[Open an issue](https://github.com/Lumynoid/lumynoid/issues/new) with:

- the Lumynoid version from **Settings → About Lumynoid**, your phone model, and its Android version
- the steps that cause the bug, what you expected, and what happened instead
- the exported chat, if the bug happened in a chat: open **More options → Export chat** and save the file
- the crash report, if the app crashed: on the next start, Lumynoid offers it with a **Share** button

Leave API keys, passwords, and private files out of the issue, and crop screenshots that show them. An exported chat holds your messages and the output of commands, so read it before you attach it.

Report a security problem privately with [Report a vulnerability](https://github.com/Lumynoid/lumynoid/security/advisories/new), not in a public issue.

## Find something to work on

- [Good first issues](https://github.com/Lumynoid/lumynoid/labels/good%20first%20issue) are small tasks with pointers to the code.
- Comment on an issue before you start, so two people don't do the same work.
- For a new feature or a bigger change, open an issue first and agree on the approach. New screens and visual changes follow the app's design, so settle them in the issue before writing code.

## Send a change

1. Fork the repository and create a branch from the latest `main`.
2. Install the tools listed under [Build](docs/development.md#build) in the development guide.
3. Make the change and add or update tests for it.
4. Run the unit tests and the [checks that gate every change](docs/development.md#checks-that-gate-every-change).
5. Open a pull request to `main`. Say what changed and how you tested it, and link the issue, for example `Fixes #12`.

CI must pass before a pull request is merged. The [contributing rules](docs/development.md#contributing) in the development guide cover rebasing and database migrations.

## License

Lumynoid is licensed under the [Apache License, Version 2.0](LICENSE). Unless you say otherwise, what you contribute is licensed under the same terms, as section 5 of the license describes.
