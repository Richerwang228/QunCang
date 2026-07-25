# Testing and evidence

QunCang separates deterministic code contracts from device and real-service evidence.

## Local verification tiers

| Tier | Command | Proves |
| --- | --- | --- |
| JVM/Android unit + Lint + Debug | `./gradlew verifyAll` | Domain/state/export contracts compile and pass; Debug APK and packaged TDLib licenses are valid |
| Android test compilation | `./gradlew :app:compileDebugAndroidTestKotlin` | Instrumentation suite compiles against current production code |
| Connected instrumentation | `./gradlew :app:connectedDebugAndroidTest` | Selected Compose, Room, Android storage/service and JNI behavior on that emulator/device |
| Formal Release | `./gradlew :app:prepareLocalRelease` | Signed APK, certificate, ABI, ELF alignment, provenance, SBOM, licenses and release metadata agree |

## Important limits

Automated fake-transport tests do not prove:

- real Telegram login or service behavior;
- access to every message/media item;
- lock-screen/background survival on every Android vendor;
- SD card or USB provider behavior;
- compatibility across APK-capable HarmonyOS devices;
- successful upgrade from every earlier build.

These gaps are tracked honestly in
[`TEST_STATUS.md`](TEST_STATUS.md) and the release checklist.

## Pull-request expectations

- Behavior changes require focused tests.
- Database changes require non-destructive Room migration evidence.
- UI changes require Compose assertions and privacy-safe visual inspection.
- Storage/output changes require negative tests for permission loss, partial writes,
  traversal/symlink attempts and reconciliation.
- Telegram adapter changes require mapping/contract tests without real credentials.
- Release/supply-chain changes require both positive and adversarial contract tests.

CI uploads reports only when useful for diagnosis and must never include real Telegram or signing
data.
