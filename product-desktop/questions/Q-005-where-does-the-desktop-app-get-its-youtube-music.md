# Q-005: Where does the desktop app get its YouTube Music content country?

| Field | Value |
|---|---|
| Status | open |
| Topic | sync |
| Blocking | no |
| Raised | 2026-12-07 |
| Answered by | - |

## Context

Android picks the content country from a content-country setting, then the device country, then US. The desktop port (S0.4, ytm::Locale) takes hl and gl only. Options: the phone's setting arrives with the bring/sync prefs (S1.4/S6), a desktop setting, or Windows' region. Not blocking: S0.4 uses the values it is given; S1.3 builds the session.

## Options

-

## Notes
