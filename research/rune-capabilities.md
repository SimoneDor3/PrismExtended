# What can Rune do at the pinned commit?

Research for ticket #3. Feeds plan.md spike S0.2 and the Rune-fallback ticket.

## Scope and method

- **Source:** the Rune repo, `https://github.com/anomalyco/rune`, cloned and read at the tip of `dev`.
- **Commit read:** `054f0738a4a46f179e63f0c6e80765fa6c5fc0a0` (2026-12-03 12:22 -0600, "fix(rune-media,rune-psychoscript): satisfy clippy::let_underscore_must_use (#3402)"). 4203 commits since the first one (2026-10-22). MIT licence (`LICENSE`).
- **D-001 pins no hash.** It says "depend on it by git rev of its dev branch". This note treats the `dev` tip above as the pin. If the real pin differs, re-check the "yes" rows that rest on a specific API. Rune says `dev` is never rewritten (`README.md`, "Add it"), so a hash stays valid.
- **Method:** read source, doc comments, README, examples and tests. **Nothing was built or run.** No Rust toolchain was installed in this environment, and Rune's `rust-toolchain.toml` pins channel `1.99.1`. Every "yes" below is "the API exists and is documented"; none is "I saw it draw correctly on Windows". That is exactly what spike S0.2 is for.
- Paths are relative to the Rune repo root. Line numbers are at the commit above.

## Summary table

| # | Capability | Verdict | Workaround cost |
|---|---|---|---|
| 1 | GPU blur / glass | **Yes** (in-window `backdrop_blur`, every platform). Windows 11 OS-level acrylic is **opt-in, off by default** | None for in-window blur. Small for OS glass: a Cargo feature, Windows 11 only |
| 2 | Variable font weight axis (Outfit 200-700) | **Yes, by source; not seen rendering** | None expected. One render check in S0.2 |
| 3a | Rounded corners | **Yes** | None |
| 3b | Colour mesh background | **Partial** (no mesh primitive; gradients and blur exist) | Low to medium: layer blurred radial-gradient elements |
| 4 | Network images | **Partial** (no HTTP client on native) | Low: fetch bytes with our own client, then `ImageCache::load` |
| 5 | Scrolling carousels | **Yes** (momentum, virtualised). **No scroll-snap** | None, or low if we want snap |
| 6 | Text input | **Yes** (single-line, multi-line, IME on Windows) | None |
| 7 | Drag to reorder | **Partial** (drag primitive plus animated reorder; no ready sortable list) | Medium: write the insertion-index logic ourselves |
| 8 | Headless PNG + element tree + Tab focus order | **Yes** | None. Two settings to know about |
| 9 | Raw HWND | **Yes** (`raw_window_handle`) | None. One lifetime caveat |

## Details

### 1. GPU blur / glass: yes

- `El::backdrop_blur(sigma)` blurs what is already drawn behind the element inside the same window, inside its rounded corners and clip, then draws the element's fill over it as a tint. "Looks the same on every platform." Source: `crates/rune/src/el/backdrop.rs:149`, doc comment above it.
- It is a real GPU effect in Rune's renderer, not an OS call. It is skipped when the system's "reduce transparency" is on (same doc comment). That fits Prism's reduce-motion/accessibility story.
- Limits stated in the doc comment: sigma stops growing past about 78 pt at 2x; a blur drawn into a target that cannot be copied draws only its fill; inside an ancestor drawn as one layer (opacity below 1, `group_opacity`, `blur`, `cache`, rotation) the backdrop is what that layer has drawn so far.
- `El::blur(sigma)` (`crates/rune/src/el/visuals/paint.rs:358`) blurs an element's own subtree (renderer caps sigma at 64 device pixels). This is the tool for a blurred cover.
- OS-level glass, `El::system_material(SystemMaterial::Glass | Popover | Sidebar)` (`el/backdrop.rs:93`): on Windows 11 it needs the **off-by-default** Cargo feature `windows-system-material` (`crates/rune/Cargo.toml:54`), a transparent DirectComposition hardware-GPU window, and system effects enabled. Cargo.toml says it is "Off by default while live Windows 11 hardware checks confirm unfocused overlay blur and spring tracking". Headless and unsupported cases draw a flat fallback tint. Prism does not need this: `design/system.md` only asks for "glass and blur as on Android ... done in Rune's GPU effects", which `backdrop_blur` covers.
- Example: `examples/frosted-bar` (list scrolling behind a blurred bar), listed in `examples/README.md`.
- **Unverified:** visual match with Android's `Glass.kt` / `Blur.kt` on a real Windows GPU, and cost with several blurs at once.

