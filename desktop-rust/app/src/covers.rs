//! Covers off the UI's thread: fetched, made small and kept, with the colours the player takes from them
//! (`Backdrop.kt`, `decodeSmall`). Asking never waits: what isn't here yet is `None`, and [Covers::revision] tells when
//! something came.

use crate::avatar::square;
use image::imageops::{FilterType, blur};
use image::{DynamicImage, RgbaImage};
use prism_core::account::{AvatarLimits, fetch_avatar_with};
use prism_core::palette::cover::{ArtworkSwatch, Palette, Picture, accent, blurred, mesh};
use prism_core::sync::merge::from_peer_thumbnail;
use prism_core::ytm::model::hi_res;
use rune::Pixels;
use std::collections::{HashMap, HashSet};
use std::sync::{Arc, Condvar, Mutex, MutexGuard, PoisonError};
use std::time::{Duration, Instant};

/// The big cover's side in pixels: 360 px at 200 %.
pub const LARGE: u32 = 720;
/// A card's: 150 px at 200 %.
pub const MEDIUM: u32 = 300;
/// A row's and the mini player's: 50 px, at up to 200 %.
pub const SMALL: u32 = 100;
/// The cover its colours are taken from (`decodeSmall`), and the copies Android makes of it.
const SOURCE: u32 = 544;
const FOR_ACCENT: u32 = 160;
const FOR_MESH: u32 = 120;
const FOR_BLUR: u32 = 128;
/// `BlurredBackdrop` draws the cover this much larger, so that its blurred edge stays outside.
const BLUR_ZOOM: f32 = 1.15;

const WORKERS: usize = 3;
/// Covers waiting to be fetched; the oldest give way (rows scrolled past).
const WAITING: usize = 64;
const KEPT_BYTES: usize = 64 * 1024 * 1024;
const TRY_AGAIN: Duration = Duration::from_secs(15);
const LIMITS: AvatarLimits = AvatarLimits {
    max_bytes: 4 * 1024 * 1024,
    timeout: Duration::from_secs(15),
    https_only: true,
};

/// What the player takes from a cover.
#[derive(Debug, Clone)]
pub struct Look {
    pub mesh: Pixels,
    pub blur: Pixels,
    /// The brightest spot of `blur`, 0 to 1 as a grey: how much shade white text needs on it.
    pub blur_light: f32,
    /// The seed for a scheme, when the cover has a colour to give.
    pub accent: Option<u32>,
}

/// The settings a cover's look depends on.
#[derive(Debug, Clone, Copy, PartialEq)]
pub struct LookOptions {
    /// `player_blur`: 1 unless changed.
    pub blur: f32,
    pub swatch: ArtworkSwatch,
    pub vivid: bool,
}

impl Default for LookOptions {
    fn default() -> LookOptions {
        LookOptions {
            blur: 1.0,
            swatch: ArtworkSwatch::default(),
            vivid: false,
        }
    }
}

#[derive(Debug, Clone, PartialEq, Eq, Hash)]
enum Want {
    Art(String, u32),
    /// With the blur in hundredths.
    Look(String, u32, u8, bool),
}

impl Want {
    fn look(url: &str, o: LookOptions) -> Want {
        let blur = (o.blur.clamp(0.0, 4.0) * 100.0).round() as u32;
        Want::Look(url.into(), blur, o.swatch as u8, o.vivid)
    }
}

#[derive(Clone)]
enum Got {
    Art(Pixels),
    Look(Look),
}

struct Kept {
    got: Got,
    bytes: usize,
    used: u64,
}

#[derive(Default)]
struct Inner {
    /// Asked for and not begun; the newest is fetched first.
    waiting: Vec<(Want, LookOptions)>,
    busy: HashSet<Want>,
    kept: HashMap<Want, Kept>,
    bytes: usize,
    failed: HashMap<Want, Instant>,
    clock: u64,
    revision: u64,
    closed: bool,
}

