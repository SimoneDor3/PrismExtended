//! A cover's own colours, as Android takes them: `androidx.palette` 1.0.0 (Apache-2.0; its quantizer, targets and default
//! filter, with 16 colours) and `Theme.kt`'s `pickSwatch` for the accent, and `Backdrop.kt`'s mesh and blurred cover for
//! the player's background. All of it on a small copy of the cover: Android's are 160 px for the accent, 120 for the mesh
//! and 128 for the blur.

use super::color_math::{self, argb, blue, green, luminance, red};
use super::{color_to_hsl, hsl_to_color, round};

/// Opaque ARGB pixels, row by row.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct Picture {
    width: usize,
    height: usize,
    pixels: Vec<u32>,
}

impl Picture {
    /// `None` when it is empty, or `pixels` is not `width` × `height`.
    pub fn new(width: usize, height: usize, pixels: Vec<u32>) -> Option<Picture> {
        let fits = !pixels.is_empty() && width.checked_mul(height) == Some(pixels.len());
        fits.then_some(Picture {
            width,
            height,
            pixels,
        })
    }

    pub fn width(&self) -> usize {
        self.width
    }

    pub fn height(&self) -> usize {
        self.height
    }

    pub fn pixels(&self) -> &[u32] {
        &self.pixels
    }
}

// ---------------------------------------------------------------- androidx.palette

/// `Palette.Builder`'s defaults: this many colours, from a picture of at most this many pixels.
const COLORS: usize = 16;
const AREA: usize = 112 * 112;

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub struct Swatch {
    pub rgb: u32,
    /// How many pixels it stands for.
    pub population: u32,
}

/// `Palette.from(cover).generate()`.
#[derive(Debug, Clone, Default, PartialEq, Eq)]
pub struct Palette {
    pub swatches: Vec<Swatch>,
    pub dominant: Option<Swatch>,
    pub light_vibrant: Option<Swatch>,
    pub vibrant: Option<Swatch>,
    pub dark_vibrant: Option<Swatch>,
    pub light_muted: Option<Swatch>,
    pub muted: Option<Swatch>,
    pub dark_muted: Option<Swatch>,
}

/// `Target`: least, wanted and most.
type Range = [f32; 3];
const VIBRANT: Range = [0.35, 1.0, 1.0];
const MUTED: Range = [0.0, 0.3, 0.4];
const LIGHT: Range = [0.55, 0.74, 1.0];
const NORMAL: Range = [0.3, 0.5, 0.7];
const DARK: Range = [0.0, 0.26, 0.45];

impl Palette {
    pub fn of(cover: &Picture) -> Palette {
        let swatches = quantize(&scaled_down(cover));
        // The first of equals, here and below.
        let first_most = |top: Swatch, s: Swatch| match s.population > top.population {
            true => s,
            false => top,
        };
        let dominant = swatches.iter().copied().reduce(first_most);
        let most = dominant.map_or(1, |s| s.population) as f32;
        let mut used = Vec::new();
        let mut pick = |sat: Range, light: Range| {
            let mut best: Option<(f32, Swatch)> = None;
            for s in &swatches {
                let (_, hs, hl) = color_to_hsl(s.rgb);
                let inside = |v: f32, r: Range| v >= r[0] && v <= r[2];
                if !inside(hs, sat) || !inside(hl, light) || used.contains(&s.rgb) {
                    continue;
                }
                let score = 0.24 * (1.0 - (hs - sat[1]).abs())
                    + 0.52 * (1.0 - (hl - light[1]).abs())
                    + 0.24 * (s.population as f32 / most);
                if best.is_none_or(|(top, _)| score > top) {
                    best = Some((score, *s));
                }
            }
            let best = best.map(|(_, s)| s);
            used.extend(best.map(|s| s.rgb));
            best
        };
        // In this order: a colour one has taken is not given to the next.
        Palette {
            light_vibrant: pick(VIBRANT, LIGHT),
            vibrant: pick(VIBRANT, NORMAL),
            dark_vibrant: pick(VIBRANT, DARK),
            light_muted: pick(MUTED, LIGHT),
            muted: pick(MUTED, NORMAL),
            dark_muted: pick(MUTED, DARK),
            dominant,
            swatches,
        }
    }
}

