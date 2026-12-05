use prism_desktop::{OUTFIT, State, view};

fn main() {
    rune::run(rune::AppSpec {
        fonts: &[OUTFIT],
        families: ("Outfit", "ui-monospace"),
        ..rune::AppSpec::new("Prism", (1280.0, 800.0), State::default, view)
    });
}
