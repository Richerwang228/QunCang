# ADR 0004: Treat release provenance as a build output

Status: accepted

## Context

The APK contains a large native TDLib/OpenSSL runtime and handles sensitive local data. “It
compiled” is insufficient evidence that the correct native code, licenses, ABI and signing
identity were shipped.

## Decision

Pin source revisions and hashes; retain reproducible native-build metadata; verify Gradle
dependencies; generate an SBOM; require permanent release signing and a pinned certificate;
validate APK signature, package/version, ABI, ELF alignment, native hashes and packaged licenses.

## Consequences

- Formal release is slower and deliberately fails when evidence is missing.
- Contributors can audit the prebuilt runtime or rebuild it.
- Release secrets and raw R8 artifacts remain outside the public repository.
- Users receive checksums and certificate identity with each release.
