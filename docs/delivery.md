# Delivery

How Prism is checked and released today. "Missing" lists what is not there yet.

## Check

There is no single `check` command yet. By part:

| Part | Command | Runs in CI |
|---|---|---|
| Prism Desktop, in `desktop-rust/` | `cargo fmt --all --check`, `cargo clippy --workspace --all-targets --locked -- -D warnings`, `cargo test --workspace --locked` | `desktop.yml`: pushes to `main` and `feat/desktop-app`, and pull requests, that touch it |
| Android | `./gradlew testDebugUnitTest` | only inside the fork release |
| Upstream's Windows app | `./gradlew -p desktop :test` | no |
| Release scripts | `python -m unittest discover tools/fork-release` | only inside the fork release |

`codeql.yml` compiles the Android app and scans it, on `main`, pull requests to it, and weekly.

- The player's tests need `desktop-rust/scripts/fetch-deps.ps1` run once.
- Tests that go to YouTube or need the owner's recordings are `#[ignore]`: run by hand.
- Run the Android and Windows suites one after the other: side by side, timing tests fail.
- On JDK 21.0.5 the Sing engine's tests crash the test JVM (`SingEngineTest`, `shippedFfmpegTest`).

## Environments

Local, and the CI run. No server. "Production" is a published release on people's own devices.

## Release

- **Android:** `fork-release.yml`, daily or by hand, on `main`. It merges a new upstream release, tests, signs with the fork's key and publishes `v<upstream>.<n>` on GitHub. The signing secrets are in GitHub's settings.
- **When it stops** (a conflict, or tests that fail twice) it publishes nothing and pushes the merge to `catch-up/<tag>`, with a pull request or an issue. **That branch holds conflict markers, though GitHub shows it as mergeable: never merge it as it is.** Each daily run overwrites the branch, so settle the conflicts on another one.
- **Prism Desktop and upstream's Windows app:** no fork release.

## Way back

Not tried yet. Android does not install an older version over a newer one, so the way back is a new, higher release: revert on `main`, then run the workflow with "again".

## Missing, riskiest first

1. Nothing stops a bad merge: `main` is unprotected, and no check looks for conflict markers.
2. A pull request that changes Kotlin runs no tests.
3. No one `check` command.
4. The release workflow says "success" when it stopped, and opens an issue each day for the same conflict.