/// `Bitmap.createScaledBitmap` without a filter: the nearest pixels.
fn scaled_down(p: &Picture) -> Vec<u32> {
    if p.pixels.len() <= AREA {
        return p.pixels.clone();
    }
    let ratio = (AREA as f64 / p.pixels.len() as f64).sqrt();
    let side = |n: usize| (n as f64 * ratio).ceil() as usize;
    let (w, h) = (side(p.width), side(p.height));
    // The pixel under the middle of the new one; between two, Android's drawing takes the first.
    let from = |at: usize, to: usize, of: usize| ((2 * at + 1) * of - 1) / (2 * to);
    (0..h)
        .flat_map(|y| {
            let row = from(y, h, p.height) * p.width;
            (0..w).map(move |x| p.pixels[row + from(x, w, p.width)])
        })
        .collect()
}

/// A colour in 5 bits a channel, `[r, g, b]`.
type Small = [u8; 3];

fn full(c: Small) -> u32 {
    argb(255, c[0] as i32 * 8, c[1] as i32 * 8, c[2] as i32 * 8)
}

/// `Palette.DEFAULT_FILTER`: no near-black, near-white, or the oranges close to skin.
fn allowed(rgb: u32) -> bool {
    let (h, s, l) = color_to_hsl(rgb);
    l > 0.05 && l < 0.95 && !((10.0..=37.0).contains(&h) && s <= 0.82)
}

/// `ColorCutQuantizer`: the box of all colours is cut in two, the biggest box first, until there are [COLORS].
fn quantize(pixels: &[u32]) -> Vec<Swatch> {
    let mut counts = vec![0u32; 1 << 15];
    for p in pixels {
        counts[((red(*p) >> 3 << 10) | (green(*p) >> 3 << 5) | (blue(*p) >> 3)) as usize] += 1;
    }
    let mut colors: Vec<(Small, u32)> = counts
        .iter()
        .enumerate()
        .filter(|(_, n)| **n > 0)
        .map(|(c, n)| {
            let part = |shift: usize| (c >> shift & 31) as u8;
            ([part(10), part(5), part(0)], *n)
        })
        .filter(|(c, _)| allowed(full(*c)))
        .collect();
    if colors.len() <= COLORS {
        let swatch = |(c, population): &(Small, u32)| Swatch {
            rgb: full(*c),
            population: *population,
        };
        return colors.iter().map(swatch).collect();
    }
    let mut boxes = Heap(vec![Cut::of(&colors, 0, colors.len())]);
    while boxes.0.len() < COLORS {
        let Some(b) = boxes.poll() else { break };
        // As Android: a box of one colour ends it, and is left out.
        if b.end - b.start < 2 {
            break;
        }
        let at = b.split(&mut colors);
        boxes.offer(Cut::of(&colors, at, b.end));
        boxes.offer(Cut::of(&colors, b.start, at));
    }
    boxes
        .0
        .iter()
        .map(|b| b.average(&colors))
        .filter(|s| allowed(s.rgb))
        .collect()
}

/// `Vbox`: the colours from `start` to before `end`.
#[derive(Clone, Copy)]
struct Cut {
    start: usize,
    end: usize,
    /// Each channel's extent.
    sides: [u32; 3],
}

impl Cut {
    fn of(colors: &[(Small, u32)], start: usize, end: usize) -> Cut {
        let sides = [0, 1, 2].map(|ch| {
            let channel = || colors[start..end].iter().map(|(c, _)| c[ch] as u32);
            channel().max().unwrap_or(0) - channel().min().unwrap_or(0) + 1
        });
        Cut { start, end, sides }
    }

