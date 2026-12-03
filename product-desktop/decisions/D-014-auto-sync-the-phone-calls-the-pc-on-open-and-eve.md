# D-014: Auto-sync: the phone calls the PC, on open and every 5 minutes while Prism runs

| Field | Value |
|---|---|
| Status | accepted |
| Date | 2026-12-03 |
| Answers | - |
| Supersedes | - |
| Source | https://github.com/SimoneDor3/PrismExtended/issues/10 |

## Decision

Refines D-010. In the M6 Android update the phone starts the sync: it finds the paired PC (always listening) and connects; the PC also syncs with the phone whenever the phone is listening ('Available for handoff' on). The phone syncs when Prism opens and every 5 minutes while Prism runs (foreground or playing in the background), with no background job when Prism is closed. Before M6 the PC gets data only through Bring at pairing (Sign the PC in), and the PC says that the phone's changes arrive after the next Prism update on the phone. Both sides show when they last synced: PC in Settings > Devices ('Synced 2 min ago'), phone as one line in the PC's row in its device settings.

## Why

On the phone 'Available for handoff' is off by default (Settings.kt:1676), so a PC-only caller would rarely reach it; the phone already calls TVs. No background job keeps battery cost at zero and matches F-009 AC-002 ('while both run').

## Consequences

S6.5 makes the phone a caller for sync; S6.7 adds the phone's open + 5-minute timer and the last-synced lines; M1-M5 PC shows the 'arrives after the phone update' hint.
