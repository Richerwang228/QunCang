# Releasing

Formal releases are intentionally separate from pull-request CI.

## Preconditions

- version code/name and `CHANGELOG.md` agree;
- `main` is green and the release commit is reviewed;
- permanent keystore is available outside the repository and backed up securely;
- Telegram release credentials are injected locally or through an approved protected
  environment;
- certificate fingerprint in `release-certificate.sha256` matches the permanent key;
- compatibility, privacy and known-limitations text is current.

## Build and verify

```bash
./gradlew verifyAll
./gradlew :app:compileDebugAndroidTestKotlin
./gradlew :app:prepareLocalRelease
```

Complete device tests required by [`release-checklist.md`](release-checklist.md). A green local
build alone is not enough for a compatibility claim.

## Public assets

Attach to a GitHub Release:

- signed `arm64-v8a` APK;
- APK SHA-256;
- release signing-certificate SHA-256;
- public CycloneDX SBOM and third-party notices;
- user-facing changes, privacy/permission changes, compatibility and known limitations;
- source tag that exactly matches the build.

Do not publish:

- keystore, passwords or Telegram API credentials;
- raw R8 mapping/configuration/usage;
- internal signed release-bundle manifest;
- real Telegram reports, sessions, links, media or device dumps.

Use semantic version tags such as `v0.1.0`. The first public release should remain a pre-1.0
release until device evidence and upgrade behavior are mature.
