# Third-party notices

QunCang's original source code is licensed under the Apache License 2.0. The project also
uses and, in some cases, redistributes the following third-party components. This summary
does not replace their license texts.

| Component | Version / revision | Use | License | Source |
| --- | --- | --- | --- | --- |
| TDLib | 1.8.66 / `1b08c83b…` | Telegram client runtime; generated Java and JNI binaries are redistributed | Boost Software License 1.0 | [tdlib/td](https://github.com/tdlib/td) |
| OpenSSL | 3.5.7 | TLS/cryptographic dependency inside the TDLib runtime | Apache License 2.0 | [openssl/openssl](https://github.com/openssl/openssl) |
| Android NDK libc++ / libc++abi | NDK 28.2.13676358 | C++ runtime statically linked into the TDLib JNI binaries | Apache-2.0 WITH LLVM-exception | [Android NDK](https://developer.android.com/ndk) |
| SQLite | 3.31.0 in TDLib | Local TDLib database | Public domain | [sqlite.org](https://www.sqlite.org/copyright.html) |
| AndroidX / Jetpack Compose / Room / WorkManager | versions in `gradle/libs.versions.toml` | Android UI, lifecycle, storage and background work | Apache License 2.0 | [androidx/androidx](https://github.com/androidx/androidx) |
| Kotlin / kotlinx.coroutines / kotlinx.serialization | versions in `gradle/libs.versions.toml` | Language and concurrency/serialization runtime | Apache License 2.0 | [JetBrains](https://github.com/JetBrains) |
| Apache Commons Compress | version in `gradle/libs.versions.toml` | ZIP support | Apache License 2.0 | [apache/commons-compress](https://github.com/apache/commons-compress) |
| Gson | version in `gradle/libs.versions.toml` | JSON support in export verification | Apache License 2.0 | [google/gson](https://github.com/google/gson) |
| JUnit 4 | test-only | Unit testing | Eclipse Public License 1.0 | [junit-team/junit4](https://github.com/junit-team/junit4) |

The exact native-runtime inputs, hashes and build toolchain are recorded in
[`config/supply-chain-provenance.properties`](config/supply-chain-provenance.properties)
and [`tdlib-runtime/BUILD-MANIFEST.txt`](tdlib-runtime/BUILD-MANIFEST.txt).

Redistributed license texts:

- [`LICENSE-TDLIB.txt`](tdlib-runtime/src/main/resources/META-INF/LICENSE-TDLIB.txt)
- [`LICENSE-OPENSSL-3.5.txt`](tdlib-runtime/src/main/resources/META-INF/LICENSE-OPENSSL-3.5.txt)
- [`LICENSE-LLVM-LIBCXX.txt`](tdlib-runtime/src/main/resources/META-INF/LICENSE-LLVM-LIBCXX.txt)

The PNG and MP4 files under `core-integrity/src/androidTest/assets/` are synthetic test
fixtures created for this project. They contain no user data and are distributed under this
repository's Apache-2.0 license.

No source code or assets from SaveAny-Bot or tg-ff-remark are redistributed by this
repository. They informed early product research only.