type Shared = (Mutex<Inner>, Condvar);
/// Where a picture's bytes come from; `None` when they don't.
pub type Fetch = Arc<dyn Fn(&str) -> Option<Vec<u8>> + Send + Sync>;

pub struct Covers(Arc<Shared>);

fn lock(shared: &Shared) -> MutexGuard<'_, Inner> {
    shared.0.lock().unwrap_or_else(PoisonError::into_inner)
}

impl Default for Covers {
    /// From YouTube's picture hosts only, over HTTPS.
    fn default() -> Covers {
        Covers::with(Arc::new(|url| {
            fetch_avatar_with(url, from_peer_thumbnail, LIMITS).ok()
        }))
    }
}

impl Covers {
    pub fn with(fetch: Fetch) -> Covers {
        let shared = Arc::new(Shared::default());
        for _ in 0..WORKERS {
            let (shared, fetch) = (shared.clone(), fetch.clone());
            std::thread::spawn(move || work(&shared, &fetch));
        }
        Covers(shared)
    }

    /// The cover, `side` px square.
    pub fn art(&self, url: &str, side: u32) -> Option<Pixels> {
        match self.ask(Want::Art(url.into(), side), LookOptions::default())? {
            Got::Art(p) => Some(p),
            Got::Look(_) => None,
        }
    }

    /// The colours of a cover; `Some(None)` when it couldn't be had, and `None` while it is on its way.
    pub fn look(&self, url: &str, options: LookOptions) -> Option<Option<Look>> {
        let want = Want::look(url, options);
        match self.ask(want.clone(), options) {
            Some(Got::Look(l)) => Some(Some(l)),
            _ => lock(&self.0).failed.contains_key(&want).then_some(None),
        }
    }

    /// Grows whenever a cover came, or one that didn't may be asked for again.
    pub fn revision(&self) -> u64 {
        let mut s = lock(&self.0);
        let failed = s.failed.len();
        s.failed.retain(|_, t| t.elapsed() < TRY_AGAIN);
        if s.failed.len() < failed {
            s.revision += 1;
        }
        s.revision
    }

    fn ask(&self, want: Want, options: LookOptions) -> Option<Got> {
        let mut s = lock(&self.0);
        s.clock += 1;
        let now = s.clock;
        if let Some(k) = s.kept.get_mut(&want) {
            k.used = now;
            return Some(k.got.clone());
        }
        // [Covers::revision] forgets a failure once it is time to try again.
        if s.failed.contains_key(&want) || s.busy.contains(&want) {
            return None;
        }
        s.waiting.retain(|(w, _)| *w != want);
        s.waiting.push((want, options));
        if s.waiting.len() > WAITING {
            s.waiting.remove(0);
        }
        self.0.1.notify_one();
        None
    }
}

impl Drop for Covers {
    fn drop(&mut self) {
        lock(&self.0).closed = true;
        self.0.1.notify_all();
    }
}

fn work(shared: &Shared, fetch: &Fetch) {
    loop {
        let (want, options) = {
            let mut s = lock(shared);
            loop {
                if s.closed {
                    return;
                }
                if let Some(next) = s.waiting.pop() {
                    s.busy.insert(next.0.clone());
                    break next;
                }
                s = shared.1.wait(s).unwrap_or_else(PoisonError::into_inner);
            }
        };
        // A picture that breaks its decoder is one that didn't come; the worker goes on.
        let made =
            std::panic::catch_unwind(std::panic::AssertUnwindSafe(|| make(&want, options, fetch)));
        let mut s = lock(shared);
        s.busy.remove(&want);
        match made.ok().flatten() {
            Some((got, bytes)) => s.keep(want, got, bytes),
            None => {
                s.failed.insert(want, Instant::now());
            }
        }
    }
}

