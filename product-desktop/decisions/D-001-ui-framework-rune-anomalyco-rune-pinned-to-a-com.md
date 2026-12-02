# D-001: UI framework: Rune (anomalyco/rune), pinned to a commit

| Field | Value |
|---|---|
| Status | accepted |
| Date | 2026-12-02 |
| Answers | Q-001 |
| Supersedes | - |
| Source | owner, 2026-12-02 |

## Decision

Prism Desktop's UI is built with Rune (github.com/anomalyco/rune), a pre-release native GPU-rendered Rust UI framework. Depend on it by git rev of its dev branch, with the [patch.crates-io] entries at the same rev in the workspace root; bump the rev deliberately and re-check after each bump.

## Why

Owner's choice. Rust, Windows/macOS/Linux, MIT (compatible with GPL-3.0-or-later), and headless rendering lets agents check every screen as a PNG. Accepted risk: pre-release (created 2026-10-22), no published version, no Material kit, so Prism's look is rebuilt by hand. Source: github.com/anomalyco/rune README, read 2026-12-02.

## Consequences


