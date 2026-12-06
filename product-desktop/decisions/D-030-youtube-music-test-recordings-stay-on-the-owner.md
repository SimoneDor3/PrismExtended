# D-030: YouTube Music test recordings stay on the owner's PC

| Field | Value |
|---|---|
| Status | accepted |
| Date | 2026-12-06 |
| Answers | - |
| Supersedes | - |
| Source | - |

## Decision

S0.4 records about 20 responses from the owner's account with a recorder (core/examples/record_ytm.rs) that reads the cookie from the PRISM_YTM_COOKIE environment variable and strips cookies and auth headers from what it saves. The recordings go to desktop/core/tests/fixtures/ytm/, which is gitignored. Tests that read them are #[ignore = "needs local ytm recordings"] and run on the owner's PC with cargo test -- --ignored; CI skips them.

## Why

The repository is public and the recordings hold the owner's real library, history and account name. The owner chose local only over a spare account; the cost is that CI no longer guards the YouTube Music parsing.

## Consequences


