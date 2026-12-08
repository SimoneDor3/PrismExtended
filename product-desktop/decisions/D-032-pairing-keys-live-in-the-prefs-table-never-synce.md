# D-032: Pairing keys live in the prefs table, never synced

| Field | Value |
|---|---|
| Status | accepted |
| Date | 2026-12-08 |
| Answers | - |
| Supersedes | - |
| Source | - |

## Decision

The PC keeps paired-phone keys in prefs, store connect_handoff (me, k:<device>, n:<device>), as Android does; S6.2's sync allowlist never includes connect_handoff and has a test for it

## Why

Android parity, no schema change now; the risk is covered by a sync rule and a test

## Consequences