### 2. Variable font weight axis: yes (source-level)

- `TextStyle.weight` is an `f32`, and the shaper hands it to Parley as `StyleProperty::FontWeight(FontWeight::new(style.weight))`. Sources: `crates/rune-core/src/tok.rs:63-80`; `crates/rune-text/src/layout/shape.rs:488`.
- Per-span weights are also `f32` (`Span::weight(f32)`, `crates/rune-text/src/layout/span.rs:43`; applied at `shape.rs:546` and `588`). That is the right shape for the lyrics' smooth thickening in steps of 20.
- Arbitrary axes: `TextStyle.variations` takes a CSS list such as `"'wght' 500"` (`tok.rs:71`, parsed at `shape.rs:34-35`). It is `&'static str`, so use the numeric `weight` for dynamic values.
- Our own font files: `AppSpec.fonts: &'static [&'static [u8]]` (`crates/rune/src/tooling.rs:31`) and `Tx::add_font(bytes)` at runtime (`crates/rune/src/el/tx/appearance.rs:109`). Both accept "TTF, OTF, TTC, or variable fonts" (`crates/rune-text/src/fonts/full_faces.rs:140-143`). Select it with `Family::Named("Outfit")` (`tok.rs:33`).
- A test registers a real variable font (Geist) beside a static one: `crates/rune-text/src/fonts/full_faces_tests.rs:95-112`.
- Rune's own bundled fonts are static Inter cuts (`crates/rune/assets/Inter-*.ttf`, `embedded-fonts` feature, about 1.25 MB). Turn that feature off once Outfit is registered, if size matters.
- **Unverified:** that Outfit at weight 200 and 700 actually renders at those weights on Windows. I found no test or demo in the repo that draws a variable font at several weights and checks the result; the evidence is that registration works and the weight is passed to Parley. S0.2 should render Outfit at 200, 300, 400, 500, 700 and compare to the mockup. The CHANGELOG entry at line 4942 shows variable-font hidden axes (SF Mono) were handled deliberately, which is a good sign.

### 3a. Rounded corners: yes

- `El::radius(r)`, `El::corners([tl, tr, br, bl])`, `El::continuous_corners()` (Apple-style squircle). Sources: `crates/rune/src/el/visuals/paint.rs:20`, `:43`, `:37`.
- Images are "scaled into the element's rect and clipped to its corner radius" (`crates/rune/src/el/visuals/image.rs:5-10`). Artist circles are `radius = size / 2`.
- Prism's tile 16 / card 22 / art 14 / 10 values are plain numbers.

### 3b. Colour mesh background: partial

- There is no mesh-gradient primitive. `rg "mesh"` finds only triangle meshes inside the vector-path code (`crates/rune/src/runtime/paint/shape/gradient.rs`).
- What exists: `radial_gradient(center, radius, stops)` with up to 16 stops (`paint.rs:234`), `linear_gradient(angle, stops)` (`:261`), `gradient(top, bottom)` (`:222`), a conic gradient, `El::blur` (`:358`), and Oklab colour interpolation (README, "Motion, rendering, and materials").
- **Workaround:** a "mesh" is several absolutely positioned elements, each with a radial gradient from one of the palette colours to transparent, stacked on a base fill, optionally with a blur on the container. The slot holds one gradient per element, so N colour points means N elements. Cost: low to medium, and it animates with Rune's springs and Oklab tweens for free (the 700-900 ms colour tween in `design/system.md`).
- **Unverified:** how closely this matches `Backdrops.kt` and what it costs per frame at 1280 x 800 with a large blur.

