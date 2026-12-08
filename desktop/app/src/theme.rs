//! Android's theme, ported: `Theme.kt` (`PrismViolet`, `AccentSwatches`, `isNeutralSeed`, `hsl`, `neutralScheme`,
//! `schemeFromSeed` with `exact = false`, `tonalScheme`, `prismTypography`), `Spectrum.kt` (`InkLevels`,
//! `contrastRatio`, `readableOn`, `toHsl`), `ColorMath.kt` (all but `Readability`), `Tokens.kt` (`PrismUi` corners,
//! defaults only) and `WindowLayout.kt` (width classes). Colours are sRGB-encoded floats, as Compose's; Rune gets
//! linear ones through [Srgb::to_rune].

use rune::tok::TextStyle;

/// A colour as Compose holds it: sRGB-encoded channels, 0 to 1.
#[derive(Debug, Clone, Copy, PartialEq)]
pub struct Srgb {
    pub r: f32,
    pub g: f32,
    pub b: f32,
    pub a: f32,
}

/// Compose packs an sRGB colour into 8 bits a channel.
fn byte(c: f32) -> u32 {
    (c.clamp(0.0, 1.0) * 255.0 + 0.5) as u32
}

impl Srgb {
    pub fn from_argb(c: u32) -> Srgb {
        let ch = |shift: u32| ((c >> shift) & 0xFF) as f32 / 255.0;
        Srgb {
            r: ch(16),
            g: ch(8),
            b: ch(0),
            a: ch(24),
        }
    }

    pub fn to_argb(self) -> u32 {
        (byte(self.a) << 24) | (byte(self.r) << 16) | (byte(self.g) << 8) | byte(self.b)
    }

    pub fn alpha(self, a: f32) -> Srgb {
        Srgb { a, ..self }
    }

    pub fn to_rune(self) -> rune::Color {
        let lin = |c: f32| {
            if c <= 0.04045 {
                c / 12.92
            } else {
                ((c + 0.055) / 1.055).powf(2.4)
            }
        };
        rune::Color {
            r: lin(self.r),
            g: lin(self.g),
            b: lin(self.b),
            a: self.a,
        }
    }

    /// Compose's `Color(r, g, b, a)` in sRGB: each channel kept to 8 bits.
    fn packed(r: f32, g: f32, b: f32, a: f32) -> Srgb {
        Srgb::from_argb((byte(a) << 24) | (byte(r) << 16) | (byte(g) << 8) | byte(b))
    }

    /// Compose's `Color.luminance()`: sRGB's transfer function in double, the sum as a float.
    fn luminance(self) -> f32 {
        let eotf = |x: f32| {
            let x = x as f64;
            if x >= 0.04045 {
                ((x + 0.055) / 1.055).powf(2.4)
            } else {
                x / 12.92
            }
        };
        ((0.2126 * eotf(self.r) + 0.7152 * eotf(self.g) + 0.0722 * eotf(self.b)) as f32)
            .clamp(0.0, 1.0)
    }

    /// `Spectrum.kt`'s `Color.toHsl()`.
    fn to_hsl(self) -> (f32, f32, f32) {
        let (r, g, b) = (self.r, self.g, self.b);
        let mx = r.max(g.max(b));
        let mn = r.min(g.min(b));
        let l = (mx + mn) / 2.0;
        let d = mx - mn;
        if d < 1e-6 {
            return (0.0, 0.0, l);
        }
        let s = d / (1.0 - (2.0 * l - 1.0).abs());
        let h = if mx == r {
            60.0 * kmod((g - b) / d, 6.0)
        } else if mx == g {
            60.0 * ((b - r) / d + 2.0)
        } else {
            60.0 * ((r - g) / d + 4.0)
        };
        ((h + 360.0) % 360.0, s.clamp(0.0, 1.0), l.clamp(0.0, 1.0))
    }

    /// Compose's `Color.hsl`.
    fn hsl(h: f32, s: f32, l: f32, alpha: f32) -> Srgb {
        let f = |n: f32| {
            let k = (n + h / 30.0) % 12.0;
            let a = s * l.min(1.0 - l);
            l - a * (-1.0f32).max((k - 3.0).min(9.0 - k).min(1.0))
        };
        Srgb::packed(f(0.0), f(8.0), f(4.0), alpha)
    }
}

