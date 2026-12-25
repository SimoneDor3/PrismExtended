//! Plan S1.5 (F-009 AC-001, UI side): `prism_desktop::theme`, the port of Android's `Theme.kt`, `ColorMath.kt`,
//! `Spectrum.kt` basics, `Tokens.kt` and `WindowLayout.kt`, against what Android's own code makes of the same
//! inputs: `desktop-rust/core/tests/fixtures/parity/theme/theme.json`, written by `ThemeParityTest.kt`
//! (`./gradlew testDebugUnitTest --tests "*ThemeParity*"`; its shape is described there).
//!
//! Tolerances (plan): `color_math` hue +-0.01, other floats +-0.0001, ARGB exact; scheme roles and `readable_on`
//! within +-1 per 8-bit channel.

use prism_desktop::theme::{
    self, ACCENT_SWATCHES, PRISM_VIOLET, Scheme, Srgb, ToRune, TypeRole, WidthClass, WindowLayout,
    color_math, first_run_scheme, readable_on, scheme_from_seed, type_style, ui,
};
use serde_json::Value;
use std::path::PathBuf;
use std::sync::LazyLock;

static FIXTURE: LazyLock<Value> = LazyLock::new(|| {
    let p = PathBuf::from(env!("CARGO_MANIFEST_DIR"))
        .join("../core/tests/fixtures/parity/theme/theme.json");
    let text = std::fs::read_to_string(&p).unwrap_or_else(|e| {
        panic!(
            "{}: {e} (run ThemeParityTest.kt: ./gradlew testDebugUnitTest --tests \"*ThemeParity*\")",
            p.display()
        )
    });
    serde_json::from_str(&text).expect("theme.json is JSON")
});

/// `#AARRGGBB`.
fn argb(v: &Value) -> u32 {
    let t = v.as_str().expect("a colour string");
    u32::from_str_radix(t.trim_start_matches('#'), 16).expect("8 hex digits")
}

fn f(v: &Value) -> f32 {
    v.as_f64().expect("a number") as f32
}

fn triple(v: &Value) -> [f32; 3] {
    let a = v.as_array().expect("an array");
    [f(&a[0]), f(&a[1]), f(&a[2])]
}

fn list<'a>(section: &str, name: &str) -> &'a Vec<Value> {
    let v = match (section, name) {
        ("color_math", n) => &FIXTURE["color_math"][n],
        (s, _) => &FIXTURE[s],
    };
    v.as_array()
        .unwrap_or_else(|| panic!("theme.json has no {section}.{name}"))
}

fn assert_triple(got: [f32; 3], want: [f32; 3], what: &str) {
    assert!(
        (got[0] - want[0]).abs() <= 0.01,
        "{what}: hue {got:?} vs {want:?}"
    );
    for i in 1..3 {
        assert!(
            (got[i] - want[i]).abs() <= 0.0001,
            "{what}: {got:?} vs {want:?}"
        );
    }
}

fn near8(got: u32, want: u32, what: &str) {
    for shift in [24, 16, 8, 0] {
        let (g, w) = ((got >> shift) & 0xFF, (want >> shift) & 0xFF);
        assert!(
            g.abs_diff(w) <= 1,
            "{what}: {got:08X} vs {want:08X} (shift {shift})"
        );
    }
}

// ------------------------------------------------------------------------------------------------ color_math

#[test]
fn f009_ac001_color_math_to_hsl_and_to_hsv_match_android() {
    for c in list("color_math", "to_hsl") {
        let x = argb(&c["in"]);
        assert_triple(
            color_math::to_hsl(x),
            triple(&c["out"]),
            &format!("to_hsl {x:08X}"),
        );
    }
    for c in list("color_math", "to_hsv") {
        let x = argb(&c["in"]);
        assert_triple(
            color_math::to_hsv(x),
            triple(&c["out"]),
            &format!("to_hsv {x:08X}"),
        );
    }
}

#[test]
fn f009_ac001_color_math_from_hsl_and_from_hsv_match_android_exactly() {
    for c in list("color_math", "from_hsl") {
        let t = triple(&c["in"]);
        let a = c["alpha"].as_u64().unwrap() as u8;
        assert_eq!(
            color_math::from_hsl(t[0], t[1], t[2], a),
            argb(&c["out"]),
            "from_hsl {t:?} {a}"
        );
    }
    for c in list("color_math", "from_hsv") {
        let t = triple(&c["in"]);
        let a = c["alpha"].as_u64().unwrap() as u8;
        assert_eq!(
            color_math::from_hsv(t[0], t[1], t[2], a),
            argb(&c["out"]),
            "from_hsv {t:?} {a}"
        );
    }
}

