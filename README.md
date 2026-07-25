<div align="center">

# QunCang · 群藏

**Save Telegram messages and media locally on Android — resumable, verifiable, and without a
project-owned server.**

[简体中文](README.zh-CN.md) · [Architecture](docs/ARCHITECTURE.md) ·
[Build from source](docs/BUILDING.md) · [Privacy](PRIVACY.md)

[![CI](https://github.com/Richerwang228/QunCang/actions/workflows/ci.yml/badge.svg)](https://github.com/Richerwang228/QunCang/actions/workflows/ci.yml)
[![CodeQL](https://github.com/Richerwang228/QunCang/actions/workflows/codeql.yml/badge.svg)](https://github.com/Richerwang228/QunCang/actions/workflows/codeql.yml)
[![License](https://img.shields.io/badge/license-Apache--2.0-blue.svg)](LICENSE)
[![Android](https://img.shields.io/badge/Android-10%2B-3DDC84?logo=android&logoColor=white)](docs/COMPATIBILITY.md)

</div>

QunCang is a local-first Android utility for people who need a dependable copy of Telegram
messages and media they can access. It supports one-message saving from Android's share sheet
and filtered batch jobs by chat, sender, date, and content type.

The interesting part is not another download button: QunCang treats long-running export as a
recoverable data pipeline. It persists job state, reconciles outputs, verifies hashes, creates
manifests, and fails closed when a result cannot be proven complete.

> **Unofficial project.** QunCang uses the Telegram API and TDLib, but is not affiliated with,
> endorsed by, or sponsored by Telegram. Telegram is a trademark of Telegram Messenger Inc.

## Screenshots

<p align="center">
  <img src="docs/images/screenshots/01-welcome.png" width="30%" alt="QunCang welcome screen" />
  <img src="docs/images/screenshots/02-home.png" width="30%" alt="QunCang home screen" />
  <img src="docs/images/screenshots/03-complete.png" width="30%" alt="QunCang completed save screen" />
</p>

Captured from the app running on a clean Android 15 emulator. The completed task uses synthetic
portfolio data; no personal Telegram account, chat, phone number, or credential appears here.

## Highlights

- **Local-first:** no QunCang backend, account service, analytics SDK, or cloud media relay.
- **Two simple workflows:** share one Telegram message to QunCang, or create a filtered batch
  job from the app.
- **Original bytes supplied by Telegram:** supported files are not transcoded or recompressed.
- **Recoverable background work:** persisted state, idempotent transitions, retry boundaries,
  Android 14+ user-initiated jobs, and foreground-service fallback on Android 10–13.
- **Verifiable output:** SHA-256 reconciliation, JSON/HTML manifests, Zip64 support, journaled
  commits, and partial-result reporting.
- **Supply-chain evidence:** pinned TDLib/OpenSSL sources, dependency verification, runtime
  hashes, CycloneDX SBOM generation, release-certificate pinning, and APK verification.

## Current capabilities

| Area | Status |
| --- | --- |
| Text, photos, videos and ordinary documents | Implemented |
| Save one message through Android share | Implemented |
| Filter a chat by sender, date and content type | Implemented |
| Browse and select photos/videos before saving | Implemented |
| Folder and ZIP/Zip64 output with manifests | Implemented |
| Resume, retry failed items and inspect recent jobs | Implemented |
| Voice messages, music, GIFs, video notes and stickers | Planned |
| Server-side forwarding to another chat | Not implemented |
| HarmonyOS NEXT native application | Out of scope |

QunCang preserves the file version Telegram provides. A photo sent through Telegram's photo
mode may already have been processed by Telegram; a photo sent as a document is more likely to
retain its original container and metadata. Availability still depends on Telegram/TDLib,
message properties, account access, network conditions, and device storage.

## Platform support

- Android 10 (API 29) or newer.
- Public Release APK: 64-bit ARM (`arm64-v8a`) only.
- APK-compatible HarmonyOS 2–4 devices may work when they retain the 64-bit Android
  compatibility layer; this is not HarmonyOS NEXT support.
- Android vendor background policies can affect very long jobs. See
  [compatibility and evidence](docs/COMPATIBILITY.md).

## Quick start

1. Install a signed APK from [GitHub Releases](https://github.com/Richerwang228/QunCang/releases).
2. Sign in with your Telegram phone number, verification code, and 2FA password if enabled.
3. For one item, tap **Share** in Telegram and choose **QunCang**.
4. For a batch, open QunCang, choose a chat, sender/date/content filters, and an output folder.
5. Follow progress in **Recent progress** and open the verified result when complete.

Only install APKs whose checksum and signing-certificate fingerprint match the corresponding
GitHub Release notes.

## Architecture

```mermaid
flowchart LR
    UI["Jetpack Compose UI"] --> APP["App orchestration"]
    APP --> API["Transport-neutral Telegram API"]
    API --> TD["TDLib adapter + pinned JNI runtime"]
    APP --> JOBS["Room job state machine"]
    JOBS --> EXEC["UIDT / foreground execution"]
    EXEC --> STORE["MediaStore + Storage Access Framework"]
    EXEC --> VERIFY["SHA-256 + manifests + Zip64"]
```

The repository is split into eight Android modules so Telegram transport, persistent job state,
storage, integrity, and export formatting can be tested independently. Read
[`docs/ARCHITECTURE.md`](docs/ARCHITECTURE.md) for module boundaries and failure recovery.

## Build from source

Prerequisites:

- JDK 17
- Android SDK 35 and Build Tools 35.0.0
- Android Studio or the checked-in Gradle Wrapper
- Your own Telegram `api_id` and `api_hash`

```bash
cp telegram-secrets.properties.example telegram-secrets.properties
# Fill in credentials created for your own application at my.telegram.org.
./gradlew verifyAll
./gradlew :app:assembleDebug
```

Real credentials and signing material are ignored by Git. A formal Release build additionally
requires a permanent keystore outside the repository. Full instructions:
[`docs/BUILDING.md`](docs/BUILDING.md) and
[`docs/telegram-api-credentials.md`](docs/telegram-api-credentials.md).

## Quality gates

`./gradlew verifyAll` runs JVM/Android unit tests, Android Lint, Debug assembly, TDLib runtime
license packaging checks, and core module verification. Instrumentation tests are compiled in
CI and run separately on an emulator or device. This does **not** pretend that fake-transport
tests prove real Telegram, vendor background, or HarmonyOS behavior.

See [`docs/TESTING.md`](docs/TESTING.md) and the dated
[public test status](docs/TEST_STATUS.md).

## Security and privacy

Telegram sessions, task metadata and downloaded media stay on the device unless the user
explicitly exports or shares a result. Android backup is disabled. Sensitive local values are
protected with Android Keystore-backed encryption where applicable.

Read [`PRIVACY.md`](PRIVACY.md) and [`docs/SECURITY_MODEL.md`](docs/SECURITY_MODEL.md). Please
report security issues privately according to [`SECURITY.md`](SECURITY.md), never through a
public issue containing account or chat data.

## Contributing

Issues and focused pull requests are welcome. Start with
[`CONTRIBUTING.md`](CONTRIBUTING.md), check the [`ROADMAP.md`](ROADMAP.md), and use only test or
synthetic Telegram data in reports. By contributing, you agree that your contribution is
licensed under Apache-2.0.

## License and credits

Original QunCang code is licensed under the [Apache License 2.0](LICENSE). TDLib, OpenSSL and
other dependencies retain their own licenses; see
[`THIRD_PARTY_NOTICES.md`](THIRD_PARTY_NOTICES.md) and the packaged license texts.

Early product research studied projects such as
[SaveAny-Bot](https://github.com/krau/SaveAny-Bot), but their source code and assets are not
redistributed here.