    fn volume(&self) -> u32 {
        self.sides.iter().product()
    }

    /// Orders the colours along the longest side; the second half of the pixels starts at the answer.
    fn split(&self, colors: &mut [(Small, u32)]) -> usize {
        let [r, g, b] = self.sides;
        let order = if r >= g && r >= b {
            [0, 1, 2]
        } else if g >= r && g >= b {
            [1, 0, 2]
        } else {
            [2, 1, 0]
        };
        let mine = &mut colors[self.start..self.end];
        mine.sort_unstable_by_key(|(c, _)| order.map(|ch| c[ch]));
        let half = mine.iter().map(|(_, n)| n).sum::<u32>() / 2;
        let mut count = 0;
        let last = mine.iter().position(|(_, n)| {
            count += n;
            count >= half
        });
        self.start + last.unwrap_or(0).min(mine.len() - 2) + 1
    }

    fn average(&self, colors: &[(Small, u32)]) -> Swatch {
        let mine = &colors[self.start..self.end];
        let population: u32 = mine.iter().map(|(_, n)| n).sum();
        let mean = [0, 1, 2].map(|ch| {
            let sum: u32 = mine.iter().map(|(c, n)| c[ch] as u32 * n).sum();
            round(sum as f32 / population as f32) as u8
        });
        Swatch {
            rgb: full(mean),
            population,
        }
    }
}

/// Java's `PriorityQueue`, the biggest box first: the swatches come out in its own order, which decides between equals.
struct Heap(Vec<Cut>);

impl Heap {
    fn offer(&mut self, b: Cut) {
        self.0.push(b);
        let mut k = self.0.len() - 1;
        while k > 0 {
            let parent = (k - 1) / 2;
            if self.0[k].volume() <= self.0[parent].volume() {
                break;
            }
            self.0.swap(k, parent);
            k = parent;
        }
    }

    fn poll(&mut self) -> Option<Cut> {
        if self.0.is_empty() {
            return None;
        }
        let top = self.0.swap_remove(0);
        let (mut k, n) = (0, self.0.len());
        while k < n / 2 {
            let mut child = 2 * k + 1;
            if child + 1 < n && self.0[child].volume() < self.0[child + 1].volume() {
                child += 1;
            }
            if self.0[k].volume() >= self.0[child].volume() {
                break;
            }
            self.0.swap(k, child);
            k = child;
        }
        Some(top)
    }
}

// ---------------------------------------------------------------- the accent

/// Which of the cover's colours the accent takes (Android's setting of the same name).
#[derive(Debug, Clone, Copy, Default, PartialEq, Eq)]
pub enum ArtworkSwatch {
    #[default]
    Vibrant,
    Muted,
    Dominant,
}

/// The least of a cover's pixels a swatch needs to be its accent, not a speck.
const MIN_SHARE: f32 = 0.02;
/// A cover's colour this pale is its grey.
const GREY: f32 = 0.15;

/// `pickSwatch`: the seed for [super::scheme_from_seed]. `vivid` ("Always colorful") gives a grey cover a colour too.
/// `None` when the cover has none to give.
pub fn accent(p: &Palette, which: ArtworkSwatch, vivid: bool) -> Option<u32> {
    let total = p.swatches.iter().map(|s| s.population).sum::<u32>().max(1);
    let least = total as f32 * MIN_SHARE;
    let big = |s: Option<Swatch>| s.filter(|s| s.population as f32 >= least);
    let picked = match which {
        ArtworkSwatch::Vibrant => big(p.vibrant)
            .or(big(p.light_vibrant))
            .or(p.dominant)
            .or(p.muted),
        ArtworkSwatch::Muted => big(p.muted)
            .or(big(p.light_muted))
            .or(big(p.dark_muted))
            .or(p.dominant),
        ArtworkSwatch::Dominant => p.dominant.or(p.vibrant).or(p.muted),
    }?;
    let [h, s, l] = color_math::to_hsl(picked.rgb);
    Some(if vivid {
        color_math::from_hsl(h, s.max(0.55), l.clamp(0.35, 0.7), 255)
    } else if s < GREY {
        color_math::from_hsl(0.0, 0.0, l, 255)
    } else {
        picked.rgb
    })
}

