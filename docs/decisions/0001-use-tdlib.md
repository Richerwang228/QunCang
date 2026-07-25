# ADR 0001: Use TDLib behind a transport-neutral API

Status: accepted

## Context

QunCang needs Telegram authorization, history, files, updates and proxy support on Android.
Binding every module directly to generated TDLib types would make lifecycle/recovery tests
fragile and persist process-local identities by accident.

## Decision

Use official TDLib, but isolate it in `core-telegram-tdlib`. Define stable domain contracts in
`core-telegram-api`, which does not import generated TDLib classes.

## Consequences

- Most state machines and export tests use deterministic fakes.
- TDLib upgrades have a concentrated mapping surface.
- Durable work stores Telegram domain identity, not JNI/process objects.
- The adapter and native loading still require dedicated device evidence.
