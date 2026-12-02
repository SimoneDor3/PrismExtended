# D-004: Rest of the stack: Rust stable, tokio, rusqlite, desktop/ workspace

| Field | Value |
|---|---|
| Status | accepted |
| Date | 2026-12-02 |
| Answers | - |
| Supersedes | - |
| Source | owner, 2026-12-02 |

## Decision

Rust stable; tokio for async; SQLite via rusqlite for local data (library, history, downloads); tests with cargo test plus Rune headless PNG renders; cargo clippy and rustfmt; code in a desktop/ Cargo workspace in this repository, next to the Android app.

## Why

Owner's choice. ytmapi-rs needs tokio; Android already stores its data in SQLite (Room), which keeps sync (Q-002) simpler; one repository keeps the two apps and their sync formats in step.

## Consequences


