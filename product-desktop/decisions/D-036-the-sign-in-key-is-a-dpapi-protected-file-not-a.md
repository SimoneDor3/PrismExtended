# D-036: The sign-in key is a DPAPI-protected file, not a Credential Manager entry

| Field | Value |
|---|---|
| Status | accepted |
| Date | 2026-12-08 |
| Answers | - |
| Supersedes | - |
| Source | - |

## Decision

Supersedes the Credential Manager part of D-016: the random session key is protected with Windows DPAPI (CryptProtectData, current user) and kept as a small file in Prism's data folder; the session stays sealed with it in the database. Sign-out deletes the file and the sealed session. Everything else in D-016 stands.

## Why

Credential Manager fails when the user's store is full (the owner's PC: 263 leaked Xbox XblGrts tokens, CredWriteW error 8); DPAPI is what Credential Manager uses inside, gives the same per-user protection and has no store limit

## Consequences


