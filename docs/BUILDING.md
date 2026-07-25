# Building QunCang

## Requirements

- macOS, Linux or Windows suitable for Android development
- JDK 17
- Android SDK Platform 35
- Android Build Tools 35.0.0
- Git and the checked-in Gradle Wrapper

The checked-in TDLib Java/JNI runtime allows a normal Debug build without compiling TDLib.
Regenerating the runtime is an advanced operation documented in
[`tdlib-runtime-build.md`](tdlib-runtime-build.md).

## Telegram developer configuration

Every developer or fork must use its own Telegram application credentials.

```bash
cp telegram-secrets.properties.example telegram-secrets.properties
```

Fill in:

```properties
telegram.api_id=123456
telegram.api_hash=0123456789abcdef0123456789abcdef
```

Create credentials at `my.telegram.org`. The real file is ignored by Git. Never post the API
hash, login code, 2FA password or session data in an issue or CI log.

More context: [`telegram-api-credentials.md`](telegram-api-credentials.md).

## Debug build

```bash
./gradlew verifyAll
./gradlew :app:assembleDebug
```

The APK is written to `app/build/outputs/apk/debug/app-debug.apk`.

`verifyAll` intentionally needs no real Telegram login and does not sign a Release APK. It runs
unit checks, Lint, Debug assembly and TDLib license/runtime verification.

## Instrumentation tests

Start an emulator/device matching the test target, then run:

```bash
./gradlew :app:connectedDebugAndroidTest
```

Instrumentation evidence is device/API specific. Do not treat a passing emulator suite as proof
of vendor background behavior or real Telegram end-to-end behavior.

## Formal local Release

Release signing uses a permanent keystore that must live outside this repository.

```bash
cp keystore.properties.example keystore.properties
cp release-certificate.sha256.example release-certificate.sha256
```

Configure the keystore's absolute path/passwords, pin its public certificate fingerprint, then:

```bash
./gradlew :app:prepareLocalRelease
```

This Release-only flow requires Bash, Python 3, `curl`, JDK 17, Android SDK 35,
Build Tools 35.0.0 and Android NDK 28.2.13676358. It automatically downloads only the pinned
TDLib and OpenSSL source archives needed to verify provenance; it does not rebuild the native
runtime. Each archive is accepted only after its SHA-256 matches
`config/supply-chain-provenance.properties`.

The aggregate task verifies signing, certificate, package/version, ABI, 16 KiB ELF alignment,
native provenance, licenses, SBOM, R8 output and release metadata. See
[`release-checklist.md`](release-checklist.md).

Never commit the keystore, passwords, raw R8 mapping, Telegram credentials or internal signed
release bundle.

## Native runtime

The distributed runtime pins:

- TDLib 1.8.66 at commit `1b08c83bc07888e4b0a6150d36c1364ff03cf930`
- OpenSSL 3.5.7
- Android NDK `28.2.13676358`
- `arm64-v8a` and Debug/emulator `x86_64` artifacts

Rebuild from source only when about 40 GiB of free disk space and the pinned toolchains are
available:

```bash
scripts/tdlib/build-android-runtime.sh --prepare-sdk
```
