//! Headless renders (plan: HR), checked against the approved copies in `tests/renders/`: the element
//! tree and the Tab order exactly, the picture within D-017's 0.5% of pixels. A screen with no approved
//! copy yet fails; after the owner approves it, `UPDATE_RENDERS=1 cargo test` writes it.
//! The mockup each render is judged against is `tests/mockups/<same name>.png` (S0.6).

use prism_desktop::fixtures::{self, FakePort};
use prism_desktop::screens::pair::{PairStatus, PairView};
use prism_desktop::{Choice, OUTFIT, Opened, Screen, State, view};
use rune::render::{Gpu, OFFSCREEN_FORMAT, Offscreen, Renderer, write_png};
use rune::{Env, Key, KeyEvent, Mods, Runtime};
use std::path::PathBuf;
use std::sync::Arc;

const W: u32 = 1280;
const H: u32 = 800;

fn with_outfit<S>(rt: &mut Runtime<S>) {
    assert_eq!(
        rt.add_font(OUTFIT),
        ["Outfit"],
        "Outfit registers under its own name"
    );
    rt.set_font_families("Outfit", "ui-monospace");
    rt.frame(0.0);
}

fn runtime_of(state: State) -> Runtime<State> {
    let mut rt = Runtime::new(state, view, (W as f32, H as f32), Env::new(true, 1.0));
    rt.on_key = Some(prism_desktop::player::on_key);
    with_outfit(&mut rt);
    rt
}

/// The fixture state of a render name (plan S1.5 `fixtures::state`).
fn runtime(name: &str) -> Runtime<State> {
    runtime_of(fixtures::state(name).unwrap_or_else(|| panic!("fixtures::state({name:?}) is None")))
}

fn press(rt: &mut Runtime<State>, key: Key) {
    rt.key(KeyEvent {
        key,
        mods: Mods::default(),
    });
    rt.frame(1.0 / 60.0);
}

/// The keys Tab visits, from nothing focused until it comes back round.
fn tab_order(rt: &mut Runtime<State>) -> Vec<String> {
    let mut seen = Vec::new();
    for _ in 0..50 {
        press(rt, Key::Tab);
        let Some(k) = rt.presented_focus_key().map(str::to_owned) else {
            break;
        };
        if seen.first() == Some(&k) {
            break;
        }
        seen.push(k);
    }
    seen
}

fn render(rt: &mut Runtime<State>) -> Vec<u8> {
    let gpu = Gpu::headless();
    let mut renderer = Renderer::new(&gpu.device, OFFSCREEN_FORMAT);
    let target = Offscreen::new(&gpu.device, W, H);
    renderer.render_runtime_to_offscreen(&gpu.device, &gpu.queue, &target, rt);
    target.read(&gpu.device)
}

fn read_text(path: &PathBuf) -> String {
    std::fs::read_to_string(path)
        .unwrap_or_else(|e| panic!("{}: {e}", path.display()))
        .replace("\r\n", "\n")
}

fn read_png(path: &PathBuf) -> Vec<u8> {
    let file = std::fs::File::open(path).unwrap_or_else(|e| panic!("{}: {e}", path.display()));
    let mut d = png::Decoder::new(std::io::BufReader::new(file));
    d.set_transformations(png::Transformations::EXPAND | png::Transformations::ALPHA);
    let mut r = d.read_info().unwrap();
    let mut buf = vec![0; r.output_buffer_size().unwrap()];
    let info = r.next_frame(&mut buf).unwrap();
    assert_eq!((info.width, info.height), (W, H), "{}", path.display());
    buf.truncate(info.buffer_size());
    buf
}

/// Pixels whose colour moved by more than a step of antialiasing (GPUs and WARP round differently).
fn differing(a: &[u8], b: &[u8]) -> usize {
    a.chunks(4)
        .zip(b.chunks(4))
        .filter(|(p, q)| p.iter().zip(q.iter()).any(|(x, y)| x.abs_diff(*y) > 24))
        .count()
}

