# Prism, the fork

Upstream Prism (Yigder/Prism) for Android and Windows, plus this fork's podcasts: New episodes on Home and the
Podcasts page, and shows to find by chart and genre. Beside it, Prism Desktop in Rust, the owner's own Windows app.

## Milestone: Prism 1.9.0 with the fork's podcasts, on the phone and on Windows

Proof:
- The full Android and Windows suites pass; anything left out is named.
- The owner has the fork's 1.9.0 on the phone and the Windows app on the PC, with New episodes and discovery on both.

## After it: finish Prism Desktop in Rust

It began before upstream had a Windows app. The owner is considering finishing it, to port the Android experience in
Rust and to try this version of Chef. The plan is `product-desktop/build/mvp/plan.md` on `feat/desktop-app`: M0 and M1
are done, M2 (Listen) has begun: the stream and the engine (S2.1), the queue with its radio (S2.2) and the retry (S2.3) are built and reviewed; the palette (S2.4) is built, and the player's screen (S2.5) is next. It lives in `desktop-rust/`, since upstream's own Windows app is in `desktop/`.

## Out for now

New features in the Kotlin Windows app beyond podcasts.

## Run and test

- JDK 17 for `:core` and the Windows app (Gradle toolchain), Android SDK 37.
- Android: `./gradlew testDebugUnitTest`; a copy beside the real app: `./gradlew assembleDebug -PsideBySide`.
- Rust, in `desktop-rust/`: `cargo test --workspace --locked`, `cargo clippy --workspace --all-targets --locked -- -D warnings`.
- Windows: `./gradlew -p desktop :test`, `./gradlew -p desktop run`. `-Pprism.data=<folder>` keeps it off your real data.
- On JDK 21.0.5 the Sing engine's tests crash the test JVM (its old `msvcp140.dll`); `SingEngineTest` and
  `shippedFfmpegTest` need another JDK.

## Deploy

- Android: `.github/workflows/fork-release.yml` on `main`, daily or by hand: merges a new upstream release, tests, signs
  and publishes. A conflict outside `strings.xml` stops it and opens an issue.
- Windows: no fork release yet. Upstream's installer does not have the fork's podcasts.

## What Chef does alone

Branches, builds, tests, reviews, and this repository's issues. The owner decides on pushes, merges to `main`, releases
and anything about the product.