/// Kotlin's `Float.mod`: the remainder with the divisor's sign.
fn kmod(a: f32, b: f32) -> f32 {
    let r = a % b;
    if r != 0.0 && (r < 0.0) != (b < 0.0) {
        r + b
    } else {
        r
    }
}

/// Java's `Math.round(float)`: half up.
fn round(x: f32) -> i32 {
    (x as f64 + 0.5).floor() as i32
}

pub const PRISM_VIOLET: u32 = 0xFF7C5CFF;

pub const ACCENT_SWATCHES: [u32; 12] = [
    0xFF7C5CFF, 0xFFFF3B5C, 0xFFFF6B35, 0xFFFFB627, 0xFF2EC27E, 0xFF00B4D8, 0xFF3A86FF, 0xFFE056FD,
    0xFFFF5D8F, 0xFF9BE15D, 0xFFB08968, 0xFFFFFFFF,
];

/// `ColorMath.kt`: colour arithmetic on plain ARGB values. Hues are 0 to 360, everything else 0 to 1.
pub mod color_math {
    use super::{kmod, round};

    pub fn argb(a: i32, r: i32, g: i32, b: i32) -> u32 {
        let c = |v: i32| v.clamp(0, 255) as u32;
        (c(a) << 24) | (c(r) << 16) | (c(g) << 8) | c(b)
    }

    pub fn alpha(c: u32) -> u32 {
        (c >> 24) & 0xFF
    }

    pub fn red(c: u32) -> u32 {
        (c >> 16) & 0xFF
    }

    pub fn green(c: u32) -> u32 {
        (c >> 8) & 0xFF
    }

    pub fn blue(c: u32) -> u32 {
        c & 0xFF
    }

    /// `#3A86FF`, `3a86ff`, `#38F` (each digit doubled) or `#AARRGGBB`; spaces ignored.
    pub fn parse_hex(text: &str) -> Option<u32> {
        let t: String = text
            .trim()
            .strip_prefix('#')
            .unwrap_or(text.trim())
            .chars()
            .filter(|c| *c != ' ')
            .collect();
        if t.is_empty() || !t.chars().all(|c| c.is_ascii_hexdigit()) {
            return None;
        }
        match t.len() {
            3 => {
                let d: Vec<u32> = t.chars().map(|c| c.to_digit(16).unwrap() * 17).collect();
                Some(0xFF00_0000 | (d[0] << 16) | (d[1] << 8) | d[2])
            }
            6 => Some(0xFF00_0000 | u32::from_str_radix(&t, 16).ok()?),
            8 => u32::from_str_radix(&t, 16).ok(),
            _ => None,
        }
    }

    /// `#3A86FF`, alpha left out when opaque.
    pub fn to_hex(c: u32) -> String {
        if alpha(c) == 0xFF {
            format!("#{:06X}", c & 0xFF_FFFF)
        } else {
            format!("#{:02X}{:06X}", alpha(c), c & 0xFF_FFFF)
        }
    }

    fn channels(c: u32) -> (f32, f32, f32) {
        (
            red(c) as f32 / 255.0,
            green(c) as f32 / 255.0,
            blue(c) as f32 / 255.0,
        )
    }

    pub fn to_hsv(c: u32) -> [f32; 3] {
        let (r, g, b) = channels(c);
        let mx = r.max(g.max(b));
        let mn = r.min(g.min(b));
        let d = mx - mn;
        let h = if d < 1e-6 {
            0.0
        } else if mx == r {
            60.0 * kmod((g - b) / d, 6.0)
        } else if mx == g {
            60.0 * ((b - r) / d + 2.0)
        } else {
            60.0 * ((r - g) / d + 4.0)
        };
        [
            (h + 360.0) % 360.0,
            if mx <= 0.0 { 0.0 } else { d / mx },
            mx,
        ]
    }

