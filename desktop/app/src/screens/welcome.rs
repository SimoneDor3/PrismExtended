//! Welcome (design/welcome.md, mockup j01-first-run.html#welcome): first run only, the TV's welcome in
//! the phone's look. Enter takes the primary button; Tab reaches both.

use crate::{Choice, State};
use rune::tok::TextStyle;
use rune::{Color, Cx, El, Key, Pixels, col, el, row, text};
use std::sync::LazyLock;

// ponytail: the mockup's values, here until S1.5 ports the Android theme (ui/theme/Tokens.kt) into theme.rs.
// Rune's Color is linear sRGB: each is the mockup's sRGB colour, decoded.
const BG: Color = Color {
    r: 0.00404,
    g: 0.0037,
    b: 0.00518,
    a: 1.0,
}; // hsl(255 14% 5.5%)
const INK: Color = Color {
    r: 0.89,
    g: 0.89,
    b: 0.89,
    a: 1.0,
}; // #F2F2F2
const ACCENT: Color = Color {
    r: 0.20156,
    g: 0.10702,
    b: 1.0,
    a: 1.0,
}; // #7C5CFF
const TITLE_BAR: f32 = 32.0;

/// Prism's mark (docs/screenshots/icon.png, 160 px square), as RGBA.
fn mark_rgba() -> (u32, Vec<u8>) {
    let mut d = png::Decoder::new(std::io::Cursor::new(include_bytes!(
        "../../../../docs/screenshots/icon.png"
    )));
    d.set_transformations(png::Transformations::EXPAND | png::Transformations::ALPHA);
    let mut r = d.read_info().expect("icon.png is a PNG");
    let mut rgba = vec![0; r.output_buffer_size().expect("icon.png fits in memory")];
    let info = r.next_frame(&mut rgba).expect("icon.png decodes");
    rgba.truncate(info.buffer_size());
    (info.width, rgba)
}

static MARK: LazyLock<Pixels> = LazyLock::new(|| {
    let (w, rgba) = mark_rgba();
    Pixels::from_rgba(w, w, rgba)
});

/// The mark box-filtered down to 16 px for the title bar: Rune samples a 10:1 shrink without mips
/// (spike finding), which drops the colour bars.
// ponytail: 1x only; S1.5's title bar picks the size from the display scale.
static MARK_16: LazyLock<Pixels> = LazyLock::new(|| {
    let (w, rgba) = mark_rgba();
    let n = (w / 16) as usize;
    let mut out = Vec::with_capacity(16 * 16 * 4);
    for y in 0..16 {
        for x in 0..16 {
            // Average with premultiplied alpha, so transparent corners don't darken the edge.
            let mut sum = [0u32; 4];
            for dy in 0..n {
                for dx in 0..n {
                    let i = ((y * n + dy) * w as usize + x * n + dx) * 4;
                    let a = rgba[i + 3] as u32;
                    for c in 0..3 {
                        sum[c] += rgba[i + c] as u32 * a;
                    }
                    sum[3] += a;
                }
            }
            let a = sum[3].max(1);
            out.extend(
                [sum[0] / a, sum[1] / a, sum[2] / a, sum[3] / (n * n) as u32].map(|v| v as u8),
            );
        }
    }
    Pixels::from_rgba(16, 16, out)
});

fn style(size: f32, weight: f32, line_height: f32, tracking: f32) -> TextStyle {
    TextStyle {
        line_height,
        tracking,
        ..TextStyle::new(size, weight)
    }
}

fn button(key: &'static str, label: &'static str, choice: Choice) -> El {
    el().key(key)
        .role("button")
        .focusable(true)
        .px(28.0)
        .py(14.0)
        .radius(999.0)
        .child(text(label).font(style(15.0, 500.0, 20.0, 0.15)))
        .on_press(move |s: &mut State| s.choice = Some(choice))
        // Windows: Enter presses the focused button (Rune passes Return on to the default one).
        .on_key(move |s: &mut State, k, _| {
            let enter = k.key == Key::Enter;
            if enter {
                s.choice = Some(choice);
            }
            enter
        })
}

/// The window's own title strip, as the mockups draw it. (The caption buttons come with the shell, S1.5.)
fn title_bar() -> El {
    row().h(TITLE_BAR).px(12.0).items_center().child(
        row()
            .items_center()
            .child(el().size(16.0, 16.0).radius(4.0).mr(8.0).pixels(&MARK_16))
            .child(
                text("Prism")
                    .font(style(12.0, 400.0, 0.0, 0.0))
                    .color(INK.alpha(0.52)),
            ),
    )
}

pub fn view(_: &State, cx: &mut Cx<State>) -> El {
    cx.focus_ring(2.0, 3.0, ACCENT);
    let page = col()
        .w_full()
        .grow(1.0)
        .center()
        .gap(14.0)
        .child(
            el().key("mark")
                .label("Prism")
                .size(104.0, 104.0)
                .radius(26.0)
                .mb(18.0)
                .pixels(&MARK),
        )
        .child(
            text("Prism on your computer")
                .role("heading")
                .level(1)
                .font(style(44.0, 200.0, 50.0, -1.1))
                .color(INK),
        )
        .child(
            text("Your phone's Prism: your music, your lyrics, your Home.")
                .font(style(18.0, 400.0, 26.0, 0.0))
                .color(INK.alpha(0.72))
                .mb(22.0),
        )
        .child(
            button("sign-in", "Sign in with your phone", Choice::SignIn)
                .default_button()
                .fill(ACCENT)
                .color(Color::WHITE),
        )
        .child(
            button(
                "continue",
                "Continue without an account",
                Choice::WithoutAccount,
            )
            .color(INK)
            .opacity(0.8),
        );
    col()
        .w_full()
        .h_full()
        .fill(BG)
        .color(INK)
        .child(title_bar())
        .child(page)
}
