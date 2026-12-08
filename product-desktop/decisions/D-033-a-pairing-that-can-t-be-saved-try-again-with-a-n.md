# D-033: A pairing that can't be saved: try again with a new code

| Field | Value |
|---|---|
| Status | accepted |
| Date | 2026-12-08 |
| Answers | Q-006 |
| Supersedes | - |
| Source | - |

## Decision

When the PC cannot store a pairing after the code matched, the phone reads "Couldn't save the pairing. Try again." (reason::COULDNT_SAVE), the PC goes back to Waiting with a new code, and Peer::request returns failed(COULDNT_SAVE). No new Pair screen state.

## Why

Rare failure; retyping a fresh code is the simplest recovery and needs no new design

## Consequences


