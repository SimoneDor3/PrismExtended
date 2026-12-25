//! Welcome (design/welcome.md, mockup j01-first-run.html#welcome): first run only, the TV's welcome in
//! the phone's look. Enter takes the primary button; Tab reaches both.

use crate::shell::mark_rgba;
use crate::theme::{Scheme, ToRune, TypeRole, type_style};
use crate::{Choice, State};
use rune::tok::TextStyle;
use rune::{El, Key, Pixels, col, el, text};
use std::sync::LazyLock;

static MARK: LazyLock<Pixels> = LazyLock::new(|| {
    let (w, rgba) = mark_rgba();
    Pixels::from_rgba(w, w, rgba)
});

fn button(key: &'static str, label: &'static str, choice: Choice) -> El {
    el().key(key)
        .role("button")
        .focusable(true)
        .px(28.0)
        .py(14.0)
        .radius(999.0)
        .child(text(label).font(TextStyle {
            line_height: 20.0,
            tracking: 0.15,
            ..TextStyle::new(15.0, 500.0)
        }))
        .on_press(move |s: &mut State| s.choose(choice))
        // Windows: Enter presses the focused button (Rune passes Return on to the default one).
        .on_key(move |s: &mut State, k, _| {
            let enter = k.key == Key::Enter;
            if enter {
                s.choose(choice);
            }
            enter
        })
}

pub fn view(scheme: &Scheme) -> El {
    col()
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
                .font(type_style(TypeRole::DisplayMedium)),
        )
        .child(
            text("Your phone's Prism: your music, your lyrics, your Home.")
                .font(TextStyle {
                    line_height: 26.0,
                    ..TextStyle::new(18.0, 400.0)
                })
                .color(scheme.ink2(0).to_rune())
                .mb(22.0),
        )
        .child(
            button("sign-in", "Sign in with your phone", Choice::SignIn)
                .default_button()
                .fill(scheme.primary.to_rune())
                .color(scheme.on_primary.to_rune()),
        )
        .child(
            button(
                "continue",
                "Continue without an account",
                Choice::WithoutAccount,
            )
            .color(scheme.on_background.to_rune())
            .opacity(0.8),
        )
}