// ---------------------------------------------------------------- the player's background

/// The mesh is this many cells a side, drawn as a picture this many pixels a side.
const GRID: usize = 6;
const TEXTURE: usize = 32;
/// White type over this luminance reads at about 4.5:1.
const CEILING: f64 = 0.18;
/// The blurred cover gets at least a third black on top.
const BLUR_CEILING: f64 = 0.40;

/// `meshOf`: the cover as a small smooth field of its colours, dark enough for white type, its foot first. `url` is the
/// cover's address: it decides how the rows are turned, so that the field never looks like the cover's reflection.
pub fn mesh(cover: &Picture, url: &str) -> Picture {
    let (w, h) = (cover.width, cover.height);
    let (cols, rows) = (GRID.min(w), GRID.min(h));
    let mut sums = vec![[0u64; 4]; rows * cols];
    for (i, p) in cover.pixels.iter().enumerate() {
        let (x, y) = (i % w, i / w);
        let cell = &mut sums[(h - 1 - y) * rows / h * cols + x * cols / w];
        for (sum, v) in cell.iter_mut().zip([red(*p), green(*p), blue(*p), 1]) {
            *sum += v as u64;
        }
    }
    let grid: Vec<u32> = sums
        .iter()
        .map(|[r, g, b, n]| {
            let mean = |sum: &u64| (sum / n.max(&1)) as i32;
            let (h, s, l) = color_to_hsl(argb(255, mean(r), mean(g), mean(b)));
            under_ceiling(h, (s * 1.12).min(1.0), l.max(0.045))
        })
        .collect();
    let seed = url
        .encode_utf16()
        .fold(0i32, |h, c| h.wrapping_mul(31).wrapping_add(c as i32));
    let mut random = XorWow::new(seed);
    let mirror = random.next() < 0;
    let shift = random.below(cols);
    let cell = |row: usize, x: usize| {
        let x = match row {
            0 => x,
            _ if mirror => (cols - 1 - x + shift) % cols,
            _ => (x + shift) % cols,
        };
        grid[row * cols + x]
    };
    // The two cells a pixel lies between, and how far it is from the first.
    let between = |at: usize, cells: usize| {
        let f = (at as f32 + 0.5) / TEXTURE as f32 * cells as f32 - 0.5;
        let first = (f.floor() as i32).clamp(0, cells as i32 - 1) as usize;
        let t = (f - first as f32).clamp(0.0, 1.0);
        (first, (first + 1).min(cells - 1), t * t * (3.0 - 2.0 * t))
    };
    let mut pixels = Vec::with_capacity(TEXTURE * TEXTURE);
    for y in 0..TEXTURE {
        let (y0, y1, down) = between(y, rows);
        for x in 0..TEXTURE {
            let (x0, x1, across) = between(x, cols);
            let row = |y| color_math::mix(cell(y, x0), cell(y, x1), across);
            pixels.push(color_math::mix(row(y0), row(y1), down));
        }
    }
    Picture {
        width: TEXTURE,
        height: TEXTURE,
        pixels,
    }
}

/// `ceiled`: the lightness comes down until white type reads on it; hue and saturation stay.
fn under_ceiling(h: f32, s: f32, l: f32) -> u32 {
    let c = hsl_to_color(h, s, l);
    if luminance(c) <= CEILING {
        return c;
    }
    let (mut lo, mut hi) = (0.0, l);
    for _ in 0..12 {
        let mid = (lo + hi) / 2.0;
        if luminance(hsl_to_color(h, s, mid)) > CEILING {
            hi = mid;
        } else {
            lo = mid;
        }
    }
    hsl_to_color(h, s, lo)
}

