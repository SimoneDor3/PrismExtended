# D-016: The account session: encrypted in Prism's database, key in Windows Credential Manager

| Field | Value |
|---|---|
| Status | accepted |
| Date | 2026-12-03 |
| Answers | - |
| Supersedes | - |
| Source | https://github.com/SimoneDor3/PrismExtended/issues/12 |

## Decision

A random key lives in Windows Credential Manager; the session values (cookie, visitor_data, data_sync_id, auth_user) are stored encrypted with it in Prism's database. Name, email and picture are stored plainly (screens show them). Sign-out deletes the Credential Manager key and all seven sign-in values, and, as Android's sign-out does (library.forgetAccount), clears that account's library copy and account-specific Home; the phone and its data are untouched. The F-003 AC-006 test checks that the key is gone and that the cookie value is found nowhere in Prism's data folder, database or WAL.

## Why

Credential Manager holds at most 2,560 bytes per entry (CRED_MAX_CREDENTIAL_BLOB_SIZE) and a YouTube Music cookie header can be larger; encrypting with a deletable key also makes any leftover copy in SQLite's WAL or free pages unreadable after sign-out.

## Consequences

S1.3: core/src/secrets.rs holds the key (keyring/Credential Manager) and encrypts the four values; SQLite keeps secure_delete on; the sign-out test scans the key, the data folder, the db and the WAL.
