//! Headless renders (plan: HR), checked against the approved copies in `tests/renders/`: the element
//! tree and the Tab order exactly, the picture within D-017's 0.5% of pixels. A screen with no approved
//! copy yet fails; after the owner approves it, `UPDATE_RENDERS=1 cargo test` writes it.
//! The mockup each render is judged against is `tests/mockups/<same name>.png` (S0.6).

use prism_desktop::{Choice, OUTFIT, State, view};
use rune::render::{Gpu, OFFSCREEN_FORMAT, Offscreen, Renderer, write_png};
use rune::{Env, Key, KeyEvent, Mods, Runtime};
use std::path::PathBuf;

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

fn runtime(dark: bool) -> Runtime<State> {
    let mut rt = Runtime::new(
        State::default(),
        view,
        (W as f32, H as f32),
        Env::new(dark, 1.0),
    );
    with_outfit(&mut rt);
    rt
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

/// Renders `rt` as `name` and checks it against the approved copies.
fn check(name: &str, rt: &mut Runtime<State>) {
    let dir = PathBuf::from(env!("CARGO_MANIFEST_DIR")).join("tests/renders");
    // Render before the Tab walk: tab_order moves focus, which would draw a ring.
    let rgba = render(rt);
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
    check("welcome-default-dark", &mut runtime(true));
}

#[test]
fn tab_reaches_both_ways_in_primary_first() {
    assert_eq!(tab_order(&mut runtime(true)), ["sign-in", "continue"]);
}

#[test]
fn enter_takes_the_primary_button() {
    let mut rt = runtime(true);
    press(&mut rt, Key::Enter);
    assert_eq!(rt.state.choice, Some(Choice::SignIn));
}

#[test]
fn welcome_focus_on_continue_matches_its_approved_render() {
    let mut rt = runtime(true);
    press(&mut rt, Key::Tab);
    press(&mut rt, Key::Tab);
    check("welcome-focus-continue-dark", &mut rt);
}

#[test]
fn enter_and_space_press_the_focused_button() {
    for key in [Key::Enter, Key::Text(" ".into())] {
        let mut rt = runtime(true);
        press(&mut rt, Key::Tab);
        press(&mut rt, Key::Tab);
        assert_eq!(rt.presented_focus_key(), Some("continue"));
        press(&mut rt, key.clone());
        assert_eq!(rt.state.choice, Some(Choice::WithoutAccount), "{key:?}");
    }
}

#[test]
fn each_button_makes_its_choice() {
    let mut rt = runtime(true);
    rt.click("continue");
    rt.frame(1.0 / 60.0);
    assert_eq!(rt.state.choice, Some(Choice::WithoutAccount));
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
