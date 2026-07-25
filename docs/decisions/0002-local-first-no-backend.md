# ADR 0002: Keep user data local; operate no backend

Status: accepted

## Context

Telegram sessions and saved chat media are highly sensitive. A server would add credential,
storage, breach, operating-cost and privacy-compliance obligations that are unnecessary for the
core use case.

## Decision

Run authorization, scanning, download, task state, integrity checking and export on the Android
device. Connect only through TDLib to Telegram. Do not add a QunCang account, analytics service
or media relay.

## Consequences

- Users retain control of output destinations.
- Android background, storage and device-resource limits become product constraints.
- Reinstall/clear-storage removes private state unless the user kept exported results.
- Any future optional network service requires a new privacy and architecture decision.