### 4. Network images: partial

- Rune has **no HTTP client on native**. `ImageCache::url` fetches only on web; on native, "a path or `file:` URL loads like `ImageCache::file` and other URLs fail; fetch those bytes yourself and call `ImageCache::load`". Source: `crates/rune-image/src/from_url.rs:60-63` (and the module doc at lines 1-5).
- `ImageCache::load(bytes)` decodes in a worker, shares by content hash, redraws on arrival via the cache waker (`crates/rune-image/src/cache.rs:51`; `load_scaled` at `:108` for thumbnails; `load_with_limits` at `:68` for untrusted feeds). Show the result with `El::pixels(image.pixels())` or `pixels_fit(..., SurfaceFit::Fill)` (`crates/rune/src/el/visuals/image.rs:11,22`).
- `rune::task::spawn` and `rune::Latest<T>` run work off the UI thread (README, "Views, state, and background work"); `examples/fetch` shows the pattern for JSON.
- **Workaround:** the app already needs an HTTP client for ytmapi-rs (D-002) and yt-dlp, so reuse it for cover art, keep an on-disk cache (D-004 has rusqlite), then call `ImageCache::load`. Cost: low, plus a decode-limits choice for thumbnails.
- Formats: PNG, JPEG, WebP, SVG, AVIF and more decode natively (`crates/rune-image/src/cache.rs` docs); YouTube Music thumbnails (JPEG/WebP) are covered by the feature set. **Unverified:** WebP and JPEG decode speed for a screenful of covers.

### 5. Scrolling carousels: yes, without scroll-snap

- `El::scroll_x()` is a horizontal viewport: wheel, trackpad and touch with Rune's momentum, Shift+wheel on Windows, edge fades via `scroll_edge_fade`, `Tx::scroll_into_view(key)` for arrow buttons, and `El::virtual_cols` / `virtualize` to window long strips. Sources: `crates/rune/src/el/scroll.rs:55` and doc above it (lines 30-50); `crates/rune/src/el/virtual_rows.rs:139`; `crates/rune/src/el/tx/scroll.rs:53`.
- A horizontal strip is exercised by tests: `crates/rune/src/el/virtual_list/axis_tests.rs`.
- **Not found:** CSS-style scroll-snap. `rg "scroll.?snap"` finds nothing relevant. If a mockup needs cards to settle on boundaries, use `on_scroll_offset` plus `Tx` scroll-to, or accept free scrolling. Cost: none if free scroll, low to medium for snap.
- Gotcha from the README ("Layout rules"): a grown scroll viewport inside an unbounded-height flex column collapses to 0 pt; give an ancestor a height and add `.min_h(0.0)` to intermediate columns.

### 6. Text input: yes

- `text_input(&TextEdit, TextStyle)` (`crates/rune/src/el/input.rs:297`), single-line or multi-line, placeholder (`el/text/selection.rs:130`), `on_submit` (`:405`), selection, undo, clipboard. The editor lives in `crates/rune-edit`.
- Windows IME: README, "Text, editing, and key routing", lists "Windows (IMM32 clauses and reconversion)". Spellcheck on Windows uses `ISpellChecker` (`ARCHITECTURE.md`).
- A kit text field with the same API exists in `rune-kit` (`crates/rune-kit/src/controls/text_input/field.rs`), though `rune-kit` has no Material look and Prism restyles by hand (D-001).
- Example: `examples/web-hello` (text input), `examples/rich-clipboard`.

### 7. Drag to reorder: partial

