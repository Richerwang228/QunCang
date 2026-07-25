# Privacy

QunCang is designed as a local-first Android application.

## Data the app handles

After the user signs in, TDLib may store Telegram authorization/session data, chat metadata and
its own database in the app's private storage. QunCang also stores local task state, encrypted
references needed for recovery, user-selected settings, temporary media while a job is running,
and the final files the user explicitly saves.

This data can include highly sensitive personal information. Use QunCang only on a device and
Android profile you trust.

## Network and servers

The application connects to Telegram through TDLib. It does not use a QunCang-owned backend,
account service, analytics SDK, advertising SDK, crash-upload service, or cloud media relay.
Android and Telegram may still apply their own network, platform, and privacy behavior.

## Storage and sharing

- TDLib data, credentials and unfinished temporary work stay in app-private storage.
- Quick Save writes images and videos to shared Android MediaStore collections and other files
  to the shared Downloads collection. Other apps with permission, file managers, gallery apps,
  and configured cloud-photo or device-backup services may index, access or back up those
  exported files.
- Multi-item exports can use a Storage Access Framework folder selected by the user.
- QunCang shares a result with another app only after an explicit user action.
- Android cloud backup and device-to-device transfer are disabled for private application data.
  This setting does not cover files already exported to shared storage.
- Clearing local account data does not delete files already exported to a user-selected folder.

## Credentials

Phone numbers, verification codes and 2FA passwords are used only for Telegram authorization.
The project does not intentionally log or export them. Developers building from source must use
their own Telegram API credentials.

The Telegram API hash is compiled into an Android client and should not be treated as a secret
that can remain hidden from someone who can inspect the APK. It is never used to encrypt user
data.

## Deletion

Use the in-app account controls or Android's **Clear storage** / uninstall controls to remove
private application and TDLib data. Delete exported files separately from the destination you
selected.

## Diagnostics and reports

Do not attach real phone numbers, verification codes, 2FA passwords, API hashes, session files,
private message links, chat names, media, output manifests or device dumps to public GitHub
issues. Follow [`SECURITY.md`](SECURITY.md) for private security reports.

## Changes

Privacy-impacting changes will be documented in `CHANGELOG.md`. This file describes the source
code in this repository; third-party builds may modify it.
