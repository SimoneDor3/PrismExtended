use prism_desktop::run::{POLL, Services, data_dir, init_state, pc_name};
use prism_desktop::single::{self, Taken};
use prism_desktop::theme::MIN_WINDOW;
use prism_desktop::{OUTFIT, announcement, view};
use std::sync::Arc;
use std::time::{SystemTime, UNIX_EPOCH};

fn main() {
    // No data folder or no db: nothing to show yet (a start-up error page needs a design), so the reason is printed.
    let Some(dir) = data_dir(std::env::var_os("LOCALAPPDATA").as_deref()) else {
        eprintln!("Prism: LOCALAPPDATA is not set, so there is no data folder");
        std::process::exit(1);
    };
    // Held until the window closes. Before the db and the link: both belong to one Prism at a time.
    let _only = match single::claim(&dir) {
        Ok(only) => only,
        Err(Taken::By(pid)) => {
            if !pid.is_some_and(single::show) {
                eprintln!("Prism: already running");
            }
            return;
        }
        Err(Taken::Io(e)) => {
            eprintln!("Prism: the data folder could not be used: {e}");
            std::process::exit(1);
        }
    };
    let name = pc_name(std::env::var_os("COMPUTERNAME").as_deref());
    let services = match Services::start(&dir, &name) {
        Ok(s) => Arc::new(s),
        Err(e) => {
            eprintln!("Prism: {e}");
            std::process::exit(1);
        }
    };
    // D-043: the server starts with the app once a phone is paired.
    if services.has_paired()
        && let Err(e) = services.start_link()
    {
        eprintln!("Prism: the link server could not start: {e}");
    }
    let first = services.clone();

    let app = rune::App::new(rune::AppSpec {
        fonts: &[OUTFIT],
        families: ("Outfit", "ui-monospace"),
        min_size: Some(MIN_WINDOW),
        // `App::init` below builds the state; this one is never called.
        ..rune::AppSpec::new("Prism", (1280.0, 800.0), || unreachable!(), view)
    })
    .init(move || init_state(first))
    .titlebar(rune::Titlebar::new(prism_desktop::shell::TITLE_BAR));
    let handle = app.handle();
    std::thread::spawn(move || {
        loop {
            std::thread::sleep(POLL);
            let snap = services.snapshot();
            let now = SystemTime::now()
                .duration_since(UNIX_EPOCH)
                .map_or(0, |d| d.as_millis() as u64);
            handle.update_if(move |s, tx| {
                let before = s.screen.clone();
                let changed = s.observe(&snap, now);
                if let Some(said) = announcement(&before, &s.screen) {
                    tx.announce(said, rune::LiveRegion::Polite);
                }
                changed
            });
        }
    });
    app.run();
}
