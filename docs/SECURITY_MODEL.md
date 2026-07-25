# Security model

## Assets

- Telegram authorization/session and TDLib database data;
- account-bound task state and encrypted durable references;
- downloaded media and user-selected output;
- release signing identity and native/dependency provenance.

## Trust boundaries

QunCang trusts Android's application sandbox, Android Keystore, the installed OS, TDLib and the
user-selected document provider. Telegram traffic is handled by TDLib. The project operates no
server that receives credentials or media.

The following are outside the protection boundary:

- a rooted or fully compromised device;
- malware with OS-level privileges or accessibility abuse;
- a malicious third-party file provider chosen by the user;
- extraction of the Telegram API hash from a distributed APK;
- content the user explicitly exports or shares outside app-private storage.

## Local data protections

- Android backup/device transfer is disabled for application data.
- Session and unfinished temporary files remain under app-private roots.
- Database key material and sensitive persisted values use Android Keystore-backed wrapping.
- Durable records are namespaced by a derived account-local identifier rather than a displayed
  username.
- Log/toString implementations redact message IDs, paths, captions, names and sensitive values.
- Output access uses narrow FileProvider grants or explicit Storage Access Framework handles.

## Filesystem and integrity

The export pipeline validates job-scoped paths, rejects traversal and symlinks in private
temporary storage, writes through pending/journaled states, and reconciles sizes/hashes before
publishing a successful result. Files already exported to a user-owned location are not silently
deleted during account cleanup.

## Release and supply chain

- Release configuration is fail closed: no Debug-signing fallback.
- The expected signing certificate SHA-256 is pinned.
- Gradle wrapper distribution, dependencies and release runtime classpath are verified/locked.
- TDLib/OpenSSL source revisions, toolchains and native hashes are recorded.
- APK verification checks package/version, signature, ABI, 16 KiB native alignment, native
  provenance, licenses and SBOM evidence.
- Raw R8 mappings and signing materials are private release artifacts, not public assets.

## Responsible disclosure

Follow [`../SECURITY.md`](../SECURITY.md). Never include real account, chat, session, media,
credential or signing data in public reports.
