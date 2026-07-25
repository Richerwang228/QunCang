# Security policy

## Supported versions

Security fixes are provided for the latest tagged release and the current `main` branch. Older
pre-release builds may not receive backports.

## Reporting a vulnerability

Please **do not open a public issue** for a suspected vulnerability.

Use GitHub's **Report a vulnerability** private reporting form in the Security tab of this
repository. If private vulnerability reporting is temporarily unavailable, open a public issue
containing only the text “Private security contact requested” and no technical or personal data.

Include, when safe:

- affected version/commit and Android version;
- minimal reproduction using synthetic data;
- impact and attack preconditions;
- whether Telegram session data, Android Keystore, exported files, FileProvider URIs, release
  signing, or supply-chain verification is involved.

Never include a phone number, login code, 2FA password, Telegram API hash, session database,
private chat/message link, real chat content, release keystore, signing password, or unredacted
diagnostic bundle.

The maintainer aims to acknowledge a report within 7 days and provide a status update within
14 days. Complex issues may take longer; coordinated disclosure timing will be agreed privately.

## Scope and security boundaries

In scope:

- unauthorized access to Telegram/TDLib session data;
- bypass of account-local storage boundaries;
- incorrect Android Keystore use;
- unsafe exported components or URI permissions;
- path traversal, symlink or unsafe output replacement;
- release-signing, dependency or native-runtime supply-chain failures;
- sensitive data appearing in logs, reports or public build artifacts.

Generally out of scope:

- a rooted/compromised device or attacker with full OS-level access;
- extracting an API hash from a distributed Android client;
- Telegram service behavior or vulnerabilities not caused by QunCang;
- social engineering and denial-of-service reports without a practical security impact.

See [`docs/SECURITY_MODEL.md`](docs/SECURITY_MODEL.md) for the complete threat model.
