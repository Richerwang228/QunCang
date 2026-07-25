# Architecture

QunCang is a local-first, multi-module Android application. Its design goal is to turn a
potentially long Telegram media operation into a resumable and verifiable local data pipeline
without coupling core state to TDLib process objects.

## System overview

```mermaid
flowchart TB
    SHARE["Android share intent"] --> UI["Jetpack Compose UI"]
    UI --> SESSION["Session and application orchestration"]
    SESSION --> API["core-telegram-api"]
    API --> TDLIB["core-telegram-tdlib"]
    TDLIB --> RUNTIME["tdlib-runtime"]

    UI --> JOBS["core-jobs / Room"]
    JOBS --> SCHED["Android 14+ UIDT\nAndroid 10–13 foreground service"]
    SCHED --> PIPELINE["Application export pipeline"]
    PIPELINE --> API
    PIPELINE --> STORAGE["core-storage\nMediaStore + SAF"]
    PIPELINE --> INTEGRITY["core-integrity\nhash + media checks"]
    PIPELINE --> EXPORT["core-export\nHTML/JSON/manifest/Zip64"]
```

## Modules

| Module | Responsibility | Important boundary |
| --- | --- | --- |
| `app` | Compose UI, session orchestration, scheduling, Android services and end-to-end pipeline wiring | Android-specific composition; not the home of reusable Telegram or export rules |
| `core-telegram-api` | Transport-neutral domain contracts for authorization, chat/member lookup, history, media, quick save and files | Does not depend on TDLib classes |
| `core-telegram-tdlib` | TDLib request/update mapping, authorization controller, repositories, downloader and proxy behavior | Process-local TDLib handles never become durable job identity |
| `tdlib-runtime` | Pinned generated TDLib Java API and JNI libraries | Reproducible native provenance and packaged licenses |
| `core-jobs` | Room schema, task state machine, checkpoints, retry/recovery and output journal | Durable state is account-bound and transitioned atomically |
| `core-storage` | MediaStore and Storage Access Framework policy/adapters | All external writes use validated handles and explicit destinations |
| `core-integrity` | Streaming hashes and media/result reconciliation | A result is complete only when evidence agrees |
| `core-export` | Streaming HTML/JSON/manifest writers, Zip64 and volume planning | Bounded-memory output for large histories |

## Durable identity and data flow

TDLib file IDs and local paths are process-local details. Durable work stores Telegram chat and
message identities plus encrypted sensitive values. After process recreation the pipeline
re-resolves current Telegram objects before downloading.

```mermaid
sequenceDiagram
    participant U as User
    participant UI as UI
    participant T as Telegram API
    participant DB as Room job store
    participant E as Background executor
    participant O as Output destination

    U->>UI: Choose chat/filter/output
    UI->>T: Scan metadata
    UI->>DB: Persist job and items
    UI->>E: Schedule generation
    E->>DB: Claim runnable generation
    loop Each pending item
        E->>T: Re-resolve and download
        E->>O: Write to temporary/pending target
        E->>DB: Journal size/hash/state
    end
    E->>O: Commit manifests and final artifacts
    E->>DB: Reconcile and publish final result
    UI->>DB: Display complete/partial/failure truth
```

## Recovery model

- Room is the durable source of task truth.
- Job transitions use expected-generation / compare-and-set semantics.
- A recovery worker performs only short reconciliation; it does not silently start an
  unbounded download.
- Output commits are journaled so a crash between filesystem work and database publication can
  be reconciled.
- Temporary files live under an app-private, job-scoped root with traversal and symlink checks.
- Failed items can be retried without treating already verified output as new work.

## Android background execution

Android 14+ uses user-initiated data transfer where the platform contract applies. Android
10–13 use a data-sync foreground service with a persistent notification. WorkManager handles
short recovery/cleanup tasks rather than pretending it can guarantee arbitrary long-running
downloads.

## Storage and integrity

Media destinations are selected explicitly by the user:

- MediaStore for suitable photos/videos/files;
- Storage Access Framework document trees for folder or ZIP export.

The pipeline computes and persists size/hash evidence while streaming. Export manifests and
Zip64 central-directory checks are bounded so large jobs do not require keeping the entire
archive in memory.

## Security and supply chain

- Application backup and device transfer are disabled.
- Account-local database keys and sensitive persisted values use Android Keystore-backed
  protection.
- Release builds fail when Telegram configuration, permanent signing or certificate pins are
  missing.
- TDLib/OpenSSL source revisions and hashes are pinned; native binaries have a reproducible
  build path.
- Gradle dependency verification, locking, SBOM generation, APK signing/ABI/alignment checks and
  packaged license checks are automated.

Read [`SECURITY_MODEL.md`](SECURITY_MODEL.md) and the architecture decisions under
[`docs/decisions`](decisions/).
