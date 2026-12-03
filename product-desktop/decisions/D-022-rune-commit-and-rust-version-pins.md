# D-022: Rune commit and Rust version pins

| Field | Value |
|---|---|
| Status | accepted |
| Date | 2026-12-03 |
| Answers | - |
| Supersedes | - |
| Source | https://github.com/SimoneDor3/PrismExtended/issues/20 |

## Decision

Rune: pin the anomalyco/rune dev tip on the day S0.1 starts, recorded by full hash in Cargo.toml (git rev) and Cargo.lock; if it fails to build or breaks what the research found working, fall back to 054f0738 (the commit the research read). Rust: pin exactly 1.100.1 in the workspace rust-toolchain.toml with clippy and rustfmt components (at or above Rune's own 1.99.1). Bumps of either are deliberate only: at a milestone boundary, or when D-013 needs a newer Rune commit for a fix; each bump is its own commit with every test and every approved render snapshot rerun, and the owner hears about it at the next checkpoint. Refines D-001 (no commit named) and D-004 ('Rust stable').

## Why

Rune is a pre-release on a daily-moving dev branch (054f0738 to 3e160e88 within a day), so an unpinned dependency would change under us; a fresh tip at S0.1 gets the latest fixes once, with a known-read fallback. An exact toolchain keeps builds and render snapshots reproducible.

## Consequences

S0.1 records the Rune hash in a session note and Cargo.toml; rust-toolchain.toml lands in S0.1; upgrades never ride along inside feature slices.
