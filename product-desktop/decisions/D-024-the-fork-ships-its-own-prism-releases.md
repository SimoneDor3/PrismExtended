# D-024: The fork ships its own Prism releases

| Field | Value |
|---|---|
| Status | accepted |
| Date | 2026-12-03 |
| Answers | - |
| Supersedes | - |
| Source | https://github.com/SimoneDor3/PrismExtended/issues/24 |

## Decision

The fork publishes fork releases and the owner's phone switches to them once, through the updater's existing signature-change path (backup, uninstall, install, restore). (1) Same applicationId com.prism.music, replacing the upstream build. (2) The app stays named Prism; releases are titled 'Prism <version> (fork)'; versionName is upstream's plus a fifth part counting fork builds (1.8.8.5.1, then 1.8.8.6.1), versionCode is upstream's x 100 + n (7001). (3) A GitHub Actions job checks daily for a new upstream release tag and acts only then; it also has a manual run. (4) It merges the tag into the fork; strings.xml conflicts are settled automatically (upstream's lines first, then the fork's keys, refused on a duplicate key); any other conflict or a test failure, rerun once, means no release and a PR with the merge and the log for the owner. (5) The owner creates a new keystore, stores it base64 with its passwords as Actions secrets, and keeps a backup in a password manager; no agent sees the passwords. (6) Only the updater moves to the fork, via a Gradle property defaulting to Yigder/Prism; models, the Looks gallery and the TV Downloader code stay upstream (Install on TV already serves the phone's own APK). (7) It is built now, before M0, as its own Android PR on the fork, followed by the one-time switch. CP6 is proved on this Prism, which refines D-023's side-by-side Prism Dev.

## Why

Upstream releases every few days and the owner cannot publish there; a fork release is the only way two-way sync reaches the Prism the owner uses without waiting on upstream, and Prism's updater already survives a signature change with the data kept. Pairing does not check signatures or package names, so fork phones still pair with upstream TVs.

## Consequences

A ready-for-agent issue builds the job and the Gradle property; the owner does the keystore and the phone switch; the M6 catch-up becomes the job's normal run; the upstream PR after CP6 stays clean because the fork carries no updater diff.