#[test]
fn f009_ac001_color_math_text_contrast_and_mix_match_android() {
    for c in list("color_math", "to_hex") {
        assert_eq!(
            color_math::to_hex(argb(&c["in"])),
            c["out"].as_str().unwrap()
        );
    }
    for c in list("color_math", "contrast") {
        let got = color_math::contrast(argb(&c["a"]), argb(&c["b"]));
        let want = c["out"].as_f64().unwrap();
        assert!((got - want).abs() <= 0.0001, "{c}: {got} vs {want}");
    }
    for c in list("color_math", "mix") {
        assert_eq!(
            color_math::mix(argb(&c["a"]), argb(&c["b"]), f(&c["t"])),
            argb(&c["out"]),
            "{c}"
        );
    }
    for c in list("color_math", "parse_hex") {
        let want = (!c["out"].is_null()).then(|| argb(&c["out"]));
        assert_eq!(
            color_math::parse_hex(c["in"].as_str().unwrap()),
            want,
            "parse_hex {}",
            c["in"]
        );
    }
}

#[test]
fn f009_ac001_color_math_parse_hex_cases_are_the_plans() {
    assert_eq!(color_math::parse_hex("#38F"), Some(0xFF3388FF));
    assert_eq!(color_math::parse_hex("3a86ff"), Some(0xFF3A86FF));
    assert_eq!(color_math::parse_hex("#803A86FF"), Some(0x803A86FF));
    assert_eq!(color_math::parse_hex("#12"), None);
    assert_eq!(color_math::parse_hex("zz"), None);
    assert_eq!(color_math::parse_hex(""), None);
}

#[test]
fn f009_ac001_color_math_channels() {
    let c = color_math::argb(0x80, 0x12, 0x34, 0x56);
    assert_eq!(c, 0x80123456);
    assert_eq!(
        (
            color_math::alpha(c),
            color_math::red(c),
            color_math::green(c),
            color_math::blue(c)
        ),
        (0x80, 0x12, 0x34, 0x56)
    );
    assert_eq!(color_math::to_hex(0xFF3A86FF), "#3A86FF");
    assert_eq!(color_math::to_hex(0x803A86FF), "#803A86FF");
}

// ------------------------------------------------------------------------------------------------ Srgb

#[test]
fn f009_ac001_srgb_round_trips_argb_and_converts_to_linear_for_rune() {
    for c in [0xFF7C5CFF_u32, 0x00000000, 0xFFFFFFFF, 0x80123456] {
        assert_eq!(Srgb::from_argb(c).to_argb(), c);
    }
    let rune = Srgb::from_argb(PRISM_VIOLET).to_rune();
    // S0.2's ACCENT, the mockup's #7C5CFF decoded to linear.
    for (got, want) in [
        (rune.r, 0.20156),
        (rune.g, 0.10702),
        (rune.b, 1.0),
        (rune.a, 1.0),
    ] {
        assert!((got - want).abs() < 0.0005, "{rune:?}");
    }
    let half = Srgb::from_argb(0xFFFFFFFF).alpha(0.5);
    assert_eq!(half.to_rune().a, 0.5, "alpha is kept, not linearised");
}

// ------------------------------------------------------------------------------------------------ schemes

