//! Pair (design/pair.md, mockup j01-first-run.html#pair): the TV's "Sign in with your phone" page for the PC. The
//! steps, the code, a QR code of the pairing link, and what is happening. Esc goes back to Welcome.

use crate::library::LEAVE_PAIR;
use crate::screens::pages::back_button;
use crate::shell::spinner;
use crate::text::format_code;
use crate::theme::{Scheme, Srgb, ToRune, TypeRole, type_style};
use crate::{Screen, State};
use qrcodegen::{QrCode, QrCodeEcc, QrSegment, Version};
use rune::tok::TextStyle;
use rune::{El, Pixels, col, el, row, text};
use std::time::Duration;

#[derive(Debug, Clone, PartialEq, Eq)]
pub enum PairStatus {
    Waiting,
    Asking { from: String },
    Paired { name: String },
    WrongCode,
    TooManyTries,
}

#[derive(Debug, Clone, PartialEq)]
pub struct PairView {
    pub code: String,
    pub link: Option<String>,
    pub status: PairStatus,
    pub opened_ms: u64,
    /// A phone asked since the page opened.
    pub asked: bool,
}

/// How long the page waits for a phone before it shows the not-found hint.
pub const NOT_FOUND_AFTER: Duration = Duration::from_secs(30);

impl PairView {
    /// The not-found hint: at once without a QR link, else after [NOT_FOUND_AFTER] of waiting with no phone asking.
    pub fn hint(&self, now_ms: u64) -> bool {
        self.link.is_none()
            || (self.status == PairStatus::Waiting
                && !self.asked
                && now_ms.saturating_sub(self.opened_ms) >= NOT_FOUND_AFTER.as_millis() as u64)
    }
}

/// The steps in the words today's phone shows (D-041): the PC by its name, "Sign in on this TV". The approved
/// wording returns in M6.
pub fn steps(pc_name: &str) -> [String; 4] {
    [
        "Open Prism on your phone, on the same Wi-Fi as this PC".into(),
        format!(
            "On your phone, in Prism's player, tap the line with the cast mark under the controls (a tap, not a long press), or ⋯ → Play on a speaker or TV. Then tap Remote next to {pc_name}"
        ),
        "Enter this code on your phone".into(),
        "Then tap “Sign in on this TV” on your phone. It offers to bring your library and playlists next (later: Remote → Bring my Prism)".into(),
    ]
}

/// [link] as a QR code (`BlendScreens.kt:127-129`: byte mode, ECC Medium, the smallest version, a quiet zone of 4
/// modules), each module a whole number of pixels fitting [max_px]: square RGBA, black on white.
pub fn qr_pixels(link: &str, max_px: u32) -> Option<(u32, Vec<u8>)> {
    let segs = [QrSegment::make_bytes(link.as_bytes())];
    let qr = QrCode::encode_segments_advanced(
        &segs,
        QrCodeEcc::Medium,
        Version::MIN,
        Version::MAX,
        None,
        false,
    )
    .ok()?;
    let modules = qr.size() + 8;
    let scale = (max_px / modules as u32).max(1);
    let side = modules as u32 * scale;
    let mut rgba = Vec::with_capacity((side * side * 4) as usize);
    for y in 0..side {
        for x in 0..side {
            let dark = qr.get_module((x / scale) as i32 - 4, (y / scale) as i32 - 4);
            let v = if dark { 0 } else { 255 };
            rgba.extend([v, v, v, 255]);
        }
    }
    Some((side, rgba))
}

/// Below this width the page is compact and the QR goes under the hint, so nothing leaves the window at
/// 840 x 600 with the D-041 steps.
const TWO_COLUMNS: f32 = 1100.0;

/// The sizes of one layout: the mockup's (wide), and a compact one below [TWO_COLUMNS].
struct Sizes {
    title: TextStyle,
    step: TextStyle,
    step_gap: f32,
    circle: f32,
    code: TextStyle,
    status: TextStyle,
    hint: TextStyle,
    /// The white box, and the most the code inside may take (the box less its padding).
    qr_box: f32,
    qr_max_px: u32,
    caption: TextStyle,
}

fn sized(size: f32, line_height: f32, weight: f32) -> TextStyle {
    TextStyle {
        line_height,
        ..TextStyle::new(size, weight)
    }
}

fn sizes(wide: bool) -> Sizes {
    let code = |size: f32, line: f32| TextStyle {
        tracking: size * 0.08,
        ..sized(size, line, 600.0)
    };
    if wide {
        Sizes {
            title: TextStyle {
                weight: 300.0,
                ..type_style(TypeRole::DisplayMedium)
            },
            step: sized(19.0, 26.0, 400.0),
            step_gap: 18.0,
            circle: 44.0,
            code: code(64.0, 70.0),
            status: sized(17.0, 24.0, 400.0),
            hint: sized(14.0, 20.0, 400.0),
            qr_box: 360.0,
            qr_max_px: 288,
            caption: TextStyle::new(17.0, 400.0),
        }
    } else {
        Sizes {
            title: type_style(TypeRole::HeadlineMedium),
            step: sized(15.0, 20.0, 400.0),
            step_gap: 8.0,
            circle: 28.0,
            code: code(40.0, 44.0),
            status: sized(15.0, 20.0, 400.0),
            hint: sized(13.0, 18.0, 400.0),
            qr_box: 150.0,
            qr_max_px: 130,
            caption: TextStyle::new(13.0, 400.0),
        }
    }
}

