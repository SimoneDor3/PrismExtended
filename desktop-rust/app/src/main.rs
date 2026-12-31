// Without a console window beside Prism's own; while developing, the console shows what goes wrong.
#![cfg_attr(not(debug_assertions), windows_subsystem = "windows")]

use prism_desktop::Port as _;
use prism_desktop::run::{POLL, Services, data_dir, init_state, pc_name};
use prism_desktop::single::{self, Taken};
use prism_desktop::theme::MIN_WINDOW;
use prism_desktop::{OUTFIT, announcement, view};
use std::sync::Arc;
use std::time::{SystemTime, UNIX_EPOCH};

fn main() {
    // No data folder or no db: nothing to show yet (a start-up error page needs a design), so the reason is told.
    let Some(dir) = data_dir(std::env::var_os("LOCALAPPDATA").as_deref()) else {
        tell("LOCALAPPDATA is not set, so there is no data folder");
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
            tell(&format!("the data folder could not be used: {e}"));
            std::process::exit(1);
        }
    };
    let name = pc_name(std::env::var_os("COMPUTERNAME").as_deref());
    let services = match Services::start(&dir, &name) {
        Ok(s) => Arc::new(s),
        Err(e) => {
            tell(&e.to_string());
            std::process::exit(1);
        }
    };
    // D-043: the server starts with the app once a phone is paired.
    if services.has_paired()
        && let Err(e) = services.start_link()
    {
        eprintln!("Prism: the link server could not start: {e}");
    }
    let player = services.clone();
    std::thread::spawn(move || start_player(&player));
    // The account's library is read as the app starts, as on Android.
    services.pages(prism_core::pages::Ask::Shown);
    services.pages(prism_core::pages::Ask::Home);
    let media = prism_desktop::media::start(services.clone());
    let first = services.clone();

    let app = rune::App::new(rune::AppSpec {
        fonts: &[OUTFIT],
        families: ("Outfit", "ui-monospace"),
        min_size: Some(MIN_WINDOW),
        // `App::init` below builds the state; this one is never called.
        on_key: Some(prism_desktop::player::on_key),
        ..rune::AppSpec::new("Prism", (1280.0, 800.0), || unreachable!(), view)
    })
    .init(move || init_state(first))
    .on_window(media)
    // The process ends without dropping anything.
    .on_quit(|s, _| s.quitting())
    .titlebar(rune::Titlebar::new(prism_desktop::shell::TITLE_BAR));
    let handle = app.handle();
    std::thread::spawn(move || {
        loop {
            services.wait_for_news(POLL);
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
                if let Some(said) = s.player.said.take() {
                    tx.announce(said, rune::LiveRegion::Polite);
                }
                if let Some(said) = s.search.said.take() {
                    tx.announce(said, rune::LiveRegion::Polite);
                }
                if let Some(said) = s.pages.said.take() {
                    tx.announce(said, rune::LiveRegion::Polite);
                }
                if std::mem::take(&mut s.player.recoloured) {
                    // One cover's colours fade into the next one's, though no press caused it.
                    tx.animated();
                }
                changed
            });
        }
    });
    app.run();
}

/// Off the window's thread, which doesn't wait for mpv. Without its player Prism still opens; what is missing is told
/// until there is a page for it.
fn start_player(services: &Services) {
    if let Err(e) = services.start_player() {
        tell(&format!("the player could not start: {e}"));
    }
    // A song to try the player with, where YouTube turns a search away: `cargo run -p prism-desktop -- --play <video id>`.
    #[cfg(debug_assertions)]
    if let [_, flag, id] = &std::env::args().collect::<Vec<_>>()[..]
        && flag == "--play"
    {
        services.play_song(prism_core::ytm::model::Song::new(id.clone(), id.clone()));
    }
}

/// Prints what went wrong, and outside development shows it in a box, as there is no console then.
fn tell(what: &str) {
    eprintln!("Prism: {what}");
    #[cfg(all(windows, not(debug_assertions)))]
    {
        use windows_sys::Win32::UI::WindowsAndMessaging::{MB_ICONERROR, MB_OK, MessageBoxW};
        let wide = |s: &str| s.encode_utf16().chain([0]).collect::<Vec<u16>>();
        let (text, title) = (
            wide(&format!("Something went wrong: {what}")),
            wide("Prism"),
        );
        // SAFETY: both strings end in a zero and live until the box closes; it belongs to no window.
        unsafe {
            MessageBoxW(
                std::ptr::null_mut(),
                text.as_ptr(),
                title.as_ptr(),
                MB_OK | MB_ICONERROR,
            )
        };
    }
}
