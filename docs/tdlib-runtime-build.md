# Reproducible TDLib Android runtime

`tdlib-runtime` packages the official Java/JNI interface produced from TDLib
`1.8.66` at commit
`1b08c83bc07888e4b0a6150d36c1364ff03cf930`. The official repository does not
publish current GitHub release artifacts, so a floating branch is not used.

## Build

Prerequisites are JDK 17, Android SDK command-line tools, PHP, Perl, gperf,
Make, CMake, Ninja, Git, tar, unzip, and about 40 GB of free disk space.

```bash
scripts/tdlib/build-android-runtime.sh --prepare-sdk
```

The wrapper pins Android NDK `28.2.13676358`, CMake `3.22.1`, platform and build
tools `34`, and OpenSSL `3.5.7`. Source archives and the annotation JAR are
downloaded through atomic staging and checked against pinned SHA-256 values.
It invokes the upstream scripts in `example/android` and applies fail-closed
patches only in `.tdlib-build` so the build emits `arm64-v8a` and `x86_64`, and
links `libtdjni.so` with a 16 KiB maximum page size.

Use `--clean` to remove only `.tdlib-build` before rebuilding.

## Outputs and verification

- official `Client.java` and generated `TdApi.java` under `generated/java`
- `libtdjni.so` under `generated/jniLibs/<abi>`
- `BUILD-MANIFEST.txt` with source/toolchain pins, build seconds, and SHA-256

Before publishing outputs, the wrapper uses the pinned NDK's `llvm-readelf`
and rejects any `LOAD` segment whose alignment is below `0x4000`.

```bash
./gradlew :tdlib-runtime:assembleRelease
unzip -l tdlib-runtime/build/outputs/aar/tdlib-runtime-release.aar
shasum -a 256 tdlib-runtime/build/outputs/aar/tdlib-runtime-release.aar
```

The x86_64 binary is for emulator smoke tests. arm64-v8a is the phone ABI and
covers Android-compatible HarmonyOS devices; HarmonyOS NEXT cannot run APKs.

## Licenses and secrets

TDLib uses Boost Software License 1.0. The unmodified license is packaged at
`META-INF/LICENSE-TDLIB.txt`, and generated source headers must remain intact.
TDLib is statically linked with OpenSSL 3.5.7; its unmodified Apache 2.0 license
is checksum-pinned and packaged at `META-INF/LICENSE-OPENSSL-3.5.txt`.

License packaging is a build gate, including the nested AAR `classes.jar` and
the merged application APK:

```bash
./gradlew verifyTdlibLicensePackaging
# Requires the same Telegram credentials as any other release build.
./gradlew verifyReleaseApkTdlibLicenses
```

This build uses no Telegram API ID, API hash, phone number, session, or key.
