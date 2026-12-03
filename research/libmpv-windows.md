# libmpv on Windows (MSVC): linking, licence, filters, crossfade

Resolves wayfinder ticket #6, feeding spike S0.3. Researched 2026-12-03.
Legend: **[V]** verified against a primary source or by inspecting the real artefacts (URL or method given); **[U]** unverified, to be checked in S0.3.

## Short answer

- **Crate:** `libmpv2` **7.0.1** (published 2026-11-07, LGPL-2.1, edition 2024 so Rust >= 1.85) on top of `libmpv2-sys` **4.0.1**. Maintained fork at `kohsine/libmpv-rs`; the older `libmpv`/`libmpv-sys` crates (ParadoxSpiral) were last published in 2020 and are dead.
- **DLL:** the `mpv-dev-*` archive from **zhongfly/mpv-winbuild** (daily, has an LGPL variant and a `sha256.txt`) or shinchiro/mpv-winbuild-cmake. The file is called **`libmpv-2.dll`**, not `mpv-2.dll`. The archive has **no `mpv.def` and no MSVC `.lib`**; it has only a MinGW `libmpv.dll.a`. So we generate `mpv.def` from the DLL's export table and run `lib.exe /def`.
- **Link:** `libmpv2-sys` only emits `cargo:rustc-link-lib=mpv` (needs `mpv.lib`); it emits **no search path**, so our own `build.rs` (or `.cargo/config.toml`) must add `rustc-link-search`.
- **Licence:** Prism is GPL-3.0; mpv is GPLv2+ by default, so the default (GPL) build is fine to bundle. The LGPL build also works but has **no rubberband**; we do not need rubberband anyway.
- **Filters:** `equalizer`, `lowshelf`, `highshelf`, `highpass`/`lowpass`, `silenceremove`, `volume` are all in the real DLLs. Speed and pitch need no filter work: set the `speed` and `pitch` properties and mpv inserts its built-in `scaletempo2`. Ramps: drive `volume-gain` (dB) or `volume` from a timer.
- **Crossfade:** mpv has no cross-file crossfade; two `Mpv` handles with opposing volume ramps is the right way. Gapless mode is for no-overlap joins only.

## 1. Crate and API version

