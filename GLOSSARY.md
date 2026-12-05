# Prism

Prism is an Android music app; this repository is a fork of upstream Yigder/Prism that adds Prism Desktop, a companion app for the PC.

## Language

### Releases

**Upstream release**:
A Prism build published by Yigder/Prism.
_Avoid_: official release, normal Prism update

**Fork release**:
A Prism build published by this fork: an upstream release plus the fork's own changes, signed with the fork's key, numbered with a fifth part (`1.8.8.5.1`).
_Avoid_: custom build, Prism Extended

**Prism Dev**:
A side-by-side test copy of Prism, installed next to the real one with its own data and no updates.
_Avoid_: dev build, test release

**Catch-up**:
Merging upstream's main into the fork's main, as its own pull request with the tests green.
_Avoid_: sync (that word belongs to phone–PC sync), rebase

### Devices

**Capability flag**:
What a peer announces in the Handoff handshake to say it supports a feature, such as `sync=3` for two-way sync; decided instead of comparing version numbers.
_Avoid_: version check, min version

### Sync

**Sync bundle**:
What one device sends another in a two-way sync: its changes since the last sync with that device, each with its change time; the first sync sends everything.
_Avoid_: backup, Bring (Bring is the one-way phone-to-TV transfer)

**Change time**:
When an item was last added, edited or removed, by the clock of the device where it happened; the newer change time wins.
_Avoid_: timestamp, updatedAt

**Tombstone**:
The record that an item was removed, kept so the removal reaches the other device; never deleted.
_Avoid_: deletion flag, soft delete

**Device-only setting**:
A setting that never leaves the device it was set on, because it depends on that device: its screen, its network, its hardware or its files. Every other setting syncs.
_Avoid_: local setting (local means the listener's own song files), private setting

### Testing

**Parity fixture**:
A shared test case, made by running Android's own code on fixed inputs (a history, a date, a time zone), that Prism Desktop must reproduce: exactly for mixes and radio, by the same rules for shuffle.
_Avoid_: golden file, snapshot