const ERROR: u32 = 0xFFFF8A9B;

fn status(v: &PairView) -> (String, bool) {
    match &v.status {
        PairStatus::Waiting => ("Waiting for your phone…".into(), false),
        PairStatus::Asking { .. } => ("Your phone is pairing…".into(), false),
        PairStatus::Paired { name } => (
            format!("Paired with {name}. Say yes on your phone to sign this PC in."),
            false,
        ),
        PairStatus::WrongCode => (
            "That code didn't match. A new one is on screen.".into(),
            true,
        ),
        PairStatus::TooManyTries => ("Too many tries. Wait a minute and try again.".into(), true),
    }
}

fn step(n: usize, line: &str, scheme: &Scheme, z: &Sizes) -> El {
    row()
        .items_center()
        .gap(z.step_gap)
        .child(
            row()
                .size(z.circle, z.circle)
                .radius(z.circle / 2.0)
                .center()
                .fill(Srgb::from_argb(0xFFFFFFFF).alpha(0.08).to_rune())
                .a11y_hidden()
                .child(text(n.to_string()).font(TextStyle::new(z.circle * 0.36, 400.0))),
        )
        .child(
            text(line)
                .key(format!("pair-step-{n}"))
                .wrap()
                .grow(1.0)
                .font(z.step)
                .color(scheme.on_background.to_rune()),
        )
}

fn qr(link: &str, scheme: &Scheme, z: &Sizes) -> Option<El> {
    let (side, rgba) = qr_pixels(link, z.qr_max_px)?;
    let pixels = Pixels::from_rgba(side, side, rgba);
    Some(
        col()
            .items_center()
            .gap(z.qr_box / 20.0)
            .child(
                row()
                    .key("pair-qr")
                    .role("image")
                    .label("QR code for pairing")
                    .size(z.qr_box, z.qr_box)
                    .radius(z.qr_box * 28.0 / 360.0)
                    .center()
                    .fill(rune::Color::WHITE)
                    .child(
                        el().size(side as f32, side as f32)
                            .image_filter(rune::ImageFilter::Nearest)
                            .pixels(&pixels),
                    ),
            )
            .child(
                text("Or scan this with your phone's camera")
                    .key("pair-qr-caption")
                    .font(z.caption)
                    .color(scheme.ink2(0).to_rune()),
            ),
    )
}

pub fn view(s: &State, v: &PairView, scheme: &Scheme, width: f32) -> El {
    let wide = width >= TWO_COLUMNS;
    let z = sizes(wide);
    let (said, error) = status(v);
    let colour = if error {
        Srgb::from_argb(ERROR)
    } else {
        scheme.primary
    }
    .to_rune();
    let mut status_row = row()
        .key("pair-status")
        .role("status")
        .label(said.clone())
        .items_center()
        .gap(8.0)
        .mt(z.step_gap / 1.8)
        .min_h(z.status.line_height);
    if matches!(v.status, PairStatus::Asking { .. }) {
        status_row = status_row.child(spinner("pair-spinner", 14.0).color(colour));
    }
    status_row = status_row.child(text(said).wrap().font(z.status).color(colour).a11y_hidden());

    let mut left = col().grow(1.0).child(
        text("Sign in with your phone")
            .key("pair-title")
            .role("heading")
            .level(1)
            .wrap()
            .font(z.title)
            .mb(4.0),
    );
    for (i, line) in steps(&s.pc_name).iter().enumerate() {
        left = left.child(step(i + 1, line, scheme, &z).mt(z.step_gap));
    }
    left = left
        .child(
            text(format_code(&v.code))
                .key("pair-code")
                .mt(z.step_gap)
                .font(z.code),
        )
        .child(status_row);
    if v.hint(s.now_ms) {
        left = left.child(
            text("Not finding your phone? Check it's on the same Wi-Fi and Prism is open on it.")
                .key("pair-hint")
                .wrap()
                .mt(6.0)
                .font(z.hint)
                .color(scheme.ink2(0).to_rune()),
        );
    }
    let qr = v.link.as_deref().and_then(|l| qr(l, scheme, &z));
    let page = if wide {
        let mut page = row().px(120.0).py(64.0).gap(56.0).child(left);
        if let Some(qr) = qr {
            page = page.child(col().w(380.0).items_center().pt(70.0).child(qr));
        }
        page
    } else {
        let mut page = col().px(40.0).py(16.0).child(left);
        if let Some(qr) = qr {
            page = page.child(row().mt(12.0).child(qr));
        }
        page
    };
    col()
        .w_full()
        .grow(1.0)
        .min_h(0.0)
        .scroll(rune::ScrollSpec::default())
        .on_escape(|s: &mut State, tx| {
            if s.paired_from.is_some() {
                return s.leave_pair(tx);
            }
            s.port.close_pairing();
            s.screen = Screen::Welcome;
        })
        // Welcome is a start; from Library there is a page to go back to.
        .children(s.paired_from.map(|_| {
            col()
                .px(40.0)
                .pt(16.0)
                .child(back_button(LEAVE_PAIR).on_press_tx(State::leave_pair))
        }))
        .child(page.w_full())
}