fn role_list(s: &Scheme) -> [(&'static str, Srgb); 31] {
    [
        ("primary", s.primary),
        ("on_primary", s.on_primary),
        ("primary_container", s.primary_container),
        ("on_primary_container", s.on_primary_container),
        ("inverse_primary", s.inverse_primary),
        ("secondary", s.secondary),
        ("on_secondary", s.on_secondary),
        ("secondary_container", s.secondary_container),
        ("on_secondary_container", s.on_secondary_container),
        ("tertiary", s.tertiary),
        ("on_tertiary", s.on_tertiary),
        ("tertiary_container", s.tertiary_container),
        ("on_tertiary_container", s.on_tertiary_container),
        ("background", s.background),
        ("on_background", s.on_background),
        ("surface", s.surface),
        ("on_surface", s.on_surface),
        ("surface_variant", s.surface_variant),
        ("on_surface_variant", s.on_surface_variant),
        ("surface_tint", s.surface_tint),
        ("inverse_surface", s.inverse_surface),
        ("inverse_on_surface", s.inverse_on_surface),
        ("outline", s.outline),
        ("outline_variant", s.outline_variant),
        ("surface_bright", s.surface_bright),
        ("surface_dim", s.surface_dim),
        ("surface_container_lowest", s.surface_container_lowest),
        ("surface_container_low", s.surface_container_low),
        ("surface_container", s.surface_container),
        ("surface_container_high", s.surface_container_high),
        ("surface_container_highest", s.surface_container_highest),
    ]
}

#[test]
fn f009_ac001_every_scheme_role_matches_android() {
    let schemes = list("schemes", "").as_slice();
    // 14 seeds x (dark, light) + 14 dark pure black.
    assert_eq!(schemes.len(), 14 * 3);
    for sc in schemes {
        let (seed, dark, pb) = (
            argb(&sc["seed"]),
            sc["dark"].as_bool().unwrap(),
            sc["pure_black"].as_bool().unwrap(),
        );
        let got = scheme_from_seed(seed, dark, pb);
        for (name, c) in role_list(&got) {
            let want = argb(&sc["roles"][name]);
            near8(
                c.to_argb(),
                want,
                &format!("seed {seed:08X} dark {dark} pure_black {pb} role {name}"),
            );
        }
    }
}

#[test]
fn f009_ac001_readable_on_matches_android() {
    let cases = list("readable_on", "");
    assert_eq!(cases.len(), 20);
    for c in cases {
        let got = readable_on(
            Srgb::from_argb(argb(&c["color"])),
            Srgb::from_argb(argb(&c["background"])),
            f(&c["min_ratio"]),
        );
        near8(got.to_argb(), argb(&c["out"]), &format!("{c}"));
    }
}

#[test]
fn f009_ac001_first_run_scheme_is_prism_violet_dark_not_pure_black() {
    assert_eq!(
        first_run_scheme(),
        scheme_from_seed(PRISM_VIOLET, true, false)
    );
    assert_eq!(PRISM_VIOLET, 0xFF7C5CFF);
}

#[test]
fn f009_ac001_accent_swatches_are_androids_in_order() {
    assert_eq!(
        ACCENT_SWATCHES,
        [
            0xFF7C5CFF, 0xFFFF3B5C, 0xFFFF6B35, 0xFFFFB627, 0xFF2EC27E, 0xFF00B4D8, 0xFF3A86FF,
            0xFFE056FD, 0xFFFF5D8F, 0xFF9BE15D, 0xFFB08968, 0xFFFFFFFF
        ]
    );
}

#[test]
fn f009_ac001_neutral_seeds_are_greys() {
    assert!(theme::is_neutral_seed(0xFF808080));
    assert!(theme::is_neutral_seed(0xFFFFFFFF));
    assert!(theme::is_neutral_seed(0xFF000000));
    assert!(!theme::is_neutral_seed(PRISM_VIOLET));
}

#[test]
fn f009_ac001_ink_levels_follow_contrast_and_clamp() {
    let s = first_run_scheme();
    let a = |c: Srgb| c.a;
    for (level, (ink2, ink3, line)) in [
        (0, (0.60, 0.38, 0.09)),
        (1, (0.72, 0.52, 0.14)),
        (2, (0.84, 0.68, 0.22)),
        (7, (0.84, 0.68, 0.22)),
    ] {
        assert!((a(s.ink2(level)) - ink2).abs() < 1e-6, "ink2 {level}");
        assert!((a(s.ink3(level)) - ink3).abs() < 1e-6, "ink3 {level}");
        assert!(
            (a(s.hairline(level)) - line).abs() < 1e-6,
            "hairline {level}"
        );
    }
    let (rgb, bg) = (s.ink3(0), s.on_background);
    assert_eq!((rgb.r, rgb.g, rgb.b), (bg.r, bg.g, bg.b));
}

#[test]
fn f009_ac001_contrast_ratio_is_wcag() {
    let black = Srgb::from_argb(0xFF000000);
    let white = Srgb::from_argb(0xFFFFFFFF);
    assert!((theme::contrast_ratio(white, black) - 21.0).abs() < 0.01);
    assert!((theme::contrast_ratio(white, white) - 1.0).abs() < 0.001);
}

// ------------------------------------------------------------------------------------------------ type and tokens

#[test]
fn f009_ac001_type_styles_are_prism_typography() {
    // (role, size, line height, weight, tracking em), `Theme.kt:284-304`.
    let table = [
        (TypeRole::DisplayLarge, 56.0, 60.0, 200.0, -0.03),
        (TypeRole::DisplayMedium, 44.0, 50.0, 200.0, -0.025),
        (TypeRole::DisplaySmall, 36.0, 42.0, 200.0, -0.02),
        (TypeRole::HeadlineLarge, 36.0, 42.0, 200.0, -0.02),
        (TypeRole::HeadlineMedium, 28.0, 34.0, 300.0, -0.015),
        (TypeRole::HeadlineSmall, 24.0, 30.0, 300.0, -0.01),
        (TypeRole::TitleLarge, 22.0, 28.0, 300.0, -0.01),
        (TypeRole::TitleMedium, 16.0, 22.0, 500.0, -0.003),
        (TypeRole::TitleSmall, 14.0, 20.0, 500.0, 0.0),
        (TypeRole::BodyLarge, 16.0, 22.0, 400.0, 0.0),
        (TypeRole::BodyMedium, 14.5, 20.0, 400.0, 0.0),
        (TypeRole::BodySmall, 13.0, 18.0, 400.0, 0.003),
        (TypeRole::LabelLarge, 14.0, 18.0, 500.0, 0.01),
        (TypeRole::LabelMedium, 12.5, 16.0, 500.0, 0.02),
        (TypeRole::LabelSmall, 11.5, 14.0, 500.0, 0.05),
    ];
    for (role, size, line, weight, em) in table {
        let s = type_style(role);
        assert_eq!(s.size, size, "{role:?} size");
        assert_eq!(s.line_height, line, "{role:?} line height");
        assert_eq!(s.weight, weight, "{role:?} weight");
        assert!(
            (s.tracking - em * size).abs() < 0.001,
            "{role:?} tracking {} vs {}",
            s.tracking,
            em * size
        );
    }
}

#[test]
fn f009_ac001_ui_defaults_are_prism_ui() {
    assert_eq!(
        (
            ui::TILE,
            ui::CARD,
            ui::ART,
            ui::SMALL_ART,
            ui::PILL,
            ui::CARD_WIDTH
        ),
        (16.0, 22.0, 14.0, 10.0, 999.0, 152.0)
    );
}

// ------------------------------------------------------------------------------------------------ WindowLayout

fn layout(w: f32, h: f32) -> WindowLayout {
    WindowLayout {
        width: w,
        height: h,
    }
}

#[test]
fn f009_ac001_width_classes_break_at_600_and_840() {
    for (w, want) in [
        (0.0, WidthClass::Compact),
        (599.0, WidthClass::Compact),
        (600.0, WidthClass::Medium),
        (839.0, WidthClass::Medium),
        (840.0, WidthClass::Expanded),
        (3000.0, WidthClass::Expanded),
    ] {
        assert_eq!(layout(w, 800.0).width_class(), want, "{w}");
    }
}

#[test]
fn f009_ac001_rail_player_and_list_detail_follow_the_width_class() {
    assert!(!layout(599.0, 800.0).rail());
    assert!(layout(600.0, 800.0).rail());
    // Portrait medium: one column. Landscape medium: two panes. Expanded: two panes even in portrait.
    assert!(!layout(700.0, 900.0).two_pane_player());
    assert!(layout(900.0, 700.0).landscape());
    assert!(layout(700.0, 500.0).two_pane_player());
    assert!(layout(900.0, 1200.0).two_pane_player());
    // A short wide compact window is not two-pane.
    assert!(!layout(500.0, 300.0).two_pane_player());
    assert!(layout(840.0, 600.0).list_detail());
    assert!(!layout(839.0, 600.0).list_detail());
    assert!(!layout(600.0, 600.0).landscape(), "square is not landscape");
}

#[test]
fn f009_ac001_the_minimum_window_is_840_by_600_and_expanded() {
    assert_eq!(theme::MIN_WINDOW, (840.0, 600.0));
    assert_eq!(
        layout(theme::MIN_WINDOW.0, theme::MIN_WINDOW.1).width_class(),
        WidthClass::Expanded
    );
}
