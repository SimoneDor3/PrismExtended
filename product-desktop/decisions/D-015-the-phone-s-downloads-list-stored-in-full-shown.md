# D-015: The phone's downloads list: stored in full, shown as a count until F-010

| Field | Value |
|---|---|
| Status | accepted |
| Date | 2026-12-03 |
| Answers | - |
| Supersedes | - |
| Source | https://github.com/SimoneDor3/PrismExtended/issues/11 |

## Decision

The PC stores the phone's full downloads list (what F-009 AC-005's sync test checks) but in the MVP shows only a count on the approved screens: the 'Downloads list' line with its count on first sync, and one line in Settings > Devices ('124 downloads on Pixel 9'). The full list page arrives with F-010 in the Downloads place D-007 keeps for it; no design reopen. The list syncs one way only, phone to PC, until F-010. Removals on the phone leave the PC's list at the next sync under D-006 (newest change wins), so the list mirrors the phone.

## Why

AC-005 is verified by a sync test, not a screen; no approved screen shows the list and the design is locked; the PC cannot download in the MVP, so it has nothing to send back.

## Consequences

S6.6 stores the list with tombstones and renders the count on first sync and Devices; F-010 builds the list page and two-way downloads on this data.
