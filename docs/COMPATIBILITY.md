# Compatibility

## Supported application target

- Minimum Android version: Android 10 / API 29
- Target SDK: 35
- Formal Release ABI: `arm64-v8a`
- Java/Kotlin bytecode target: 17

Debug builds may include `x86_64` for local emulator verification. That does not make the formal
Release APK compatible with x86 Chromebooks or emulators.

## HarmonyOS

QunCang is an Android APK, not a HarmonyOS NEXT HAP.

Some HarmonyOS 2–4 devices retain a 64-bit Android APK compatibility layer and may install it.
Compatibility depends on the device model, HarmonyOS build, security policy, background limits,
notification behavior and file-provider implementation. HarmonyOS NEXT is unsupported.

Until the device matrix is completed, repository wording deliberately says “APK-compatible
HarmonyOS devices may work” rather than claiming universal HarmonyOS support.

## Device-sensitive areas

- background and battery optimization;
- user-initiated job / foreground-service behavior;
- notification permission and action delivery;
- MediaStore and Storage Access Framework providers;
- removable SD/USB storage;
- available disk space, temperature and network switching;
- installation/upgrade signature rules.

Current dated evidence is recorded in
[`TEST_STATUS.md`](TEST_STATUS.md). Formal release acceptance remains
defined by [`release-checklist.md`](release-checklist.md).