- Primitive: `El::on_drag(|s, drag, tx| ..)` gets Down, Move, Up phases with pointer position, `dx`/`dy` since the press, `data` scratch, and `cancelled()` / `escaped()` on Up (so Escape can restore the order). Source: `crates/rune/src/el/handlers.rs:85-89`; `Drag` struct at `:278`.
- Animation: keyed rows that swap places slide from where they were drawn into their new places (`crates/rune/examples/growth_reorder.rs`, header comment). Keys must be stable per item.
- A worked reference inside the repo: column reordering in the kit's table (`crates/rune-kit/src/containers/table/order.rs`, `reorder_drag`).
- **Not found:** a generic sortable-list component (`rg -i sortable` gives nothing in `rune-kit`).
- **Workaround:** keep the order in state; on each Move compute the insertion index from the drag position and row heights, mutate the vec, keep keys stable; on cancelled Up, restore the saved order. Cost: medium (a few hundred lines plus a headless test via `--script` drag events). Scroll-while-dragging near the list edge is not provided; budget extra if the Home layout editor (D-008) needs it.
- Also available (not needed): OS-level drag out of the window (`El::drag_out`) and file drops.
- **Unverified:** whether drag works cleanly inside a scrolling list on Windows.

### 8. Headless render, element tree, scripted Tab: yes

- CLI flags on any app built with `rune::run` / `App::run`: `--snap out.png`, `--tree tree.json`, `--script file.json`, `--size WxH`, `--scale N`, `--settle`, `--scene`, `--at`, `--frames`, `--strip`, `--video`. Always compiled in debug builds; release builds need `features = ["tooling"]`. Source: `crates/rune/README.md`, "Agent tooling"; flag table `crates/rune/src/tooling/flags.rs`.
- It "uses the real renderer and layout engine on a deterministic virtual clock with no display server" (README). Headless capture goes through an offscreen GPU target (`crates/rune/src/tooling/headless/capture.rs`).
- **Element tree** (`--tree`): elements with layout/drawn rects, styles, animated values and the accessibility tree. Per element it records `focusable`, `focused`, `focusVisible`, `inert` (`crates/rune/src/tooling/trace.rs:498-499`; `ElementInfo` in `crates/rune/src/el/element_info.rs`). Blur sigma shows as `backdropBlur` in `--tree` JSON (`el/backdrop.rs` docs).
- **Scripted Tab:** script events are JSON, `{"t":0.1,"type":"key","name":"Tab"}`, plus `tap`, `type`, `wheel`, drag and `focus_key` (`crates/rune/src/tooling/script.rs:305`). A working Tab script: `examples/kit-gallery/scripts/motion-focus-modal.json`. `--script ... --tree out.json` captures the tree after the script; the test at `crates/rune/src/tooling/scene_setup_tests.rs:320-341` does exactly that and asserts `focused` and `focusVisible`.
- **In Rust tests instead of the CLI:** `App::headless_runtime(size, env)` returns a `Runtime` with no window; `rt.key(KeyEvent{ key: Key::Tab, .. })`, `rt.frame(t)`, then `rt.elements()` (`ElementInfo.focused`) and `rt.accessibility_json()`. Sources: `crates/rune/src/playground/testing.rs:13`; usage in `crates/rune/src/tooling/virtual_desktop/tests.rs:55-66`; `crates/rune/src/runtime/api/elements.rs:11`; `crates/rune/src/runtime/api/a11y.rs:36`. For a PNG from inside a test, the lower-level path is `Gpu::headless` + `Offscreen` + `Renderer::render_runtime_to_offscreen` + `write_png` (`examples/site-scenes`, `examples/README.md`).
- **Focus order recording:** a Tab-order trace is a loop of "Tab, step the frame, read the `focused` element's key". Order is document order, with `El::tab_index(n)` overriding (positive first; negative skips Tab) (`crates/rune/src/el/focus.rs:234-235`).
- **Two settings to know:**
  - Tab visits only text fields and lists unless full keyboard access is on. Default is on for headless and non-macOS (`crates/rune/src/runtime/input/focus_machine.rs:391`; `crates/rune/src/platform/preferences.rs:848` returns `true`). To make a test independent of the host, call `App::tab_visits_controls(true)` (`crates/rune/src/app/options.rs:289-293`).
  - The README says headless `--snap` needs no display server. On Windows the GPU adapter picker excludes software WARP unless a fallback is set (`crates/rune-gpu/src/pick.rs`, and the opt-in switch at `crates/rune-gpu/src/lib.rs:34`). **Unverified:** whether `--snap` works on a CI box with no hardware GPU. On the owner's PC it should simply use the GPU.
