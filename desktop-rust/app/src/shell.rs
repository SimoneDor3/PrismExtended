//! The window's shell: the title bar Rune lets the app draw, the navigation rail, and Home's placeholder until
//! Home is built (S2.11).

use crate::State;
use crate::theme::{Scheme, ToRune, TypeRole, type_style, ui};
use rune::{Current, El, Icon, Pixels, col, el, icon, row, text};
use std::sync::LazyLock;

pub const TITLE_BAR: f32 = 32.0;
pub(crate) const RAIL: f32 = 88.0;

/// Prism's mark (docs/screenshots/icon.png, 160 px square), as RGBA.
pub(crate) fn mark_rgba() -> (u32, Vec<u8>) {
    let mut d = png::Decoder::new(std::io::Cursor::new(include_bytes!(
        "../../../docs/screenshots/icon.png"
    )));
    d.set_transformations(png::Transformations::EXPAND | png::Transformations::ALPHA);
    let mut r = d.read_info().expect("icon.png is a PNG");
    let mut rgba = vec![0; r.output_buffer_size().expect("icon.png fits in memory")];
    let info = r.next_frame(&mut rgba).expect("icon.png decodes");
    rgba.truncate(info.buffer_size());
    (info.width, rgba)
}

/// The mark box-filtered down to 16 px for the title bar: Rune samples a 10:1 shrink without mips
/// (spike finding), which drops the colour bars.
// ponytail: 1x only; a display-scale pick comes when a screen needs it.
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

/// The title bar, then [page], filling the window in the page colour.
pub fn window(scheme: &Scheme, page: El) -> El {
    col()
        .w_full()
        .h_full()
        .fill(scheme.background.to_rune())
        .color(scheme.on_background.to_rune())
        .child(title_bar(scheme))
        .child(page)
}

/// [window] with something behind both, the player's colours.
pub fn window_over(scheme: &Scheme, behind: El, page: El) -> El {
    let light = scheme.on_background.to_rune();
    col()
        .w_full()
        .h_full()
        .color(light)
        .child(behind)
        .child(title_bar(scheme))
        .child(page)
}

/// The window's own title strip: the mark and "Prism" in quiet ink. Windows' caption buttons are Rune's.
pub fn title_bar(scheme: &Scheme) -> El {
    row()
        .key("title-bar")
        .w_full()
        .h(TITLE_BAR)
        .px(12.0)
        .items_center()
        .window_drag()
        .child(
            el().key("title-mark")
                .size(16.0, 16.0)
                .radius(4.0)
                .mr(8.0)
                .pixels(&MARK_16),
        )
        .child(
            text("Prism")
                .key("title-name")
                .font(rune::tok::TextStyle::new(12.0, 400.0))
                .color(scheme.ink2(0).to_rune()),
        )
}

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum Dest {
    Home,
    Library,
    Search,
}

/// One of Prism's icons (`design/icons`), as Rune reads them: it knows no `<style>`, so the only class they have is written
/// out as attributes.
pub(crate) fn prism_icon(name: &'static str, svg: &'static str) -> Icon {
    let (head, rest) = svg.split_once("<style>").unwrap_or((svg, ""));
    let rest = rest.split_once("</style>").map_or("", |(_, rest)| rest);
    let body =
        format!("{head}{rest}").replace("class=\"f\"", "fill=\"currentColor\" stroke=\"none\"");
    // Once for each icon the app has: they are statics.
    Icon::svg(name, body.leak())
}

/// The filled one of an icon that says `data-filled="solid"`.
pub(crate) fn solid_icon(_: &'static str, svg: &'static str) -> Icon {
    let svg = svg.replacen("fill=\"none\"", "fill=\"currentColor\"", 1);
    prism_icon("solid", svg.leak())
}

/// `glyph!(HOME, "Home")`: the icon `design/icons/Home.svg`.
macro_rules! glyph {
    ($name:ident, $file:literal) => {
        glyph!($name, $file, crate::shell::prism_icon);
    };
    ($name:ident, $file:literal, $made:path) => {
        pub(crate) static $name: std::sync::LazyLock<rune::Icon> = std::sync::LazyLock::new(|| {
            $made(
                $file,
                include_str!(concat!(
                    env!("CARGO_MANIFEST_DIR"),
                    "/../../design/icons/",
                    $file,
                    ".svg"
                )),
            )
        });
    };
}
pub(crate) use glyph;

glyph!(HOME, "Home");
glyph!(LIBRARY, "Library");
glyph!(SEARCH, "Search");

impl Dest {
    pub(crate) fn label(self) -> &'static str {
        match self {
            Dest::Home => "Home",
            Dest::Library => "Library",
            Dest::Search => "Search",
        }
    }
}

/// The navigation rail: Home, Library and Search, the selected one on a pill.
pub fn rail(scheme: &Scheme, selected: Dest) -> El {
    let item = |key: &'static str, dest: Dest, glyph: &'static Icon| {
        let on = dest == selected;
        let item = col()
            .key(key)
            .role("button")
            .label(dest.label())
            .focusable(true)
            .items_center()
            .gap(5.0)
            .opacity(if on { 1.0 } else { 0.6 })
            .child(
                row()
                    .size(56.0, 32.0)
                    .radius(ui::PILL)
                    .center()
                    .fill(if on {
                        scheme.surface_container_high.to_rune()
                    } else {
                        rune::Color::TRANSPARENT
                    })
                    .child(icon(glyph, 22.0)),
            )
            .child(text(dest.label()).font(type_style(TypeRole::LabelMedium)))
            .on_press_tx(move |s: &mut State, tx| s.go_to(dest, tx));
        if on {
            item.current(Current::Page)
        } else {
            item
        }
    };
    col()
        .key("rail")
        .role("navigation")
        .w(RAIL)
        .h_full()
        .items_center()
        .gap(22.0)
        .pt(26.0)
        .child(item("rail-home", Dest::Home, &HOME))
        .child(item("rail-library", Dest::Library, &LIBRARY))
        .child(item("rail-search", Dest::Search, &SEARCH))
}

/// The rail and a page naming [dest]. Replaced by Home (S2.11) and the pages that follow.
pub fn home_placeholder(scheme: &Scheme, dest: Dest) -> El {
    row().w_full().grow(1.0).child(rail(scheme, dest)).child(
        col().grow(1.0).px(44.0).pt(36.0).child(
            text(dest.label())
                .key("home-heading")
                .role("heading")
                .level(1)
                .font(type_style(TypeRole::HeadlineLarge)),
        ),
    )
}

/// A ring with a gap turning once every 0.8 s (the mockup's `.spin`), in the text colour.
static SPIN: Icon = Icon::svg(
    "spin",
    r#"<svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 14 14" fill="none" stroke="currentColor" stroke-width="2"><g><path d="M7 1a6 6 0 1 0 6 6"/><animateTransform attributeName="transform" type="rotate" from="0 7 7" to="360 7 7" dur="0.8s" repeatCount="indefinite"/></g></svg>"#,
);

/// The spinner, keyed so the screen's tests can find it.
pub fn spinner(key: impl Into<String>, size: f32) -> El {
    icon(&SPIN, size)
        .key(key)
        .role("progressbar")
        .label("In progress")
}
