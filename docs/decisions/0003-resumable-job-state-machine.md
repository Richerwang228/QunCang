# ADR 0003: Persist a resumable job state machine

Status: accepted

## Context

Large media jobs outlive activities and may be interrupted by process death, network switching,
storage-provider failure or Android background policy.

## Decision

Represent each job/item/output transition durably in Room. Use generation-aware claims,
idempotent transitions, retry boundaries, output journaling and short recovery reconciliation.
Do not model an in-memory coroutine as task truth.

## Consequences

- Recovery is explicit and testable.
- Partial completion is visible instead of being reported as success.
- Database migrations and transition contracts are release-critical.
- Additional persistence complexity is accepted to avoid duplicate or corrupt output.
