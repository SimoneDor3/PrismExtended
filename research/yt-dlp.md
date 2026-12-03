# Research: yt-dlp JavaScript runtime, speed and updates (ticket #4)

Researched 2026-12-03 against yt-dlp stable **2026.11.23** (published 2026-11-23). Feeds spike S0.3, F-005 AC-001 (sound within 3 s), plan open point 8.

## Short answer

- **A JS runtime is required for full YouTube support, but not for the one thing Prism needs on the happy path.** yt-dlp README: `yt-dlp-ejs` is "Required for full YouTube support" and "a JavaScript runtime/engine like deno (recommended), node.js, bun, or QuickJS is also required to run yt-dlp-ejs".
- **Measured here with no runtime installed:** `-g -f bestaudio` on a music.youtube.com id succeeded (exit 0, itag 251 opus). yt-dlp only printed a warning: "YouTube extraction without a JS runtime has been deprecated, and some formats may be missing". It used the `visionos` client and an m3u8 manifest. This is a degraded mode that yt-dlp says it is deprecating, so plan for a runtime.
- **Supported runtimes** (wiki EJS): Deno >= 2.3.0 (recommended, only one enabled by default), Node >= 22.0.0, QuickJS / QuickJS-NG (QuickJS >= 2023-12-9; builds older than 2025-4-26 / NG older than 0.12.0 can take minutes), Bun (deprecated, <= 1.3.14).
- **Size on Windows x64:** `yt-dlp.exe` 23.6 MB; Deno 2.9.8 `deno.exe` **98.1 MB** unpacked (42.9 MB zip); QuickJS-NG 0.18.0 `qjs-windows-x86_64.exe` **1.87 MB**.
- **Time id to audio URL (one sample, this machine, Windows 11):** 3.9 to 4.4 s per call, of which about **2.1 to 2.3 s is just starting `yt-dlp.exe --version`** (PyInstaller one-file unpack). Stream URLs live about **6 h**.
- **Self-update:** `yt-dlp -U` works for the one-file release binaries; it verifies SHA-256 against the release's `SHA2-256SUMS`. Releases are GPG-signed (checksum files), but the updater does not check the GPG signature.

## 1. Does it need a JS runtime?

| Claim | Source |
|---|---|
| EJS (AST-based challenge solver) replaced the old JSInterp/PhantomJS approach for YouTube; it runs on an external JS runtime. | https://github.com/yt-dlp/yt-dlp/wiki/EJS |
| Announcement: "you'll need to have Deno (or another supported JavaScript runtime) installed to keep YouTube downloads working as normal". Without it, "some formats" (e.g. `web_safari` m3u8) still work "for at least a little while longer". The requirement applies to YouTube only. | https://github.com/yt-dlp/yt-dlp/issues/14404 |
| Official `yt-dlp.exe` and the zipimport binary bundle `yt-dlp-ejs` (the solver scripts), so only the runtime itself must be supplied. Bundled in this build: `yt_dlp_ejs-0.8.0`. | EJS wiki; `-v` output below |
| Only `deno` is enabled by default; others need `--js-runtimes node|quickjs|bun[:PATH]`. Priority order deno, node, quickjs, bun. Runtime must be on PATH or in the same folder as `yt-dlp.exe` (Windows), or given as `--js-runtimes deno:/path`. | README `--js-runtimes`; EJS wiki |
| YouTube extractor-arg `player_client`: default `tv_samsung,visionos,web`; "If no JavaScript runtime/engine is available, then `web` and `tv_samsung` are omitted". `web_music` is only added for music.youtube.com when logged-in cookies are passed, and "requires a `po_token`". | README, YouTube section |
| Deno runs the solver with no file-system or network permission; Node only partly restricted; Bun unrestricted; QuickJS needs temp files per run (theoretical TOCTOU, per wiki). | EJS wiki |

Measured (`yt-dlp.exe -v`, no runtime on PATH): `JS runtimes: none`, `JS Challenge Providers: bun/deno/node/quickjs (unavailable)`, "Downloading visionos player API JSON", "Downloading m3u8 information", format 251 selected.

Not measured (not authorised to run downloaded third-party executables): timing with Deno, QuickJS or Node enabled. Solving the player JS adds work per new player version; yt-dlp caches results in its cache dir, so a long-lived `--cache-dir` should help, but that is untested.

## 2. Bundle size (Windows x64)

- yt-dlp release 2026.11.23, GitHub API asset list: `yt-dlp.exe` 23,627,865 B (onefile, auto-updates); `yt-dlp_win.zip` 23.9 MB (unpackaged onedir, "no auto-update"); `yt-dlp_x86.exe` 18.7 MB. https://github.com/yt-dlp/yt-dlp/releases/tag/2026.11.23
- Deno v2.9.8 (2026-10-21): `deno-x86_64-pc-windows-msvc.zip` 42,917,472 B; extracted `deno.exe` 98,081,568 B (checked by extracting). The wiki says to take `deno`, not `denort`. https://github.com/denoland/deno/releases/tag/v2.9.8
- QuickJS-NG v0.18.0 (2026-11-01): `qjs-windows-x86_64.exe` 1,873,152 B. https://github.com/quickjs-ng/quickjs/releases/tag/v0.18.0
- So the plan's "+40 to 80 MB" for Deno is low for the installed size: **about +98 MB on disk (+43 MB if shipped zipped in an installer)**. QuickJS-NG is about +2 MB but is the slowest option on old builds and the least sandboxed in terms of temp files; its speed on current YouTube players is untested here.

