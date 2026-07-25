# Changelog

All notable user-visible changes are documented here. QunCang follows
[Semantic Versioning](https://semver.org/) after the first public release.

## [Unreleased]

### Added

- Bilingual open-source documentation and repository governance.
- GitHub CI, CodeQL, dependency review and Dependabot configuration.
- Architecture, privacy, security, compatibility, test and release documentation.

## [0.1.0] - 2026-07-25

### Added

- Telegram authorization through a pinned TDLib Android runtime.
- One-message saving from the Android share sheet.
- Batch selection by chat, sender, date and content type.
- Photo/video browser and media selection.
- Recoverable background jobs with Room persistence.
- MediaStore/SAF output, folder and Zip64 export, manifests and SHA-256 verification.
- Release-signing, certificate, ABI, native provenance, license and SBOM verification.

### Known limitations

- Voice messages, music, GIFs, video notes and stickers are not fully supported.
- Public Release APK targets 64-bit ARM devices only.
- HarmonyOS support is limited to devices that retain a compatible Android APK layer.
- Real-device and vendor background-policy validation remains incomplete.
