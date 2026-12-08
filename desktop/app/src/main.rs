use prism_desktop::run::{POLL, SERVICES, Services, data_dir, init_state, pc_name};
use prism_desktop::theme::MIN_WINDOW;
use prism_desktop::{OUTFIT, view};
use std::sync::Arc;
use std::time::{SystemTime, UNIX_EPOCH};

fn main() {
    // No data folder or no db: nothing to show yet (a start-up error page needs a design).
    let Some(dir) = data_dir(std::env::var_os("LOCALAPPDATA").as_deref()) else {
        std::process::exit(1);
    };
    let name = pc_name(std::env::var_os("COMPUTERNAME").as_deref());
    let Ok(services) = Services::start(&dir, &name) else {
        std::process::exit(1);
    };
    let services = Arc::new(services);
    // D-043: the server starts with the app once a phone is paired.
    if services.has_paired() {
        let _ = services.start_link();
    }
    let _ = SERVICES.set(services.clone());

    let app = rune::App::new(rune::AppSpec {
        fonts: &[OUTFIT],
        families: ("Outfit", "ui-monospace"),
        min_size: Some(MIN_WINDOW),
        ..rune::AppSpec::new("Prism", (1280.0, 800.0), init_state, view)
    })
    .titlebar(rune::Titlebar::new(prism_desktop::shell::TITLE_BAR));
    let handle = app.handle();
    std::thread::spawn(move || {
        loop {
            std::thread::sleep(POLL);
            let snap = services.snapshot();
            let now = SystemTime::now()
                .duration_since(UNIX_EPOCH)
                .map_or(0, |d| d.as_millis() as u64);
            handle.update_if(move |s, _| s.observe(&snap, now));
        }
    });
    app.run();
}
