# Developing Lumynoid

[Back to Lumynoid](../README.md) · [Checks](#checks-that-gate-every-change) · [Contributing](#contributing) · [Release guide](release.md)

## Build

Build with JDK 17, Android SDK platform 37, Build Tools 37.0.0, and NDK 28.2.13676358. The native build also uses GNU Make, Python 3, curl, unzip, and patch. On an arm64 Linux host it uses a native Clang and LLD with the pinned NDK sysroot.
For a macOS app build, install GNU Make as `gmake`.

```
./gradlew :app:assembleDebug          # debug APK, package dev.lusalhi.lumynoid.debug
./gradlew :core:test :llm:test :scheduler:test :data:testDebugUnitTest :app:testDebugUnitTest :userland:testDebugUnitTest
./gradlew :app:assembleRelease        # unsigned arm64-v8a APK unless the release key env vars are set
```

Debug APKs and standalone probes use the Android debug keystore for your user. Each fresh CI runner has its own key.
Android rejects updates signed by a different key, including updates from the old shared debug key. Save any work you need before uninstalling the **debug** app; uninstalling deletes its data. The signed release is a separate app and does not need to be removed.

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
[Projects handset acceptance runbook](release.md#projects-handset-acceptance-story-88).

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

- Branch from the latest `main`, one short-lived branch per story, and open a pull request to `main`. Keep the branch up to date and wait for `build` and `schema-claims` to pass. Do not use `[skip ci]` on pull requests.
- Before committing, use your [GitHub noreply address](https://github.com/settings/emails) with `git config --local user.email` if you want to keep your address private. Keep links to private coding sessions out of commit messages.
- Rebase on `main` often and right before merging. Parallel epics touch the same core files (`TaskRunner.kt`, `Ports.kt`, `TaskEvent.kt`, `LumynoidApp.kt`), so small pull requests keep conflicts small.
- Room migrations: the first pull request to merge takes the next database version; the other rebases and renumbers its migration. The schema-version gate rejects a pull request that claims a version already on `main` or claimed by another open pull request.
- Merging to `main` does not release anything. Signed APKs are built only from `v*` tags on `main` by the maintainer (see [docs/release.md](release.md)).
