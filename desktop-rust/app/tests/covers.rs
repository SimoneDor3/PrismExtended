//! F-005 AC-002: covers off the UI's thread (`prism_desktop::covers`), with pictures from a fake.

use image::{DynamicImage, ImageFormat, Rgb, RgbImage};
use prism_desktop::covers::{Covers, LARGE, Look, LookOptions, SMALL, look_of};
use rune::Pixels;
use std::io::Cursor;
use std::sync::atomic::{AtomicBool, AtomicUsize, Ordering::SeqCst};
use std::sync::{Arc, Mutex};
use std::time::{Duration, Instant};

const URL: &str = "https://lh3.googleusercontent.com/cover=w60-h60-l90-rj";

fn png(w: u32, h: u32, c: [u8; 3]) -> Vec<u8> {
    let mut out = Cursor::new(Vec::new());
    DynamicImage::from(RgbImage::from_pixel(w, h, Rgb(c)))
        .write_to(&mut out, ImageFormat::Png)
        .unwrap();
    out.into_inner()
}

/// Asks until it is here, for 10 s at most.
fn wait<T>(mut ask: impl FnMut() -> Option<T>) -> T {
    let from = Instant::now();
    loop {
        if let Some(got) = ask() {
            return got;
        }
        assert!(from.elapsed() < Duration::from_secs(10), "it never came");
        std::thread::sleep(Duration::from_millis(5));
    }
}

#[test]
fn f005_ac002_a_cover_comes_later_and_is_fetched_once() {
    let go = Arc::new(AtomicBool::new(false));
    let asked = Arc::new(Mutex::new(Vec::new()));
    let (may, urls) = (go.clone(), asked.clone());
    let covers = Covers::with(Arc::new(move |url| {
        urls.lock().unwrap().push(url.to_owned());
        while !may.load(SeqCst) {
            std::thread::sleep(Duration::from_millis(1));
        }
        Some(png(90, 60, [200, 30, 30]))
    }));
    for _ in 0..20 {
        assert!(covers.art(URL, SMALL).is_none(), "asking does not wait");
        std::thread::sleep(Duration::from_millis(1));
    }
    assert_eq!(covers.revision(), 0);
    go.store(true, SeqCst);
    let art = wait(|| covers.art(URL, SMALL));
    assert_eq!(art.size(), (SMALL, SMALL));
    assert_eq!(covers.revision(), 1);
    let again = covers.art(URL, SMALL).unwrap();
    assert_eq!(again.signature(), art.signature(), "kept, not made anew");
    let want = format!("https://lh3.googleusercontent.com/cover=w{SMALL}-h{SMALL}-l90-rj");
    assert_eq!(*asked.lock().unwrap(), [want]);
}

#[test]
fn f005_ac002_a_cover_that_is_no_picture_or_never_comes_is_not_asked_for_again_at_once() {
    let whole = png(300, 300, [9, 90, 200]);
    let cut = whole[..whole.len() / 2].to_vec();
    for bad in [None, Some(cut), Some(b"<html>".to_vec()), Some(vec![])] {
        let asked = Arc::new(AtomicUsize::new(0));
        let n = asked.clone();
        let covers = Covers::with(Arc::new(move |_| {
            n.fetch_add(1, SeqCst);
            bad.clone()
        }));
        assert!(covers.art(URL, SMALL).is_none());
        wait(|| (asked.load(SeqCst) == 1).then_some(()));
        std::thread::sleep(Duration::from_millis(100));
        assert!(covers.art(URL, SMALL).is_none());
        std::thread::sleep(Duration::from_millis(50));
        assert_eq!(asked.load(SeqCst), 1);
    }
}

#[test]
fn f005_ac002_one_cover_that_breaks_does_not_stop_the_next() {
    let covers = Covers::with(Arc::new(|url| match url.contains("bad") {
        true => panic!("a fetch that breaks (this test's own)"),
        false => Some(png(60, 60, [1, 2, 3])),
    }));
    for i in 0..8 {
        covers.art(&format!("https://covers.test/bad{i}"), SMALL);
    }
    wait(|| covers.art(URL, SMALL));
}

#[test]
fn f005_ac002_rows_scrolled_past_give_way_and_memory_stays_bounded() {
    let asked = Arc::new(AtomicUsize::new(0));
    let n = asked.clone();
    let covers = Covers::with(Arc::new(move |_| {
        n.fetch_add(1, SeqCst);
        std::thread::sleep(Duration::from_millis(2));
        Some(png(4, 4, [1, 2, 3]))
    }));
    let url = |i: usize| format!("https://covers.test/{i}");
    for i in 0..1000 {
        covers.art(&url(i), SMALL);
    }
    wait(|| covers.art(&url(999), SMALL));
    std::thread::sleep(Duration::from_millis(500));
    assert!(asked.load(SeqCst) < 400, "{}", asked.load(SeqCst));

    // 2 MB each, 64 MB at most: the first is gone, the last is not.
    for i in 0..40 {
        wait(|| covers.art(&url(i), LARGE));
    }
    assert!(covers.art(&url(39), LARGE).is_some());
    assert!(covers.art(&url(0), LARGE).is_none());
}

fn brightest(p: &Pixels) -> u8 {
    let rgba = p.rgba();
    rgba.chunks(4)
        .map(|p| p[..3].iter().copied().max().unwrap())
        .max()
        .unwrap()
}

fn look(c: [u8; 3], options: LookOptions) -> Look {
    let cover = DynamicImage::from(RgbImage::from_pixel(544, 544, Rgb(c)));
    look_of(&cover, URL, options).unwrap()
}

#[test]
fn f005_ac002_the_look_has_the_covers_colour_and_stays_dark_enough_for_white_type() {
    let red = look([200, 30, 40], LookOptions::default());
    assert_eq!(red.accent.map(|c| c >> 16 & 255), Some(200));
    for p in [&red.mesh, &red.blur] {
        let rgba = p.rgba();
        assert!(rgba.chunks(4).all(|p| p[0] > p[1] && p[0] > p[2]));
    }
    let white = look([255, 255, 255], LookOptions::default());
    assert!(brightest(&white.mesh) < 125, "{}", brightest(&white.mesh));
    assert!(brightest(&white.blur) < 175, "{}", brightest(&white.blur));
}

#[test]
fn f005_ac003_blur_strength_softens_both_backgrounds() {
    let mut half = RgbImage::from_pixel(544, 544, Rgb([10, 10, 60]));
    for (x, _, p) in half.enumerate_pixels_mut() {
        if x > 272 {
            *p = Rgb([150, 40, 10]);
        }
    }
    let of = |blur| {
        let options = LookOptions {
            blur,
            ..LookOptions::default()
        };
        look_of(&half.clone().into(), URL, options).unwrap()
    };
    // The steepest step between two neighbours in a row.
    let edge = |p: &Pixels| {
        let (rgba, w) = (p.rgba(), p.size().0 as usize * 4);
        let step = |r: &[u8]| (4..w).step_by(4).map(|i| r[i].abs_diff(r[i - 4])).max();
        rgba.chunks(w).filter_map(step).max().unwrap()
    };
    let (sharp, soft) = (of(0.5), of(1.5));
    assert!(edge(&sharp.mesh) > edge(&soft.mesh));
    assert!(edge(&sharp.blur) > edge(&soft.blur));
}
