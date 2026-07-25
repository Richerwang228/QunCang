# Public test status

Last updated: 2026-07-25

This page distinguishes repeatable automated evidence from device/service validation that still
needs to be completed. It is intentionally conservative.

## Repeatable checks

The following command passed against the public-release candidate source:

```bash
./gradlew verifyAll :app:compileDebugAndroidTestKotlin --no-daemon
```

It verifies:

- module JVM/Android unit tests;
- Android Lint for the Debug build and libraries;
- Debug APK assembly and ABI contract;
- instrumentation test compilation;
- packaged TDLib, OpenSSL and LLVM libc++ license presence;
- pinned TDLib runtime assembly and verification.

Formal local Release verification also passed on 2026-07-25:

```bash
./gradlew :app:prepareLocalRelease --stacktrace --no-daemon
```

Candidate `v0.1.0` evidence:

- package: `com.wangzexiang.quncang`
- SDK range: minimum 29, target 35
- ABI: `arm64-v8a`
- APK SHA-256: published with each GitHub Release because the APK embeds source revision
  metadata and therefore changes with the tagged commit
- signing-certificate SHA-256:
  `96239722a9f695c7462c15a6242e1657cab8ecf92596572377ceca08a0f1cc57`

The same public-tree CI command was also run from a fresh staged export with a new
`GRADLE_USER_HOME`; all 426 tasks completed successfully without private configuration or
pre-existing build outputs. The GitHub Release notes and attached release metadata are the
canonical checksum record for the tagged APK.

## Previously exercised Android evidence

- Compose onboarding/home/setup/result suites on an Android 12 / API 31 emulator.
- Release APK installation and cold launch on an API 31 emulator.
- Android 14+ user-initiated transfer service contract on an API 34 test target.

These results are useful regression evidence, but they are not universal compatibility claims.

## Evidence still required before a stable 1.0 claim

- real Telegram sign-in and representative message/media flows on clean devices;
- Android 10, 12, 14 and 15 physical-device coverage;
- multiple vendor background/battery policies;
- SD card and USB Storage Access Framework providers;
- APK-capable HarmonyOS 2–4 physical devices;
- interrupted large-job recovery, upgrade installation and low-space/thermal cases;
- non-technical user usability testing.

Every GitHub Release must include its own dated evidence, known limitations, APK checksum and
signing-certificate fingerprint.