    pub fn from_hsv(h: f32, s: f32, v: f32, alpha: u8) -> u32 {
        let hh = ((h % 360.0) + 360.0) % 360.0;
        let ss = s.clamp(0.0, 1.0);
        let vv = v.clamp(0.0, 1.0);
        let c = vv * ss;
        let x = c * (1.0 - (kmod(hh / 60.0, 2.0) - 1.0).abs());
        let m = vv - c;
        let (r, g, b) = match (hh / 60.0) as i32 {
            0 => (c, x, 0.0),
            1 => (x, c, 0.0),
            2 => (0.0, c, x),
            3 => (0.0, x, c),
            4 => (x, 0.0, c),
            _ => (c, 0.0, x),
        };
        argb(
            alpha as i32,
            round((r + m) * 255.0),
            round((g + m) * 255.0),
            round((b + m) * 255.0),
        )
    }

    pub fn to_hsl(c: u32) -> [f32; 3] {
        let (r, g, b) = channels(c);
        let mx = r.max(g.max(b));
        let mn = r.min(g.min(b));
        let d = mx - mn;
        let l = (mx + mn) / 2.0;
        let s = if d < 1e-6 {
            0.0
        } else {
            d / (1.0 - (2.0 * l - 1.0).abs())
        };
        [to_hsv(c)[0], s.clamp(0.0, 1.0), l.clamp(0.0, 1.0)]
    }

    pub fn from_hsl(h: f32, s: f32, l: f32, alpha: u8) -> u32 {
        let ll = l.clamp(0.0, 1.0);
        let ss = s.clamp(0.0, 1.0);
        let v = ll + ss * ll.min(1.0 - ll);
        let sv = if v <= 0.0 { 0.0 } else { 2.0 * (1.0 - ll / v) };
        from_hsv(h, sv, v, alpha)
    }

    /// WCAG relative luminance.
    pub fn luminance(c: u32) -> f64 {
        let ch = |v: u32| {
            let s = v as f64 / 255.0;
            if s <= 0.04045 {
                s / 12.92
            } else {
                ((s + 0.055) / 1.055).powf(2.4)
            }
        };
        0.2126 * ch(red(c)) + 0.7152 * ch(green(c)) + 0.0722 * ch(blue(c))
    }

    /// WCAG 2 contrast ratio, 1 to 21.
    pub fn contrast(a: u32, b: u32) -> f64 {
        let la = luminance(a) + 0.05;
        let lb = luminance(b) + 0.05;
        la.max(lb) / la.min(lb)
    }

    /// [a] to [b] by [t].
    pub fn mix(a: u32, b: u32, t: f32) -> u32 {
        let u = t.clamp(0.0, 1.0);
        let m = |x: u32, y: u32| round(x as f32 + (y as i32 - x as i32) as f32 * u);
        argb(
            m(alpha(a), alpha(b)),
            m(red(a), red(b)),
            m(green(a), green(b)),
            m(blue(a), blue(b)),
        )
    }
}

/// `ColorUtils.colorToHSL`.
fn color_to_hsl(c: u32) -> (f32, f32, f32) {
    let rf = color_math::red(c) as f32 / 255.0;
    let gf = color_math::green(c) as f32 / 255.0;
    let bf = color_math::blue(c) as f32 / 255.0;
    let max = rf.max(gf.max(bf));
    let min = rf.min(gf.min(bf));
    let delta = max - min;
    let l = (max + min) / 2.0;
    let (mut h, s) = if max == min {
        (0.0, 0.0)
    } else {
        let h = if max == rf {
            ((gf - bf) / delta) % 6.0
        } else if max == gf {
            (bf - rf) / delta + 2.0
        } else {
            (rf - gf) / delta + 4.0
        };
        (h, delta / (1.0 - (2.0 * l - 1.0).abs()))
    };
    h = (h * 60.0) % 360.0;
    if h < 0.0 {
        h += 360.0;
    }
    (h.clamp(0.0, 360.0), s.clamp(0.0, 1.0), l.clamp(0.0, 1.0))
}