/// Every icon left a mark: a few missing ones are too small for [`differing`]'s allowance.
fn assert_icons_drawn(name: &str, rt: &Runtime<State>, rgba: &[u8]) {
    // Not those kept hidden until their row is pointed at.
    let shown = |path: &str| rt.presented(path).is_some_and(|(_, opacity)| opacity > 0.1);
    for icon in rt.elements() {
        if icon.role != "icon" || !shown(&icon.path) {
            continue;
        }
        let [x, y, w, h] = icon.rect.map(|v| v.round() as usize);
        let light = (y..y + h).flat_map(|y| (x..x + w).map(move |x| (y * W as usize + x) * 4));
        let light: Vec<u8> = light
            .filter_map(|i| rgba.get(i..i + 3)?.iter().copied().max())
            .collect();
        let (min, max) = (light.iter().min(), light.iter().max());
        assert!(
            max.zip(min).is_some_and(|(a, b)| a - b > 40),
            "{name}: the icon at {} is not drawn",
            icon.path
        );
    }
}

/// Renders `rt` as `name` and checks it against the approved copies.
fn check(name: &str, rt: &mut Runtime<State>) {
    let dir = PathBuf::from(env!("CARGO_MANIFEST_DIR")).join("tests/renders");
    // Render before the Tab walk: tab_order moves focus, which would draw a ring.
    let rgba = render(rt);
    assert_icons_drawn(name, rt, &rgba);
    let tree_json = rt.accessibility_json();
    let tree = serde_json::to_string_pretty(&tree_json).unwrap() + "\n";
    let tabs = tab_order(rt).join("\n") + "\n";
    let (png_path, tree_path, tab_path) = (
        dir.join(format!("{name}.png")),
        dir.join(format!("{name}.tree.json")),
        dir.join(format!("{name}.tab.txt")),
    );
    // The newest render, for the compare page and the UI reviewer, whatever the outcome.
    let new_png = PathBuf::from(env!("CARGO_TARGET_TMPDIR")).join(format!("renders/{name}.png"));
    write_png(&new_png, W, H, &rgba).unwrap();
    if std::env::var_os("UPDATE_RENDERS").is_some_and(|v| v == "1") {
        assert!(
            std::env::var_os("CI").is_none(),
            "UPDATE_RENDERS is refused on CI"
        );
        write_png(&png_path, W, H, &rgba).unwrap();
        std::fs::write(&tree_path, &tree).unwrap();
        std::fs::write(&tab_path, &tabs).unwrap();
        return;
    }
    assert!(
        png_path.exists(),
        "{name}: no approved render; the new one is {}. Once the owner approves it: UPDATE_RENDERS=1 cargo test",
        new_png.display()
    );
    // Compared as parsed JSON: key order depends on serde_json `preserve_order`, which Cargo unifies across the workspace.
    let approved: serde_json::Value = serde_json::from_str(&read_text(&tree_path))
        .unwrap_or_else(|e| panic!("{}: {e}", tree_path.display()));
    assert_eq!(tree_json, approved, "{name}: element tree changed");
    assert_eq!(tabs, read_text(&tab_path), "{name}: Tab order changed");
    let off = differing(&rgba, &read_png(&png_path));
    assert!(
        off * 200 <= (W * H) as usize,
        "{name}: {off} pixels differ from the approved render (over 0.5%)"
    );
}

#[test]
fn welcome_matches_its_approved_render() {
    check("welcome-default-dark", &mut runtime("welcome-default-dark"));
}

#[test]
fn tab_reaches_both_ways_in_primary_first() {
    assert_eq!(
        tab_order(&mut runtime("welcome-default-dark")),
        ["sign-in", "continue"]
    );
}

#[test]
fn enter_takes_the_primary_button() {
    let mut rt = runtime("welcome-default-dark");
    press(&mut rt, Key::Enter);
    assert_eq!(rt.state.choice, Some(Choice::SignIn));
}

