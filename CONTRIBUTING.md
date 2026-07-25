# Contributing to QunCang

Thank you for helping improve QunCang. Small, reviewable changes with tests are preferred.

## Before you start

1. Search existing issues and the [`ROADMAP.md`](ROADMAP.md).
2. For a user-visible feature or architectural change, open a proposal issue first.
3. Never use real Telegram account, chat, message, media or credential data in an issue, test,
   commit or CI artifact.
4. Read the [Code of Conduct](CODE_OF_CONDUCT.md) and [security policy](SECURITY.md).

## Development setup

Follow [`docs/BUILDING.md`](docs/BUILDING.md). Debug and pull-request verification must not need
the maintainer's Telegram credentials or release-signing key.

Useful commands:

```bash
./gradlew verifyAll
./gradlew :app:compileDebugAndroidTestKotlin
./gradlew :app:connectedDebugAndroidTest   # requires a suitable emulator/device
```

## Pull requests

- Keep one logical change per PR.
- Add or update tests for behavior changes.
- Update README/docs when capability, privacy, permissions, compatibility or setup changes.
- Do not weaken fail-closed release, integrity, account-boundary or output-verification checks
  merely to make a test pass.
- Use synthetic names, links, files and screenshots.
- Explain the problem, design choice, risks, and evidence in the PR description.
- Confirm that `./gradlew verifyAll` passes locally.

Contributions are licensed under the Apache License 2.0 unless explicitly stated otherwise.
Do not submit code or assets copied from a project whose license is incompatible or absent.
