//! Android's look on the PC: the colours are in [prism_core::palette], and here are `prismTypography`, `Tokens.kt` (`PrismUi`
//! corners, defaults only) and `WindowLayout.kt` (width classes). Rune gets linear colours through [ToRune].

pub use prism_core::palette::{
    ACCENT_SWATCHES, PRISM_VIOLET, Scheme, Srgb, color_math, contrast_ratio, first_run_scheme, hsl,
    is_neutral_seed, readable_on, scheme_from_seed,
};
use rune::tok::TextStyle;

/// Rune wants linear channels.
pub trait ToRune {
    fn to_rune(self) -> rune::Color;
}

impl ToRune for Srgb {
    fn to_rune(self) -> rune::Color {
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