/// `ColorUtils.HSLToColor`.
fn hsl_to_color(h: f32, s: f32, l: f32) -> u32 {
    let c = (1.0 - (2.0 * l - 1.0).abs()) * s;
    let m = l - 0.5 * c;
    let x = c * (1.0 - ((h / 60.0 % 2.0) - 1.0).abs());
    let v = |f: f32| round(255.0 * f).clamp(0, 255);
    let (r, g, b) = match h as i32 / 60 {
        0 => (v(c + m), v(x + m), v(m)),
        1 => (v(x + m), v(c + m), v(m)),
        2 => (v(m), v(c + m), v(x + m)),
        3 => (v(m), v(x + m), v(c + m)),
        4 => (v(x + m), v(m), v(c + m)),
        5 | 6 => (v(c + m), v(m), v(x + m)),
        _ => (0, 0, 0),
    };
    color_math::argb(255, r, g, b)
}

/// `Theme.kt:54`: hue wrapped, saturation and lightness clamped, rounded to 8 bits.
pub fn hsl(h: f32, s: f32, l: f32) -> Srgb {
    Srgb::from_argb(hsl_to_color(
        ((h % 360.0) + 360.0) % 360.0,
        s.clamp(0.0, 1.0),
        l.clamp(0.0, 1.0),
    ))
}

/// Greys have no hue to build a scheme around, so they get a neutral one.
pub fn is_neutral_seed(argb: u32) -> bool {
    let (_, s, l) = color_to_hsl(argb);
    s < 0.08 || l > 0.97 || l < 0.03
}

/// WCAG 2 contrast ratio between two opaque colours, 1 to 21.
pub fn contrast_ratio(a: Srgb, b: Srgb) -> f32 {
    let la = a.luminance() + 0.05;
    let lb = b.luminance() + 0.05;
    la.max(lb) / la.min(lb)
}

/// [color] with its lightness moved just far enough to reach [min_ratio] against [background].
pub fn readable_on(color: Srgb, background: Srgb, min_ratio: f32) -> Srgb {
    if contrast_ratio(color, background) >= min_ratio {
        return color;
    }
    let (h, s, l) = color.to_hsl();
    let target = if background.luminance() < 0.18 {
        1.0
    } else {
        0.0
    };
    let end = Srgb::hsl(h, s, target, color.a);
    if contrast_ratio(end, background) < min_ratio {
        return end;
    }
    let (mut near, mut far) = (l, target);
    for _ in 0..24 {
        let mid = (near + far) / 2.0;
        if contrast_ratio(Srgb::hsl(h, s, mid, color.a), background) >= min_ratio {
            far = mid;
        } else {
            near = mid;
        }
    }
    Srgb::hsl(h, s, far, color.a)
}

/// Every role `tonalScheme` sets.
#[derive(Debug, Clone, Copy, PartialEq)]
pub struct Scheme {
    pub primary: Srgb,
    pub on_primary: Srgb,
    pub primary_container: Srgb,
    pub on_primary_container: Srgb,
    pub inverse_primary: Srgb,
    pub secondary: Srgb,
    pub on_secondary: Srgb,
    pub secondary_container: Srgb,
    pub on_secondary_container: Srgb,
    pub tertiary: Srgb,
    pub on_tertiary: Srgb,
    pub tertiary_container: Srgb,
    pub on_tertiary_container: Srgb,
    pub background: Srgb,
    pub on_background: Srgb,
    pub surface: Srgb,
    pub on_surface: Srgb,
    pub surface_variant: Srgb,
    pub on_surface_variant: Srgb,
    pub surface_tint: Srgb,
    pub inverse_surface: Srgb,
    pub inverse_on_surface: Srgb,
    pub outline: Srgb,
    pub outline_variant: Srgb,
    pub surface_bright: Srgb,
    pub surface_dim: Srgb,
    pub surface_container_lowest: Srgb,
    pub surface_container_low: Srgb,
    pub surface_container: Srgb,
    pub surface_container_high: Srgb,
    pub surface_container_highest: Srgb,
}

/// `InkLevels`: secondary ink, quiet ink and hairlines at Standard, Medium and High contrast.
const INK_SECONDARY: [f32; 3] = [0.60, 0.72, 0.84];
const INK_QUIET: [f32; 3] = [0.38, 0.52, 0.68];
const INK_LINE: [f32; 3] = [0.09, 0.14, 0.22];

impl Scheme {
    /// Secondary text.
    pub fn ink2(&self, contrast: usize) -> Srgb {
        self.on_background.alpha(INK_SECONDARY[contrast.min(2)])
    }

