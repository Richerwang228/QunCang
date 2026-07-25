# TDLib Android runtime

This module packages the official TDLib Java/JNI interface generated from:

- repository: `https://github.com/tdlib/td.git`
- commit: `1b08c83bc07888e4b0a6150d36c1364ff03cf930`
- TDLib version: `1.8.66`
- OpenSSL: `3.5.7`
- Android NDK: `28.2.13676358`
- ABIs: `arm64-v8a`, `x86_64` with 16 KiB LOAD alignment verification

Regenerate it from the repository root with:

```bash
scripts/tdlib/build-android-runtime.sh --prepare-sdk
```

See `docs/tdlib-runtime-build.md` for prerequisites and verification.
