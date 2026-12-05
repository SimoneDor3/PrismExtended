# D-026: The sync bundle v3 format

| Field | Value |
|---|---|
| Status | accepted |
| Date | 2026-12-05 |
| Answers | - |
| Supersedes | - |
| Source | - |

## Decision

Refines D-006, D-015, D-023; S6.1 writes it as the ADR. (1) An item is a kind plus Prism's existing id (YouTube ids; Prism's playlist and folder ids; a show's feed address; 'file:key' for a setting); the phone's own files never travel. (2) Newest-wins applies to a whole playlist or folder, the Home layout as one item, each setting key, and each entry of starred artists, exclusions and dislikes. (3) Change times come from the clock of the device where the change happened; each bundle carries the sender's now, and a skew over 60 s shifts the other side's times by the difference; a future time counts as now; on an exact tie a removal wins, otherwise the higher device id. (4) Tombstones are kept forever. (5) History: each play is an item keyed by song id and play time; Remove from history and an import removed leave a tombstone per play; genres only add. (6) A bundle carries only the changes since the last sync with that peer; the first sync, or an unsure one, sends everything; merges are idempotent. (7) The phone's sync=3 flag announces two-way sync; the manifest says format 3; a higher format is refused with nothing changed, unknown fields are ignored; without sync=3 only today's Bring. (8) The downloads list goes phone to PC in full, and replaces the PC's copy for that phone, with no change times or tombstones. (9) Items made before the update take the time Prism already keeps (likedAt, updatedAt, createdAt, a play's time), else 0, so the first sync acts like Bring for them. (10) What to send is tracked by a per-device change counter and, per peer, the last number sent and confirmed, not by a time.

## Why

Owner said yes to all ten recommendations on 2026-12-05 (wayfinder ticket 'What is the sync bundle v3 format?', SimoneDor3/PrismExtended#27). Reuses Prism's ids and Bring's play matching (BringOver.kt) and PrismLibrary's whole-playlist newest-wins; wall clocks with skew correction stay explainable; tombstones are tiny; a counter can't skip changes when a clock is set back.

## Consequences