    /// Tertiary text and quiet icons.
    pub fn ink3(&self, contrast: usize) -> Srgb {
        self.on_background.alpha(INK_QUIET[contrast.min(2)])
    }

    pub fn hairline(&self, contrast: usize) -> Srgb {
        self.on_background.alpha(INK_LINE[contrast.min(2)])
    }
}

const WHITE: Srgb = Srgb {
    r: 1.0,
    g: 1.0,
    b: 1.0,
    a: 1.0,
};

const BLACK: Srgb = Srgb {
    r: 0.0,
    g: 0.0,
    b: 0.0,
    a: 1.0,
};

/// White or any grey: white accents in dark mode, near-black ink in light mode. No tint anywhere.
fn neutral_scheme(dark: bool, pure_black: bool) -> Scheme {
    let g = |l: f32| hsl(0.0, 0.0, l);
    if dark {
        let bg = if pure_black { BLACK } else { g(0.055) };
        Scheme {
            primary: WHITE,
            on_primary: g(0.08),
            primary_container: g(0.26),
            on_primary_container: WHITE,
            inverse_primary: g(0.20),
            secondary: g(0.82),
            on_secondary: g(0.10),
            secondary_container: g(0.22),
            on_secondary_container: g(0.95),
            tertiary: g(0.70),
            on_tertiary: g(0.10),
            tertiary_container: g(0.24),
            on_tertiary_container: g(0.95),
            background: bg,
            on_background: g(0.95),
            surface: bg,
            on_surface: g(0.95),
            surface_variant: g(0.20),
            on_surface_variant: g(0.74),
            surface_tint: WHITE,
            inverse_surface: g(0.93),
            inverse_on_surface: g(0.12),
            outline: g(0.45),
            outline_variant: g(0.26),
            surface_bright: g(if pure_black { 0.16 } else { 0.20 }),
            surface_dim: bg,
            surface_container_lowest: if pure_black { BLACK } else { g(0.04) },
            surface_container_low: g(if pure_black { 0.05 } else { 0.085 }),
            surface_container: g(if pure_black { 0.07 } else { 0.105 }),
            surface_container_high: g(if pure_black { 0.10 } else { 0.135 }),
            surface_container_highest: g(if pure_black { 0.13 } else { 0.165 }),
        }
    } else {
        let bg = g(0.985);
        Scheme {
            primary: g(0.12),
            on_primary: WHITE,
            primary_container: g(0.88),
            on_primary_container: g(0.08),
            inverse_primary: WHITE,
            secondary: g(0.34),
            on_secondary: WHITE,
            secondary_container: g(0.90),
            on_secondary_container: g(0.10),
            tertiary: g(0.45),
            on_tertiary: WHITE,
            tertiary_container: g(0.90),
            on_tertiary_container: g(0.10),
            background: bg,
            on_background: g(0.08),
            surface: bg,
            on_surface: g(0.08),
            surface_variant: g(0.91),
            on_surface_variant: g(0.34),
            surface_tint: g(0.12),
            inverse_surface: g(0.16),
            inverse_on_surface: g(0.95),
            outline: g(0.52),
            outline_variant: g(0.82),
            surface_bright: bg,
            surface_dim: g(0.88),
            surface_container_lowest: WHITE,
            surface_container_low: g(0.965),
            surface_container: g(0.95),
            surface_container_high: g(0.93),
            surface_container_highest: g(0.905),
        }
    }
}