## 3. Time from id to audio URL

Command (arguments passed directly, no shell interpolation of input): `yt-dlp.exe --no-cache-dir -g -f bestaudio https://music.youtube.com/watch?v=dQw4w9WgXcQ`, three runs, no JS runtime:

| Run | Wall time |
|---|---|
| 1 | 4.41 s |
| 2 | 3.88 s |
| 3 | 3.87 s |

`yt-dlp.exe --version` alone: 2.02, 2.35, 2.10 s. So roughly half of each call is process start (PyInstaller one-file self-extraction plus, likely, antivirus scanning), the other half is network (watch page, player API JSON, m3u8). Single machine, single network, `--no-cache-dir`, n=3: indicative only.

What slows it (from the debug log and docs): process start; fetching the watch page; the player API call; for the `web` client, downloading and solving player JS (needs the runtime); cold cache.

Impact on AC-001 (3 s to sound): **a cold `yt-dlp.exe` spawn alone busts the budget** (about 4 s before mpv even opens the stream). Options, all untested here:
1. Use the unpackaged `yt-dlp_win.zip` (onedir) to remove the unpack cost; it has no `-U`, so the app must update it by replacing the folder.
2. Pre-resolve the next songs and cache URLs (the plan already proposes this), so only a cold first click pays.
3. Keep a warm yt-dlp process, or call the YouTube InnerTube player API directly from Rust for the hot path and use yt-dlp as fallback.

## 4. Stream URL lifetime

Measured: the URL's `expire=` parameter was about **21,592 s (6 h)** after the request, all three runs (itag 251; the request used the `visionos` client per the log). yt-dlp's own metadata uses the same `expire` value. A cache should expire entries earlier than `expire` (for example 1 h margin) and drop an entry on a 403 from mpv. Lifetime differs per client, so read `expire` from the URL rather than hard-coding 6 h. Not verified: whether googlevideo enforces an IP match on the URL (known to be client-IP bound in practice, not checked in a primary source).

## 5. Self-update and verification

- `yt-dlp -U` updates release binaries; "a release binary will only update to its current channel". `--update-to [CHANNEL@]TAG` switches channel or pins/downgrades. Channels: `stable` (default, roughly monthly, "often stale and prone to external breakage"), `nightly` (published most days, "recommended channel for regular users"), `master`. README UPDATE section.
- Cadence (GitHub API): stable releases 2026-06-09, 07-04, 08-19, 10-21, 10-26, 11-23; nightly latest `2026.12.02.233149` (published 2026-12-02). Gaps between stable releases are 1 to 2 months, so a weekly check on `stable` can lag behind YouTube breakage; `nightly` (`yt-dlp/yt-dlp-nightly-builds`) is what the maintainers recommend.
- The updater (source `yt_dlp/update.py`) downloads `_update_spec` (version locks per OS), downloads the `SHA2-256SUMS` file from the same release, and compares the SHA-256 of the new executable before replacing it (renames the old file aside). If the checksum file is missing it only warns and skips verification. `--update-to owner/repo` has "no verification done for binaries from different repositories".
- Onedir/unpackaged zips (`yt-dlp_win.zip`) are "no auto-update". `-U` only applies to the single-file `yt-dlp.exe`. The updater needs to write next to the exe, so an install in Program Files would need elevation; a per-user data folder avoids that.
- **Signatures:** each release publishes `SHA2-256SUMS`, `SHA2-512SUMS` and `.sig` GPG signatures of those files, and a public key at https://github.com/yt-dlp/yt-dlp/blob/master/public.key (README "Release files"). Verified here: `gpg --verify SHA2-256SUMS.sig SHA2-256SUMS` gave "Good signature" from "Simon Sawicki (yt-dlp signing key)", key `AC0C BBE6 848D 6A87 3464 AF4E 57CF 6593 3B5A 7581`, and the downloaded `yt-dlp.exe` SHA-256 `622ed48023cac1daa52a3bf3a6ac38f03514de214b5f0fa069389fd0f6d17e5c` matched the sums file. The `.exe` itself is not Authenticode-signed as far as this research shows (not checked with `Get-AuthenticodeSignature`). Windows SmartScreen may warn on first run.
- For Prism: `fetch-deps.ps1` can pin the key fingerprint and verify the `.sig` (needs GnuPG or an OpenPGP crate), or at minimum pin a SHA-256 per pinned version. The built-in `-U` gives only SHA-256 from the same GitHub release, with no GPG check.

## 6. What this means for the plan

- S0.3: measure Deno, QuickJS-NG and Node-enabled times (not done here); measure the onedir build's start cost.
- Plan open point 8: ship yt-dlp; ship Deno (about +98 MB on disk) or QuickJS-NG (+2 MB) only if the no-runtime mode proves unreliable for YouTube Music; offer the `nightly` channel; show the version in Settings.
- Disable the second yt-dlp call in mpv (`ytdl=no`), as the plan already says.