- **Not verified:** that fonts and blur look the same headless as in a live window (the docs say headless blur is the same `backdrop_blur`; `system_material` falls back to a flat tint headless).

### 9. Raw HWND: yes

- `App::on_window(|window| ..)` runs on the UI thread each time the native window is created; inside it, `WindowHandle::with_raw_handle(|h| ..)` lends a `winit::raw_window_handle::WindowHandle`. On Windows that is `RawWindowHandle::Win32` with the `hwnd`. Sources: `crates/rune/src/app/hooks.rs:412-415`; `crates/rune/src/window/handle.rs:593-599`. The `background` example prints the handle (`examples/background/src/main.rs:210`).
- Caveats from the docs: "do not retain an extracted pointer beyond the callback"; the callback runs again if the window is recreated (a GPU release or a close and reopen), and `on_window_released` fires first, "detach external HWND / composition resources while the handle is still live" (`hooks.rs:432-444`). So SMTC (S2.6) must re-bind on every `on_window`, not once at start.
- Built-in media keys exist too: `App::media_keys()` delivers `Key::Media(MediaKey::PlayPause | Next | Previous | Stop ...)` to `on_key` (`crates/rune/src/app/options.rs:259-284`). Doc says macOS gets a local monitor; **unverified** whether Windows delivers them while the window is not focused, so SMTC through the HWND is still the right plan for the lock-screen overlay.
- `winit` is Rune's patched copy (`[patch.crates-io]`); the `raw_window_handle` version comes from that winit. The `windows` crate is Rune's dependency too; we can add our own `windows` version, but expect two copies in the build.

## Risks for spike S0.2

1. **No recorded pin.** D-001 gives no hash; pick one (suggest `054f0738a4a46f179e63f0c6e80765fa6c5fc0a0`), write it in `Cargo.toml` and in D-001, and copy every `[patch.crates-io]` entry from Rune's root `Cargo.toml` at that rev (`winit`, `sctk-adwaita`, `parley_engine`, `wgpu-hal`, `naga`, `accesskit_windows`, `accesskit_macos`, `accesskit_atspi_common`, `accesskit_unix`). `scripts/check_rune_pins.py` checks that on a bump. A mismatched rev gives "Patch ... was not used" warnings or two copies of Rune (`crates/rune/README.md`, "Depending on Rune").
2. **Toolchain.** Rune's `rust-toolchain.toml` says channel `1.99.1` (edition 2024). D-004 says "Rust stable". If the owner's stable is older, the build can fail; check first in S0.1.
3. **Variable-weight Outfit is plausible, not proven.** Render the type scale (200 at 28 and up, 300, 400, 500) and the lyrics axis at the pinned rev before trusting it. If wrong, the fallback is a set of static Outfit cuts registered with `add_font` and `Family::Named` (cost: low, but loses the smooth lyrics axis).
4. **Network images need our own fetcher.** Budget it in the spike (a `reqwest` or `ureq` call plus `ImageCache::load`), or the first cover will not appear.
5. **Mesh background is hand-built.** Compare to `Backdrops.kt` early; a large blur plus several gradients at 1280 x 800 is the likely performance risk.
6. **Drag to reorder and scroll-snap are hand-built.** Not a blocker for the Welcome screen; flag for F-009-era Home layout work (D-008).
7. **Pre-release churn.** 4203 commits in about six weeks (first commit 2026-10-22); bump the rev deliberately and re-run S0.2's render and Tab-order tests after each bump (D-001 already says this).
8. **Headless on a machine with no hardware GPU is unverified** (WARP is excluded by the adapter picker unless an opt-in is set). Fine for the owner's PC; matters if agents render in CI.
9. **Windows 11 OS glass is off by default** (`windows-system-material`). Do not plan on it; plan on `backdrop_blur`.
10. **Nothing here was built or run.** All verdicts are from source and docs at the commit above.