fn tonal_scheme(seed: u32, dark: bool, pure_black: bool) -> Scheme {
    if is_neutral_seed(seed) {
        return neutral_scheme(dark, pure_black);
    }
    let (h, s, _) = color_to_hsl(seed);
    let s = s.clamp(0.30, 0.92);
    let n = 0.10;
    if dark {
        let bg = if pure_black {
            BLACK
        } else {
            hsl(h, n * 1.4, 0.055)
        };
        Scheme {
            primary: hsl(h, s, 0.76),
            on_primary: hsl(h, s, 0.14),
            primary_container: hsl(h, s * 0.75, 0.30),
            on_primary_container: hsl(h, s, 0.92),
            inverse_primary: hsl(h, s, 0.42),
            secondary: hsl(h, s * 0.35, 0.76),
            on_secondary: hsl(h, s * 0.35, 0.16),
            secondary_container: hsl(h, s * 0.30, 0.26),
            on_secondary_container: hsl(h, s * 0.35, 0.92),
            tertiary: hsl(h + 45.0, s * 0.6, 0.78),
            on_tertiary: hsl(h + 45.0, s * 0.6, 0.16),
            tertiary_container: hsl(h + 45.0, s * 0.5, 0.28),
            on_tertiary_container: hsl(h + 45.0, s * 0.6, 0.92),
            background: bg,
            on_background: hsl(h, n, 0.93),
            surface: bg,
            on_surface: hsl(h, n, 0.93),
            surface_variant: hsl(h, n * 1.5, 0.20),
            on_surface_variant: hsl(h, n * 1.2, 0.74),
            surface_tint: hsl(h, s, 0.76),
            inverse_surface: hsl(h, n, 0.92),
            inverse_on_surface: hsl(h, n, 0.12),
            outline: hsl(h, n, 0.45),
            outline_variant: hsl(h, n, 0.26),
            surface_bright: hsl(h, n * 1.4, if pure_black { 0.16 } else { 0.20 }),
            surface_dim: bg,
            surface_container_lowest: if pure_black {
                BLACK
            } else {
                hsl(h, n * 1.4, 0.04)
            },
            surface_container_low: hsl(h, n * 1.4, if pure_black { 0.05 } else { 0.085 }),
            surface_container: hsl(h, n * 1.4, if pure_black { 0.07 } else { 0.105 }),
            surface_container_high: hsl(h, n * 1.4, if pure_black { 0.10 } else { 0.135 }),
            surface_container_highest: hsl(h, n * 1.4, if pure_black { 0.13 } else { 0.165 }),
        }
    } else {
        let bg = hsl(h, 0.30, 0.985);
        Scheme {
            primary: hsl(h, s, 0.42),
            on_primary: WHITE,
            primary_container: hsl(h, s, 0.90),
            on_primary_container: hsl(h, s, 0.14),
            inverse_primary: hsl(h, s, 0.78),
            secondary: hsl(h, s * 0.30, 0.40),
            on_secondary: WHITE,
            secondary_container: hsl(h, s * 0.40, 0.90),
            on_secondary_container: hsl(h, s * 0.35, 0.14),
            tertiary: hsl(h + 45.0, s * 0.6, 0.40),
            on_tertiary: WHITE,
            tertiary_container: hsl(h + 45.0, s * 0.6, 0.90),
            on_tertiary_container: hsl(h + 45.0, s * 0.6, 0.14),
            background: bg,
            on_background: hsl(h, n, 0.10),
            surface: bg,
            on_surface: hsl(h, n, 0.10),
            surface_variant: hsl(h, 0.18, 0.91),
            on_surface_variant: hsl(h, n, 0.34),
            surface_tint: hsl(h, s, 0.42),
            inverse_surface: hsl(h, n, 0.18),
            inverse_on_surface: hsl(h, n, 0.95),
            outline: hsl(h, n, 0.52),
            outline_variant: hsl(h, n, 0.82),
            surface_bright: bg,
            surface_dim: hsl(h, 0.15, 0.88),
            surface_container_lowest: WHITE,
            surface_container_low: hsl(h, 0.30, 0.965),
            surface_container: hsl(h, 0.28, 0.95),
            surface_container_high: hsl(h, 0.25, 0.93),
            surface_container_highest: hsl(h, 0.22, 0.905),
        }
    }
}

/// `schemeFromSeed` with `exact = false` and `minRatio = 4.5`: Prism's tone of [seed], every colour text sits on
/// checked for contrast.
pub fn scheme_from_seed(seed: u32, dark: bool, pure_black: bool) -> Scheme {
    const MIN: f32 = 4.5;
    let c = tonal_scheme(seed, dark, pure_black);
    let primary = readable_on(c.primary, c.background, MIN);
    Scheme {
        primary,
        surface_tint: primary,
        on_primary: readable_on(c.on_primary, primary, MIN),
        on_primary_container: readable_on(c.on_primary_container, c.primary_container, MIN),
        secondary: readable_on(c.secondary, c.background, MIN),
        on_secondary_container: readable_on(c.on_secondary_container, c.secondary_container, MIN),
        tertiary: readable_on(c.tertiary, c.background, MIN),
        on_tertiary_container: readable_on(c.on_tertiary_container, c.tertiary_container, MIN),
        on_surface_variant: readable_on(c.on_surface_variant, c.background, MIN),
        ..c
    }
}