#[test]
fn welcome_focus_on_continue_matches_its_approved_render() {
    let mut rt = runtime("welcome-focus-continue-dark");
    press(&mut rt, Key::Tab);
    press(&mut rt, Key::Tab);
    check("welcome-focus-continue-dark", &mut rt);
}

#[test]
fn enter_and_space_press_the_focused_button() {
    for key in [Key::Enter, Key::Text(" ".into())] {
        let mut rt = runtime("welcome-default-dark");
        press(&mut rt, Key::Tab);
        press(&mut rt, Key::Tab);
        assert_eq!(rt.presented_focus_key(), Some("continue"));
        press(&mut rt, key.clone());
        assert_eq!(rt.state.choice, Some(Choice::WithoutAccount), "{key:?}");
    }
}

#[test]
fn each_button_makes_its_choice() {
    // Two fresh states: each choice now moves the screen on.
    let mut rt = runtime("welcome-default-dark");
    rt.click("continue");
    rt.frame(1.0 / 60.0);
    assert_eq!(rt.state.choice, Some(Choice::WithoutAccount));
    let mut rt = runtime("welcome-default-dark");
    rt.click("sign-in");
    rt.frame(1.0 / 60.0);
    assert_eq!(rt.state.choice, Some(Choice::SignIn));
}

/// Spike (plan S0.2): Outfit's weight axis reaches Rune, so the title can be 200 as the mockup's.
#[test]
fn outfit_weight_axis_changes_the_drawn_text() {
    fn line(weight: &f32, _: &mut rune::Cx<f32>) -> rune::El {
        rune::row().child(
            rune::text("Prism on your computer")
                .key("t")
                .font(rune::tok::TextStyle::new(44.0, *weight)),
        )
    }
    let width = |weight: f32| {
        let mut rt = Runtime::new(weight, line, (1280.0, 200.0), Env::new(true, 1.0));
        with_outfit(&mut rt);
        rt.presented("t").unwrap().0[2]
    };
    let (thin, bold) = (width(200.0), width(700.0));
    assert!(
        bold > thin + 10.0,
        "weight 700 sets wider than 200: {thin} vs {bold}"
    );
}

// ------------------------------------------------------------------------------------------------ plan S1.5

/// Every render of the plan's table, against its approved copy (S0.2's `check`). The Welcome focus render needs
/// two Tab presses first, as above.
#[test]
fn f009_ac001_every_render_matches_its_approved_copy() {
    assert!(!fixtures::RENDERS.is_empty());
    let one = |name: &'static str| {
        let mut rt = runtime(name);
        if name == "welcome-focus-continue-dark" {
            press(&mut rt, Key::Tab);
            press(&mut rt, Key::Tab);
        }
        if name == "search-typing-dark" {
            rt.click(prism_desktop::search::BOX);
            rt.frame(1.0 / 60.0);
        }
        check(name, &mut rt);
    };
    // A few at a time: each has its own runtime and device.
    let mut failures = Vec::new();
    for names in fixtures::RENDERS.chunks(4) {
        std::thread::scope(|scope| {
            let running: Vec<_> = names
                .iter()
                .map(|name| (*name, scope.spawn(move || one(name))))
                .collect();
            for (name, render) in running {
                if render.join().is_err() {
                    failures.push(name);
                }
            }
        });
    }
    assert!(failures.is_empty(), "renders that failed: {failures:?}");
}

#[test]
fn f009_ac001_tab_orders_are_the_tables() {
    let table: &[(&str, &[&str])] = &[
        ("welcome-default-dark", &["sign-in", "continue"]),
        ("pair-waiting-dark", &[]),
        ("pair-phone-pairing-dark", &[]),
        ("pair-paired-dark", &[]),
        ("pair-wrong-code-dark", &[]),
        ("pair-not-found-30-s-dark", &[]),
        ("pair-too-many-tries-dark", &[]),
        ("first-sync-waiting-dark", &["go-home"]),
        ("first-sync-bringing-dark", &["go-home"]),
        ("first-sync-done-dark", &[]),
        // D-042: Dropped offers only Go to Home until M6 (the plan table's `try-now` is the approved 7-part design).
        ("first-sync-dropped-dark", &["go-home"]),
        ("first-sync-phone-is-new-dark", &["go-home"]),
        (
            "shell-home-dark",
            &["rail-home", "rail-library", "rail-search"],
        ),
    ];
    for (name, want) in table {
        assert_eq!(tab_order(&mut runtime(name)), *want, "{name}");
    }
}