impl Inner {
    fn keep(&mut self, want: Want, got: Got, bytes: usize) {
        self.clock += 1;
        let used = self.clock;
        self.bytes += bytes;
        if let Some(old) = self.kept.insert(want, Kept { got, bytes, used }) {
            self.bytes -= old.bytes;
        }
        while self.bytes > KEPT_BYTES && self.kept.len() > 1 {
            let oldest = self.kept.iter().min_by_key(|(_, k)| k.used);
            let Some(oldest) = oldest.map(|(w, _)| w.clone()) else {
                break;
            };
            if let Some(gone) = self.kept.remove(&oldest) {
                self.bytes -= gone.bytes;
            }
        }
        self.revision += 1;
    }
}

fn make(want: &Want, options: LookOptions, fetch: &Fetch) -> Option<(Got, usize)> {
    match want {
        Want::Art(url, side) => {
            let cover = square(&fetch(&hi_res(url, *side))?)?;
            let rgba = cover.resize_exact(*side, *side, FilterType::Triangle);
            let rgba = rgba.to_rgba8().into_raw();
            let bytes = rgba.len();
            Some((Got::Art(Pixels::from_rgba(*side, *side, rgba)), bytes))
        }
        Want::Look(url, ..) => {
            let cover = square(&fetch(&hi_res(url, SOURCE))?)?;
            let look = look_of(&cover, url, options)?;
            Some((Got::Look(look), 256 * 1024))
        }
    }
}

/// The player's colours from a square cover; `url` is the address it came with.
pub fn look_of(cover: &DynamicImage, url: &str, options: LookOptions) -> Option<Look> {
    let small = |side| picture(&cover.resize_exact(side, side, FilterType::Triangle));
    let accent = accent(
        &Palette::of(&small(FOR_ACCENT)?),
        options.swatch,
        options.vivid,
    );
    // Android blurs the drawn mesh by 32 dp; here a copy a tenth of the window's size is blurred as much, once.
    let field = rgba(&mesh(&small(FOR_MESH)?, url))?;
    let field = DynamicImage::from(field).resize_exact(128, 80, FilterType::Triangle);
    let field = blur(&field, 1.85 * options.blur.clamp(0.3, 2.0));
    let soft = DynamicImage::from(rgba(&blurred(&small(FOR_BLUR)?, options.blur))?);
    let side = (FOR_BLUR as f32 / BLUR_ZOOM).round() as u32;
    let edge = (FOR_BLUR - side) / 2;
    let soft = soft.crop_imm(edge, edge, side, side).to_rgba8();
    let lights = soft.pixels().map(|p| grey(p.0));
    Some(Look {
        blur_light: lights.fold(0.0, f32::max),
        mesh: pixels(field),
        blur: pixels(soft),
        accent,
    })
}

/// The grey as light as a colour (WCAG's luminance), 0 to 1.
fn grey([r, g, b, _]: [u8; 4]) -> f32 {
    let linear = |c: u8| (f32::from(c) / 255.0).powf(2.2);
    (0.2126 * linear(r) + 0.7152 * linear(g) + 0.0722 * linear(b)).powf(1.0 / 2.2)
}

fn pixels(img: RgbaImage) -> Pixels {
    Pixels::from_rgba(img.width(), img.height(), img.into_raw())
}

fn picture(img: &DynamicImage) -> Option<Picture> {
    let img = img.to_rgb8();
    let argb = |p: &image::Rgb<u8>| u32::from_be_bytes([255, p[0], p[1], p[2]]);
    let all = img.pixels().map(argb).collect();
    Picture::new(img.width() as usize, img.height() as usize, all)
}

fn rgba(p: &Picture) -> Option<RgbaImage> {
    let bytes = p.pixels().iter().flat_map(|c| {
        let [a, r, g, b] = c.to_be_bytes();
        [r, g, b, a]
    });
    RgbaImage::from_raw(p.width() as u32, p.height() as u32, bytes.collect())
}