/// The first-run screens' scheme: the mockups' defaults (Prism Violet, dark, not pure black).
pub fn first_run_scheme() -> Scheme {
    scheme_from_seed(PRISM_VIOLET, true, false)
}

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum TypeRole {
    DisplayLarge,
    DisplayMedium,
    DisplaySmall,
    HeadlineLarge,
    HeadlineMedium,
    HeadlineSmall,
    TitleLarge,
    TitleMedium,
    TitleSmall,
    BodyLarge,
    BodyMedium,
    BodySmall,
    LabelLarge,
    LabelMedium,
    LabelSmall,
}

/// `prismTypography` (`Theme.kt:284-304`): size, line height and weight; tracking in points (em × size).
pub fn type_style(role: TypeRole) -> TextStyle {
    use TypeRole::*;
    let (size, line, weight, em) = match role {
        DisplayLarge => (56.0, 60.0, 200.0, -0.03),
        DisplayMedium => (44.0, 50.0, 200.0, -0.025),
        DisplaySmall => (36.0, 42.0, 200.0, -0.02),
        HeadlineLarge => (36.0, 42.0, 200.0, -0.02),
        HeadlineMedium => (28.0, 34.0, 300.0, -0.015),
        HeadlineSmall => (24.0, 30.0, 300.0, -0.01),
        TitleLarge => (22.0, 28.0, 300.0, -0.01),
        TitleMedium => (16.0, 22.0, 500.0, -0.003),
        TitleSmall => (14.0, 20.0, 500.0, 0.0),
        BodyLarge => (16.0, 22.0, 400.0, 0.0),
        BodyMedium => (14.5, 20.0, 400.0, 0.0),
        BodySmall => (13.0, 18.0, 400.0, 0.003),
        LabelLarge => (14.0, 18.0, 500.0, 0.01),
        LabelMedium => (12.5, 16.0, 500.0, 0.02),
        LabelSmall => (11.5, 14.0, 500.0, 0.05),
    };
    TextStyle {
        line_height: line,
        tracking: em * size,
        ..TextStyle::new(size, weight)
    }
}

/// `PrismUi`'s corners at their defaults (the Corners and Density settings come with Settings).
pub mod ui {
    pub const TILE: f32 = 16.0;
    pub const CARD: f32 = 22.0;
    pub const ART: f32 = 14.0;
    pub const SMALL_ART: f32 = 10.0;
    pub const PILL: f32 = 999.0;
    pub const CARD_WIDTH: f32 = 152.0;
}

/// Material's window width classes (600 / 840).
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum WidthClass {
    Compact,
    Medium,
    Expanded,
}

/// The window's shape, so screens lay themselves out for its size (`WindowLayout.kt`).
#[derive(Debug, Clone, Copy, PartialEq)]
pub struct WindowLayout {
    pub width: f32,
    pub height: f32,
}

impl WindowLayout {
    pub fn width_class(&self) -> WidthClass {
        if self.width >= 840.0 {
            WidthClass::Expanded
        } else if self.width >= 600.0 {
            WidthClass::Medium
        } else {
            WidthClass::Compact
        }
    }

    pub fn landscape(&self) -> bool {
        self.width > self.height
    }

    /// A navigation rail instead of a bottom bar.
    pub fn rail(&self) -> bool {
        self.width_class() != WidthClass::Compact
    }

    /// The player's cover and controls beside lyrics or up next.
    pub fn two_pane_player(&self) -> bool {
        (self.landscape() && self.width_class() != WidthClass::Compact)
            || self.width_class() == WidthClass::Expanded
    }

    /// A list and the page it opens side by side.
    pub fn list_detail(&self) -> bool {
        self.width_class() == WidthClass::Expanded
    }
}

/// The window's smallest size: always EXPANDED until the slice that builds MEDIUM lowers it.
pub const MIN_WINDOW: (f32, f32) = (840.0, 600.0);
