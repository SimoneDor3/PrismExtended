//! Prism Desktop's UI. The window lives in `main.rs`; the view is here so headless tests can drive it.

pub mod screens {
    pub mod welcome;
}

pub use screens::welcome::view;

/// Prism's own typeface, the Android app's file.
pub const OUTFIT: &[u8] = include_bytes!("../../../app/src/main/res/font/outfit.ttf");

/// The way in the listener picked on Welcome. (Where it leads comes with Pair, S1.5.)
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum Choice {
    SignIn,
    WithoutAccount,
}

#[derive(Default)]
pub struct State {
    pub choice: Option<Choice>,
}
