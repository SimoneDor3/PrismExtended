# D-012: The PC introduces itself to the phone as a TV, then as a desktop

| Field | Value |
|---|---|
| Status | accepted |
| Date | 2026-12-03 |
| Answers | - |
| Supersedes | - |
| Source | https://github.com/SimoneDor3/PrismExtended/issues/8 |

## Decision

For M1 the PC advertises and handshakes as a TV (tv=1 in mDNS TXT and in Hello/Challenge, part of the key transcript), so today's phone app signs it in and brings history with no Android update. While posing as a TV the PC refuses Follow ('play on the TV') and Remote with a clear message on the phone and in Settings > Devices: playing from the phone on the PC comes in a later version (F-013). The M6 Android update adds a desktop flag (mDNS and handshake, inside the transcript): the phone shows a computer icon, hides Remote and 'play on', and keeps sign-in, Bring and two-way sync; the PC keeps tv=1 as well so older phones still work. The PC appears as 'Prism · <Windows computer name>'; no rename in the MVP.

## Why

The phone only sends sign-in and Bring to paired tv peers (HandoffPeer.kt:290-299); avoiding an Android release before M1 keeps the first milestone independent. The TV side effects (Follow, Remote) are refused, not hidden, until the M6 update.

## Consequences

S0.5/S1.2 advertise tv=1 and answer Follow/Remote with Denied; S6.5 adds the desktop flag on both sides; the M6 Android update must keep TV Bring working.