#[test]
fn f009_ac001_enter_on_first_sync_bringing_shows_home() {
    let mut rt = runtime("first-sync-bringing-dark");
    press(&mut rt, Key::Enter);
    assert!(
        matches!(rt.state.screen, Screen::Home(_)),
        "{:?}",
        rt.state.screen
    );
}

#[test]
fn f009_ac001_the_title_bar_is_32_px_and_names_prism() {
    let rt = runtime("pair-waiting-dark");
    let bar = rt.presented("title-bar").expect("title-bar").0;
    assert_eq!((bar[0], bar[1], bar[3]), (0.0, 0.0, 32.0));
    assert_eq!(bar[2], W as f32);
    assert!(rt.presented("title-mark").is_some());
    assert!(rt.presented("title-name").is_some());
}

#[test]
fn f009_ac001_the_rail_is_88_wide_with_three_destinations() {
    let mut rt = runtime("shell-home-dark");
    let rail = rt.presented("rail").expect("rail").0;
    assert_eq!(rail[2], 88.0);
    for key in ["rail-home", "rail-library", "rail-search"] {
        assert!(rt.presented(key).is_some(), "{key}");
    }
    rt.click("rail-library");
    rt.frame(1.0 / 60.0);
    let tree = rt.accessibility_json().to_string();
    assert!(
        tree.contains("home-heading"),
        "the placeholder names its destination"
    );
    assert!(tree.contains("Library"));
}

fn decode_qr(rgba: &[u8], bounds: [f32; 4]) -> Option<String> {
    let [x, y, w, h] = bounds.map(|v| v.round() as usize);
    let at = |px: usize, py: usize| {
        let i = ((y + py) * W as usize + x + px) * 4;
        // Luma of the pixel.
        ((rgba[i] as u32 * 299 + rgba[i + 1] as u32 * 587 + rgba[i + 2] as u32 * 114) / 1000) as u8
    };
    let mut img = rqrr::PreparedImage::prepare_from_greyscale(w, h, at);
    let grids = img.detect_grids();
    let grid = grids.first()?;
    grid.decode().ok().map(|(_, text)| text)
}

#[test]
fn f009_ac001_the_drawn_qr_decodes_to_the_pairing_link() {
    let mut rt = runtime("pair-waiting-dark");
    let rgba = render(&mut rt);
    let bounds = rt.presented("pair-qr").expect("pair-qr").0;
    assert_eq!(
        decode_qr(&rgba, bounds).as_deref(),
        Some(fixtures::LINK),
        "the QR region {bounds:?}"
    );
}

#[test]
fn f009_ac001_the_drawn_qr_carries_a_long_name_with_a_middle_dot() {
    let name = format!("{}·{}", "n".repeat(19), "m".repeat(20));
    assert_eq!(name.chars().count(), 40);
    let link = format!(
        "prism://pair?h=192.168.1.20&p=47321&n={}&c=185557&s=1",
        prism_core::link::peer::uri_encode(&name)
    );
    let port = Arc::new(FakePort {
        opened: Opened {
            code: fixtures::CODE.into(),
            link: Some(link.clone()),
        },
        ..FakePort::default()
    });
    let screen = Screen::Pair(PairView {
        code: fixtures::CODE.into(),
        link: Some(link.clone()),
        status: PairStatus::Waiting,
        opened_ms: 0,
        asked: false,
    });
    let mut rt = runtime_of(State::new(port, &name, screen));
    let rgba = render(&mut rt);
    let bounds = rt.presented("pair-qr").expect("pair-qr").0;
    assert_eq!(decode_qr(&rgba, bounds), Some(link));
}
