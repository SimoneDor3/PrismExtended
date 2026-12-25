//! A cover's colours (plan S2.4, F-005 AC-002) against what Android's own code takes from the same 12 covers:
//! `fixtures/parity/palette/`, written by `PaletteParityTest.kt` (its shape is described there).

use prism_core::palette::cover::{ArtworkSwatch, Palette, Picture, accent, blurred, mesh};
use prism_core::palette::{color_math, is_neutral_seed, scheme_from_seed};
use serde_json::Value;
use std::path::PathBuf;

fn dir() -> PathBuf {
    PathBuf::from(env!("CARGO_MANIFEST_DIR")).join("tests/fixtures/parity/palette")
}

fn cover(name: &str) -> Picture {
    let png = std::fs::read(dir().join(format!("{name}.png"))).unwrap();
    let img = image::load_from_memory(&png).unwrap().to_rgb8();
    let pixels = img
        .pixels()
        .map(|p| u32::from_be_bytes([255, p[0], p[1], p[2]]));
    Picture::new(
        img.width() as usize,
        img.height() as usize,
        pixels.collect(),
    )
    .unwrap()
}

/// `RRGGBB`, one after another.
fn colours(v: &Value) -> Vec<u32> {
    let t = v.as_str().unwrap();
    (0..t.len())
        .step_by(6)
        .map(|i| 0xFF00_0000 | u32::from_str_radix(&t[i..i + 6], 16).unwrap())
        .collect()
}

/// Within 1 a channel (the plan's tolerance).
fn near(got: &[u32], want: &[u32], what: &str) {
    assert_eq!(got.len(), want.len(), "{what}");
    for (i, (g, w)) in got.iter().zip(want).enumerate() {
        let (a, b) = (g.to_be_bytes(), w.to_be_bytes());
        let off = (0..4).map(|ch| a[ch].abs_diff(b[ch])).max().unwrap();
        assert!(off <= 1, "{what} [{i}]: {g:08X}, Android {w:08X}");
    }
}

/// Calls `check` with each cover's name, picture and Android's answers.
fn each(check: impl Fn(&str, &Picture, &Value)) {
    let text = std::fs::read_to_string(dir().join("palette.json")).unwrap();
    let all: Vec<Value> = serde_json::from_str(&text).unwrap();
    assert_eq!(all.len(), 12);
    for v in &all {
        let name = v["cover"].as_str().unwrap();
        check(name, &cover(name), v);
    }
}

#[test]
fn f005_ac002_a_covers_swatches_are_androids() {
    each(|name, cover, want| {
        let p = Palette::of(cover);
        let got: Vec<(u32, u32)> = p.swatches.iter().map(|s| (s.rgb, s.population)).collect();
        let swatches: Vec<(u32, u32)> = want["swatches"]
            .as_array()
            .unwrap()
            .iter()
            .map(|s| (colours(&s[0])[0], s[1].as_u64().unwrap() as u32))
            .collect();
        assert_eq!(got, swatches, "{name}");
        for (which, got) in [
            ("dominant", p.dominant),
            ("light_vibrant", p.light_vibrant),
            ("vibrant", p.vibrant),
            ("dark_vibrant", p.dark_vibrant),
            ("light_muted", p.light_muted),
            ("muted", p.muted),
            ("dark_muted", p.dark_muted),
        ] {
            let want = &want["picks"][which];
            let want = (!want.is_null()).then(|| colours(want)[0]);
            assert_eq!(got.map(|s| s.rgb), want, "{name}: {which}");
        }
    });
}

#[test]
fn f005_ac002_the_accent_is_androids() {
    each(|name, cover, want| {
        let p = Palette::of(cover);
        for (key, which) in [
            ("VIBRANT", ArtworkSwatch::Vibrant),
            ("MUTED", ArtworkSwatch::Muted),
            ("DOMINANT", ArtworkSwatch::Dominant),
        ] {
            for (key, vivid) in [(key.to_owned(), false), (format!("{key} vivid"), true)] {
                let want = &want["accents"][&key];
                match accent(&p, which, vivid) {
                    Some(got) => near(&[got], &colours(want), &format!("{name}: {key}")),
                    None => assert!(want.is_null(), "{name}: {key}"),
                }
            }
        }
    });
}

#[test]
fn f005_ac002_the_mesh_is_androids() {
    each(|name, cover, want| {
        for (url, want) in want["mesh"].as_object().unwrap() {
            let m = mesh(cover, url);
            assert_eq!((m.width(), m.height()), (32, 32));
            near(m.pixels(), &colours(want), &format!("{name}: {url}"));
        }
    });
}

#[test]
fn f005_ac002_the_blurred_cover_is_androids() {
    each(|name, cover, want| {
        for (strength, want) in want["blur"].as_object().unwrap() {
            let b = blurred(cover, strength.parse().unwrap());
            assert_eq!((b.width(), b.height()), (cover.width(), cover.height()));
            let some: Vec<u32> = b.pixels().iter().step_by(97).copied().collect();
            near(&some, &colours(want), &format!("{name}: {strength}"));
        }
    });
}

/// What the player needs of any cover: white type reads on its mesh, and the accent on the page.
#[test]
fn f005_ac002_type_reads_on_every_cover() {
    each(|name, cover, _| {
        for p in mesh(cover, name).pixels() {
            let c = color_math::contrast(0xFFFF_FFFF, *p);
            assert!(c >= 4.4, "{name}: {p:08X} is {c}");
        }
        let Some(seed) = accent(&Palette::of(cover), ArtworkSwatch::Vibrant, false) else {
            return;
        };
        for dark in [true, false] {
            let s = scheme_from_seed(seed, dark, false);
            let c = color_math::contrast(s.primary.to_argb(), s.background.to_argb());
            assert!(c >= 4.4, "{name}: {c}");
        }
    });
    let grey = accent(
        &Palette::of(&cover("grey-photo")),
        ArtworkSwatch::Vibrant,
        false,
    );
    assert!(is_neutral_seed(grey.unwrap()), "a grey photo stays grey");
}

#[test]
fn f005_ac002_odd_pictures_are_no_trouble() {
    assert_eq!(Picture::new(0, 0, vec![]), None);
    assert_eq!(Picture::new(2, 2, vec![0; 3]), None);
    let white = 0xFFFF_FFFF;
    for (w, h) in [(1, 1), (1, 300), (300, 1), (7, 2), (2000, 9)] {
        let p = Picture::new(w, h, vec![white; w * h]).unwrap();
        let none = Palette::of(&p);
        assert!(none.swatches.is_empty(), "white is nobody's colour");
        assert_eq!(accent(&none, ArtworkSwatch::Vibrant, true), None);
        mesh(&p, "");
        blurred(&p, f32::NAN);
    }
}