/// Kotlin's `Random(seed)`.
struct XorWow {
    /// x, y, z, w, v.
    s: [i32; 5],
    addend: i32,
}

impl XorWow {
    fn new(seed: i32) -> XorWow {
        let sign = seed >> 31;
        let addend = (seed << 10) ^ ((sign as u32) >> 4) as i32;
        let mut r = XorWow {
            s: [seed, sign, 0, 0, !seed],
            addend,
        };
        for _ in 0..64 {
            r.next();
        }
        r
    }

    fn next(&mut self) -> i32 {
        let [x, y, z, w, v] = self.s;
        let t = x ^ ((x as u32) >> 2) as i32;
        let t = t ^ (t << 1) ^ v ^ (v << 4);
        self.s = [y, z, w, v, t];
        self.addend = self.addend.wrapping_add(362_437);
        t.wrapping_add(self.addend)
    }

    /// `nextInt(n)`, for the few cells there are: Kotlin draws again only in the last n of 2^31 values.
    fn below(&mut self, n: usize) -> usize {
        let n = n as u32;
        if n.is_power_of_two() {
            let bits = n.trailing_zeros();
            return (self.next() as u32).checked_shr(32 - bits).unwrap_or(0) as usize;
        }
        loop {
            let bits = (self.next() as u32) >> 1;
            let v = bits % n;
            if bits - v + (n - 1) <= i32::MAX as u32 {
                return v as usize;
            }
        }
    }
}

/// `buildBlur`: the cover blurred, and no brighter than white type can stand once the player's shade is on it. `strength` is
/// the listener's setting, 0.4 to 1.8, and 1 unless changed.
pub fn blurred(cover: &Picture, strength: f32) -> Picture {
    let step = round(strength.clamp(0.4, 1.8) * 10.0) as f32;
    let short = cover.width.min(cover.height);
    let radius = round(short as f32 / 12.0 * step / 10.0).max(1) as usize;
    let mut out = box_blur(cover, 3, radius);
    for p in &mut out.pixels {
        let lum = luminance(*p);
        if lum > BLUR_CEILING {
            // Luminance goes roughly with the 2.2th power of the channels.
            let k = (BLUR_CEILING / lum).powf(1.0 / 2.2) as f32;
            let ch = |v: u32| round(v as f32 * k);
            *p = argb(255, ch(red(*p)), ch(green(*p)), ch(blue(*p)));
        }
    }
    out
}

/// `Blur.kt`'s `boxBlur`: `passes` along the rows and the columns, the edge pixels going on outside the picture.
fn box_blur(p: &Picture, passes: usize, radius: usize) -> Picture {
    let (w, h) = (p.width, p.height);
    let mut out = p.clone();
    if w < 2 || h < 2 {
        return out;
    }
    let win = (radius * 2 + 1) as u32;
    let mut line = Vec::new();
    let mut pass = |px: &mut [u32], start: usize, step: usize, n: usize| {
        line.clear();
        line.extend((0..n).map(|i| px[start + i * step]));
        let at = |i: isize| line[i.clamp(0, n as isize - 1) as usize];
        let r = radius as isize;
        let mut sum = [0u32; 3];
        let parts = |c: u32| [red(c), green(c), blue(c)];
        for i in -r..=r {
            let c = parts(at(i));
            (0..3).for_each(|ch| sum[ch] += c[ch]);
        }
        for i in 0..n {
            let [r8, g8, b8] = sum.map(|s| (s / win) as i32);
            px[start + i * step] = argb(255, r8, g8, b8);
            let (gone, new) = (parts(at(i as isize - r)), parts(at(i as isize + r + 1)));
            (0..3).for_each(|ch| sum[ch] = sum[ch] + new[ch] - gone[ch]);
        }
    };
    for _ in 0..passes {
        (0..h).for_each(|y| pass(&mut out.pixels, y * w, 1, w));
        (0..w).for_each(|x| pass(&mut out.pixels, x, w, h));
    }
    out
}