| Fact | Source |
|---|---|
| `libmpv2` max version 7.0.1, created 2026-11-07; 7.0.0 (2026-10-30), 6.0.x (Oct 2026 / May 2026), 5.0.x (2025). Licence LGPL-2.1. Repo `github.com/kohsine/libmpv-rs`. **[V]** | https://crates.io/api/v1/crates/libmpv2 |
| `libmpv2-sys` 4.0.1 (2025-12-29), pregenerated bindings by default, `use-bindgen` feature optional (bindgen 0.72.1). **[V]** | https://crates.io/api/v1/crates/libmpv2-sys , https://github.com/kohsine/libmpv-rs/blob/master/libmpv-sys/Cargo.toml |
| `libmpv-sys` 3.1.0 last published 2020-07-22; `libmpv` 2.0.1 2020-09-29 (ParadoxSpiral). Stale. **[V]** | https://crates.io/api/v1/crates/libmpv-sys , https://crates.io/api/v1/crates/libmpv |
| Bundled header: `MPV_CLIENT_API_VERSION = MPV_MAKE_VERSION(2, 5)`; README says libmpv 2.0 (mpv 0.35) is the minimum. **[V]** | https://github.com/kohsine/libmpv-rs/blob/master/libmpv-sys/include/client.h and README |
| Current Windows builds ship client API **2.7**; the client API is additive within major 2, so 2.5 bindings run against a 2.7 DLL. (The additive rule is mpv's stated policy; not tested here.) 2.7 **[V]** from `include/mpv/client.h` in the archive; compatibility **[U]** | archive below |
| `libmpv2` crate features: `render` (default), `build_libmpv`. API used by us: `Mpv::new`, `set_option`, `set_property`, `get_property`, `command(name, &[&str])`, event context. **[V]** | https://github.com/kohsine/libmpv-rs/blob/master/Cargo.toml , `src/mpv.rs` |
| Edition 2024 in `libmpv2` 7.0.1, so the toolchain must be Rust 1.85 or newer. **[V]** | Cargo.toml above |

Recommendation: depend on `libmpv2 = { version = "7.0.1", default-features = false }` (we play audio only; the `render` feature is for OpenGL video). **[U]** that `default-features = false` compiles cleanly; check in S0.3. Pin the exact version: the crate's major version moved from 5 to 7 within six months.

## 2. Where mpv DLL comes from

mpv.io lists Windows builds as unofficial third-party (shinchiro is the first listed). https://mpv.io/installation/ **[V]**

Latest releases seen 2026-12-03 **[V]** via `gh api repos/<r>/releases/latest`:

| Source | Tag | x86_64 dev assets |
|---|---|---|
| zhongfly/mpv-winbuild | `2026-12-03-6a98198312` (daily) | `mpv-dev-x86_64-20261203-git-6a98198312.7z` (33 MB, GPL), `mpv-dev-lgpl-x86_64-...7z` (29 MB, LGPL), plus `-v3` variants (Haswell and newer only), `sha256.txt` |
| shinchiro/mpv-winbuild-cmake | `20261111` | `mpv-dev-x86_64-20261111-git-bcde6b93cc.7z` (32 MB), `-v3`; no LGPL variant |

Contents of the dev archive (extracted and listed by me) **[V]**: `include/mpv/{client,render,render_gl,stream_cb}.h`, `libmpv.dll.a`, `libmpv-2.dll`. Nothing else. DLL sizes: 123 MB (zhongfly GPL), 102 MB (zhongfly LGPL), 122 MB (shinchiro). It is large because FFmpeg, libass, lua, etc. are statically inside. Use the plain x86_64 build, not `-v3`, unless we want to exclude pre-2013 CPUs.

SHA-256 of the archives I inspected (from zhongfly `sha256.txt`, matched locally): LGPL `f49cbdb0...e9b435`, GPL `6d1d1b7c...3ce05`. `scripts/fetch-deps.ps1` should pin the tag and verify the hash. **[V]**

## 3. Making the import library (MSVC)

Because the archive has no `.def`/`.lib`, generate them. **[V]** that the DLL exports 54 `mpv_*` functions including `mpv_client_api_version`, `mpv_command_node`, `mpv_render_context_create` (parsed from the PE export table of the real DLL; the table also lists ~150 unrelated `Java_java_awt_*` symbols from libbluray, which are harmless but should be filtered).

```bat
:: from a "x64 Native Tools Command Prompt for VS" (lib.exe on PATH)
:: mpv.def, filtered to mpv_* so the import lib stays clean:
::   LIBRARY libmpv-2.dll
::   EXPORTS
::   mpv_client_api_version
::   ...
lib.exe /def:mpv.def /machine:x64 /out:mpv.lib
```

- Easiest to produce `mpv.def` in `fetch-deps.ps1` with a tiny PE-export reader, or `dumpbin /exports libmpv-2.dll` and keep the `mpv_` lines (the classic recipe). The `LIBRARY` line **must** be `libmpv-2.dll` (the real file name) or the exe will look for the wrong DLL at run time. **[V]** for the name; running `lib.exe` was not possible here (no MSVC on this machine), **[U]** for the exact lib.exe output.
- Alternatives: `llvm-dlltool -m i386:x86-64 -d mpv.def -l mpv.lib`, or try linking the shipped MinGW `libmpv.dll.a` directly (link.exe often accepts GNU import libs; **[U]**).
- Rust side: `libmpv2-sys` 4.0.1 does `println!("cargo:rustc-link-lib=mpv")` and nothing else, so `mpv.lib` must be on the linker path. **[V]** (`libmpv-sys/build.rs`). Two options:
  1. Our core crate's `build.rs`: `println!("cargo:rustc-link-search=native={}", dir)` where `dir` is `third_party/mpv/x64` (or `MPV_DIR` env).
  2. `libmpv2`'s `build_libmpv` feature, which on Windows just adds `link-search=$MPV_SOURCE/64/` (expects `mpv.lib` there). **[V]** (`build.rs` in the crate root). This works, but the folder name `64` and the env var are a coupling we do not need.
- At run time `libmpv-2.dll` must sit next to the exe (or on PATH). The dll name is loaded by the import library, so ship it in the install folder. **[V]** by how import libs work; **[U]** by test.
- Take the import-library inputs and the runtime DLL from the same release tag.

## 4. Licence for bundling into a GPL-3.0 app

- Prism's LICENSE is GPL v3 (`LICENSE`, first lines). **[V]**
- mpv: "licensed under the GPL version 2 or later by default ... LGPL v2.1+ if built without GPL-only files (`-Dgpl=false`)", with the caveat that the switch does not by itself create an LGPL grant. https://github.com/mpv-player/mpv/blob/master/Copyright **[V]**
- Inspecting the DLLs: the zhongfly LGPL build contains the strings `-Dgpl=false` and `-Drubberband=disabled`; the zhongfly GPL and shinchiro builds contain `-Drubberband=enabled` and the RubberBandStretcher symbols. **[V]** (string search in the binaries)
- Consequence: bundling the default **GPL** build in a GPL-3.0-or-later app is consistent (GPLv2+ code may be combined under GPLv3). Obligations (not legal advice): ship the licence texts, and make the corresponding source of the bundled mpv and its statically linked libraries available (a pointer to the exact release tag we pinned, since zhongfly/shinchiro publish the build recipes and source, plus our own repo). **[U]**, that is my reading of the GPL, not a verified legal opinion; whether FFmpeg in the build is GPLv2 or v3 was not checked.
- The **LGPL** build is the safer fallback if the project ever stops being GPL: dynamic loading of a DLL is fine under LGPL and we do not modify it. It lacks rubberband; speed/pitch still work through scaletempo2 (section 5).
- Recommended: GPL x86_64 build from zhongfly, pinned tag plus sha256.

## 5. Filters through libmpv

Mechanics (mpv manual) **[V]**:
- `--af` chain, `lavfi=[graph]` wraps any libavfilter graph, `af-add/af-pre/af-clr`. https://github.com/mpv-player/mpv/blob/master/DOCS/man/af.rst
- Labels: `af-add=@label:filter...`. `af-command <label> <command> <argument> [<target>]` sends a libavfilter command; **"currently, this only works with the lavfi filter"**; `<target>` selects a filter instance inside a lavfi chain. https://github.com/mpv-player/mpv/blob/master/DOCS/man/input.rst (`vf-command`, `af-command`)
- Speed and pitch: `--speed` and `--pitch` properties; `--audio-pitch-correction=yes` is the default and inserts `scaletempo2` automatically; **pitch also inserts scaletempo2**, with a range limited by its `min-speed`/`max-speed` (min 0.25 gives a max pitch factor of 4). https://github.com/mpv-player/mpv/blob/master/DOCS/man/options.rst
- The `rubberband` filter exists in mpv (`pitch-scale`, `engine=faster|finer`, `af-command set-pitch` / `multiply-pitch`) but it is only a replacement for scaletempo2 and is **absent from the LGPL build**. So: do not depend on it.

Real DLL support **[V]** (strings in `libmpv-2.dll` of both builds): `equalizer`, `anequalizer`, `lowshelf`, `highshelf`, `highpass`, `lowpass`, `silenceremove`, `acrossfade`, `loudnorm`, `dynaudnorm`, `volume`, `scaletempo2`.

### Mapping from `ParametricEq.kt` (EqFilter / EqProfile) **[U]** for numeric parity

FFmpeg doc for these filters: https://ffmpeg.org/ffmpeg-filters.html (sections `equalizer` 8.87, `highpass`, `lowpass`, `treble, highshelf`, `volume` 8.120) **[V]** for option names (`frequency|f`, `width_type|t` with `q`, `width|w`, `gain|g`, `mix`, `transform`; equalizer is a "two-pole peaking" filter, and `commands` sections exist).

| Kotlin type | lavfi |
|---|---|
| preamp dB | `volume=<preamp>dB` (volume's `volume` option accepts dB) first in the chain |
| `PEAK` (hz, gain, q) | `equalizer=f=<hz>:t=q:w=<q>:g=<gain>` |
| `LOW_SHELF` | `lowshelf=f=<hz>:t=q:w=<q>:g=<gain>` |
| `HIGH_SHELF` | `highshelf=f=<hz>:t=q:w=<q>:g=<gain>` |
| `LOW_PASS` | `lowpass=f=<hz>:t=q:w=<q>` |
| `HIGH_PASS` | `highpass=f=<hz>:t=q:w=<q>` |

Example: `--af=@eq:lavfi=[volume=-6.2dB,equalizer=f=105:t=q:w=0.7:g=2.5,highshelf=f=8000:t=q:w=0.7:g=-3]`.

Notes:
- Both the Kotlin `Biquad` and these libavfilter filters are RBJ cookbook biquads, so curves should match. Whether FFmpeg's shelf "Q" uses the same slope relation as `Biquad` (`s = 2*sqrt(A)*alpha`) is **[U]**. S0.3 should compare `Biquad.responseDb` against a rendered sine sweep at 3 to 4 frequencies.
- Android skips bands at or above `0.49 * rate`; with mpv we know only the output rate at run time, so either filter those bands in Rust using the same rule or pin `--audio-samplerate=48000`.
- "strength" (0 to 1) scales gains: rebuild the string with scaled gains and set it as a whole (`af` property set, causes a short rebuild; may click, **[U]**), or keep one band per labelled lavfi instance and send `af-command` `gain` to each (the `equalizer` filter has a Commands section; exact command name `gain` **[U]**).

### Other Sound options

| Option (AC-006/007) | mpv mechanism |
|---|---|
| Speed | `speed` property (0.01 to 100) **[V]** |
| Pitch | `pitch` property, via scaletempo2 **[V]** |
| Skip silence (episodes) | `lavfi=[silenceremove=stop_periods=-1:stop_duration=0.4:stop_threshold=-50dB]`; options `stop_periods` (negative = remove silences in the middle), `stop_duration`, `stop_threshold` **[V]** in the FFmpeg doc. It shortens the stream; whether mpv's `time-pos`/`duration` stay sensible (`fix-pts`) **[U]**, test with an episode. |
| Normalisation | `--replaygain=track|album`, `--replaygain-preamp`, `--volume-gain` (dB, range -96 to +12 by default) **[V]** options.rst. YouTube streams carry no ReplayGain tags; a gain from YouTube's own loudness metadata or from `loudnorm`/`dynaudnorm` is **[U]** and is a design choice for the Sound-options slice. Per-album gain only has meaning for local files with tags. |
| Pause fade, sleep-timer fade, crossfade ramps | drive `volume-gain` (dB; precise and applied on top of other settings) or `volume` (0 to 100, software mixer) from a tokio interval of 20 to 50 ms **[V]** property names. Alternative: a labelled `volume` filter with `af-command <label> volume <v>`, **[U]** (the `volume` filter is documented with `eval=once` re-evaluated on a `volume` command). Prefer the properties: no filter rebuild, thread-safe from Rust. |

## 6. Crossfade: two handles?

- mpv has **no** cross-file crossfade. A search of `af.rst`, `options.rst` and `input.rst` in mpv master finds no "crossfade" or "acrossfade". **[V]**
- Gapless: `--gapless-audio=no|yes|weak` (default `weak`) keeps the audio device open for consecutive files so there is no gap, but the files play one after the other, with no overlap. The `yes` mode resamples the following files to the first file's format. https://github.com/mpv-player/mpv/blob/master/DOCS/man/options.rst **[V]**
- `acrossfade` is in the DLL **[V]** but needs two simultaneous audio inputs; the only multi-input route is `--lavfi-complex` with `aidN` labels, which are tracks of one loaded file/`--audio-files` set, and one `ao` label (options.rst, `--lavfi-complex`). Using it for two independent songs that each stream from separate yt-dlp URLs, with seeking and queue changes, would be fragile. **[V]** for the documented model, the fragility is judgement.
- Therefore: **two `Mpv` handles** (A current, B next), `video=no`, `ytdl=no`, `idle=yes`; start B paused at the crossfade point, ramp A's `volume-gain` down and B's up, then swap roles. Each handle opens its own audio output; on Windows this relies on WASAPI shared mode (the default; `--audio-exclusive` is off by default) so two streams mix in the OS mixer. **[U]**: confirm no device contention and measure the start latency of B in S0.3; keep B pre-loaded and paused (`pause=yes`, `loadfile` ahead of time) so start is instant.
- Crossfade curve: compute in Rust in dB or linear power (equal-power) and write `volume-gain` / `volume`. This keeps the Sound option "crossfade and curve" fully in our code. **[V]** as design; no mpv support needed.
- With crossfade off, use one handle and `playlist-append` for gapless between songs.

## 7. S0.3 checklist (what is still to be proved by running)

1. Generate `mpv.def`, run `lib.exe`, link a hello-world `libmpv2` binary on x86_64-pc-windows-msvc; play a local `.opus` with `ao=null` and with `ao=wasapi`.
2. `default-features = false` build; confirm the API version at run time (`mpv_client_api_version()`) is >= 2.5.
3. Biquad parity: `ParametricEq.kt` responses versus `equalizer`/`lowshelf`/`highshelf` on a sweep; click test for live `af` changes.
4. Two-handle crossfade: latency of handle B, device sharing, drift between the two ramps.
5. Skip-silence on an episode: `time-pos` behaviour.
6. Check dependency DLLs of `libmpv-2.dll` with `dumpbin /dependents` (expected: only system DLLs, given the size). **[U]**

Note: I could not execute the mpv binaries in this research environment, so every runtime behaviour above is untested, marked **[U]**, and belongs to S0.3.

## Sources

- https://crates.io/crates/libmpv2 (API: https://crates.io/api/v1/crates/libmpv2 , `/libmpv2-sys`, `/libmpv-sys`, `/libmpv`)
- https://github.com/kohsine/libmpv-rs (Cargo.toml, README.md, build.rs, libmpv-sys/{Cargo.toml,build.rs,include/client.h}, src/mpv.rs)
- https://docs.rs/crate/libmpv2/7.0.1
- https://github.com/zhongfly/mpv-winbuild/releases (tag 2026-12-03-6a98198312, archives and sha256.txt inspected locally)
- https://github.com/shinchiro/mpv-winbuild-cmake/releases (tag 20261111)
- https://mpv.io/installation/
- https://github.com/mpv-player/mpv/blob/master/Copyright
- https://github.com/mpv-player/mpv/blob/master/DOCS/man/{af.rst,options.rst,input.rst}
- https://ffmpeg.org/ffmpeg-filters.html
- Local: `product-desktop/decisions/D-003-audio-playback-libmpv.md`, `product-desktop/features/F-005*` (AC-006, AC-007), `product-desktop/build/mvp/plan.md` (S0.3), `app/src/main/java/com/prism/music/playback/ParametricEq.kt`
