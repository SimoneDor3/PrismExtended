# D-043: The link server starts when Pair opens

| Field | Value |
|---|---|
| Status | accepted |
| Date | 2026-12-08 |
| Answers | - |
| Supersedes | - |
| Source | - |

## Decision

The PC's link server and mDNS advert start the first time Pair opens (when Windows asks about the firewall), then at every start once a phone is paired.

## Why

No firewall question before the owner chooses to pair

## Consequences


