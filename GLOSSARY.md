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
