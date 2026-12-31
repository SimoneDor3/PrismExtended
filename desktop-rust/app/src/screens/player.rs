//! The player (design/player.md, mockups player-*.png) and the mini player over the pages (system.md, home-default-dark.png).

use crate::State;
use crate::covers::{LARGE, SMALL};
use crate::pages::{Menu, PLAYER_MORE, like_words};
use crate::player::{
    Ask, Background, Grab, HEADING, Layout, MINI, PLAY, Pane, Player, QUEUE, ROW, Row, SEEK_STEP,
    Times, TitleAlign, UNDO, row_key, time,
};
use crate::screens::pages::{MORE_ICON, heart_icon, is_open};
use crate::shell::{TITLE_BAR, glyph};
use crate::theme::{Scheme, ToRune, ui};
use prism_core::player::queue::{Item, Repeat};
use prism_core::stream::is_video_id;
use prism_core::ytm::model::Song;
use rune::tok::TextStyle;
use rune::{
    Align, Color, Cursor, Curve, Drag, Easing, El, GrowthSpec, HasPopup, Icon, LiveRegion,
    LoopSpec, Phase, ScrollSpec, SurfaceFit, Transition, Tx, col, el, icon, row, text,
};
use std::f32::consts::{FRAC_PI_2, PI};

glyph!(CHEVRON, "ChevronDown");
glyph!(PREVIOUS, "Previous");
glyph!(NEXT, "Next");
glyph!(PLAY_ICON, "Play");
glyph!(PAUSE, "Pause");
glyph!(LYRICS, "Lyrics");
glyph!(UP_NEXT, "Queue");
glyph!(HANDLE, "DragHandle");
glyph!(CLOSE, "Close");
glyph!(SHUFFLE, "Shuffle");
glyph!(REPEAT, "Repeat");

/// Behind a cover whose colours are not here (`PlayerFallbackBackdrop`).
const FALLBACK: u32 = 0x060609;
/// The light: the progress line and the play button's ring.
const LIGHT: [u32; 5] = [0xff3b5c, 0xffb627, 0x2ec27e, 0x3a86ff, 0x7c5cff];
const WARN: u32 = 0xffd3a1;
/// Quieter text. The background is darkest at its foot, so text up there and in the pane needs more light for 4.5:1.
pub const INK_LOW: f32 = 0.78;
pub const INK_HIGH: f32 = 0.96;
/// The light on the playing song's row.
pub const NOW_LIGHT: f32 = 0.06;

const MINI_HEIGHT: f32 = 78.0;
/// What a page keeps free at its foot for the mini player.
pub const MINI_SPACE: f32 = MINI_HEIGHT + 2.0 * MINI_EDGE;
const MINI_EDGE: f32 = 18.0;

pub(crate) fn rgb(c: u32) -> Color {
    let [_, r, g, b] = c.to_be_bytes().map(|v| f32::from(v) / 255.0);
    crate::theme::Srgb { r, g, b, a: 1.0 }.to_rune()
}

fn white(a: f32) -> Color {
    Color {
        r: 1.0,
        g: 1.0,
        b: 1.0,
        a,
    }
}

fn black(a: f32) -> Color {
    Color {
        r: 0.0,
        g: 0.0,
        b: 0.0,
        a,
    }
}

pub(crate) fn style(size: f32, weight: f32, line: f32) -> TextStyle {
    TextStyle {
        line_height: line,
        ..TextStyle::new(size, weight)
    }
}

/// Figures that keep their width, for times that run.
pub(crate) fn figures(size: f32) -> TextStyle {
    TextStyle {
        features: "'tnum' 1",
        ..style(size, 400.0, 18.0)
    }
}

/// Prism's light, from left to right.
pub(crate) fn spectrum(e: El) -> El {
    let stops = LIGHT.iter().enumerate();
    let stops: Vec<_> = stops.map(|(i, c)| (i as f32 / 4.0, rgb(*c))).collect();
    e.linear_gradient(FRAC_PI_2, stops)
}

pub(crate) fn button(key: impl Into<String>, label: impl Into<String>) -> El {
    el().key(key)
        .role("button")
        .label(label)
        .focusable(true)
        .press_on_return()
        .center()
}

/// A round button that shows only its icon until the pointer is on it.
fn icon_button(key: &str, label: &str, glyph: &'static Icon, side: f32, size: f32) -> El {
    button(key, label)
        .size(side, side)
        .radius(ui::PILL)
        .hover_fill(white(0.07))
        .press_fill(white(0.14))
        .child(icon(glyph, size))
}

fn cover(s: &State, song: &Song, side: f32, radius: f32) -> El {
    let px = if side > SMALL as f32 { LARGE } else { SMALL };
    let art = song.thumbnail.as_deref().and_then(|u| s.art(u, px));
    let tile = el()
        .size(side, side)
        .radius(radius)
        .fill(white(0.08))
        .a11y_hidden();
    match art {
        Some(p) => tile.pixels(&p),
        None => tile,
    }
}

/// The part of the progress line that has played.
fn light(width: f32, height: f32) -> El {
    spectrum(el().w_frac(width).h(height).radius(height / 2.0))
}

// ---------------------------------------------------------------- the background

/// The cover's colours over the whole window, title bar included (`PlayerBackdrop`).
pub fn backdrop(s: &State) -> El {
    let p = &s.player;
    let whole = || el().pin(Some(0.0), Some(0.0), Some(0.0), Some(0.0));
    let base = whole().a11y_hidden().fill(rgb(FALLBACK));
    let Some((url, _, look)) = &p.look else {
        return base;
    };
    let sharp = p.song().and_then(|s| s.thumbnail.as_deref());
    let sharp = sharp.filter(|_| p.prefs.cover_sharp && p.prefs.background == Background::Blur);
    let sharp = sharp.and_then(|url| s.art(url, LARGE));
    let (art, shade) = match p.prefs.background {
        Background::Mesh => (&look.mesh, vec![(0.0, 0.08), (0.55, 0.22), (1.0, 0.42)]),
        Background::Blur => {
            // `BlurredBackdrop`: the more the cover shows, the less black is on it.
            let k = 1.3 - 0.95 * p.prefs.backdrop_show.max(0.0);
            // Never less than white text needs on this cover's brightest spot.
            let light = if sharp.is_some() {
                1.0
            } else {
                look.blur_light
            };
            let least = blur_shade(light);
            let shade = [(0.0, 0.34), (0.55, 0.48), (1.0, 0.64)];
            let shade = shade.map(|(at, a)| (at, (a * k).min(0.9).max(least)));
            (sharp.as_ref().unwrap_or(&look.blur), shade.to_vec())
        }
    };
    let shade: Vec<_> = shade.into_iter().map(|(at, a)| (at, black(a))).collect();
    let fade = || Curve::tween(0.9, Easing::EASE_IN_OUT);
    // One cover's colours fade into the next one's.
    let art = whole()
        .key(format!("backdrop-{url}"))
        .pixels_fit(art, SurfaceFit::Fill)
        .transition(Transition::opacity())
        .transition_motion(fade(), fade());
    let base = base.child(art).child(whole().linear_gradient(PI, shade));
    // Below zero the background fades to black.
    match (p.prefs.backdrop_show / -0.25).clamp(0.0, 1.0) {
        0.0 => base,
        a => base.child(whole().fill(black(a))),
    }
}

/// The least black over a blurred cover as light as `light` for its text to read at 4.5:1.
pub fn blur_shade(light: f32) -> f32 {
    /// The lightest grey under [INK_LOW] that does.
    const LIGHTEST: f32 = 0.36;
    (1.0 - LIGHTEST / light.max(LIGHTEST)).max(0.0)
}

// ---------------------------------------------------------------- the player

/// How the window's size divides.
struct Sizes {
    left: f32,
    edge: f32,
    cover: f32,
}

fn sizes(p: &Player, (w, h): (f32, f32)) -> Sizes {
    let roomy = w >= 1100.0;
    let left = (w * 0.40625).clamp(376.0, 520.0);
    let edge = if roomy { 60.0 } else { 32.0 };
    // What stands above and below the cover at its side of the window.
    let most = if big_cover(p) {
        (h - TITLE_BAR - 2.0 * 64.0).min(w - left - 2.0 * edge)
    } else {
        (h - 440.0).min(360.0).min(left - 2.0 * edge)
    };
    Sizes {
        left,
        edge,
        cover: most.max(120.0),
    }
}

/// The Cover layout with nothing beside it.
fn big_cover(p: &Player) -> bool {
    p.prefs.layout == Layout::Cover && p.pane.is_none()
}

pub fn view(s: &State, window: (f32, f32)) -> El {
    let p = &s.player;
    let Some(song) = p.song() else {
        return el();
    };
    let z = sizes(p, window);
    let art = cover(s, song, z.cover, p.prefs.art_corners)
        .key("player-cover")
        .shadow(24.0, 60.0, black(0.47));
    let page = row()
        .key("player")
        .role("region")
        .label("Player")
        .w_full()
        .grow(1.0)
        .min_h(0.0)
        .color(white(1.0))
        .transition(Transition::offset(0.0, 48.0).combined(Transition::opacity()))
        .transition_motion(
            Curve::tween(0.42, Easing::EASE_OUT),
            Curve::tween(0.36, Easing::EASE_IN),
        );
    let controls = || {
        col()
            .w_full()
            .child(meta(s, song))
            .child(seek_line(p))
            .child(transport(p))
            .child(panes(p))
    };
    if big_cover(p) {
        let side = col().grow(1.0).h_full().center().child(art);
        let right = col()
            .w(z.left)
            .h_full()
            .pt(18.0)
            .pr(z.edge)
            .child(top_bar(p, song))
            .child(col().w_full().grow(1.0).justify_center().child(controls()));
        return page.child(side).child(right);
    }
    let left = col()
        .w(z.left)
        .h_full()
        .pt(18.0)
        .pl(z.edge + 4.0)
        .pr(z.edge - 4.0)
        .child(top_bar(p, song))
        .child(row().w_full().pt(14.0).justify_center().child(art))
        .child(controls());
    let edge = if window.0 >= 1100.0 { 80.0 } else { 24.0 };
    let right = col()
        .grow(1.0)
        .min_w(0.0)
        .h_full()
        .pl(if window.0 >= 1100.0 { 40.0 } else { 8.0 })
        .pr(edge)
        .child(match p.pane {
            Some(Pane::Lyrics) | None => no_lyrics(),
            Some(Pane::UpNext) => up_next(s),
        });
    page.child(left).child(right)
}

fn top_bar(p: &Player, song: &Song) -> El {
    let list = p.now.queue.source().title.as_str();
    let album = song.album.as_ref().filter(|_| p.prefs.from_album);
    let from = match album {
        _ if p.prefs.from_list && !list.is_empty() => playing_from(list),
        Some(album) => format!("From the album {}", album.title),
        None => String::new(),
    };
    row()
        .w_full()
        .h(36.0)
        .items_center()
        .child(
            icon_button("player-close", "Close the player", &CHEVRON, 44.0, 22.0)
                .on_press_tx(|s: &mut State, tx| s.close_player(tx.focus_visible(), tx)),
        )
        .child(
            text(from)
                .key("player-from")
                .font(style(14.0, 500.0, 18.0))
                .color(white(INK_HIGH))
                .align(Align::Center)
                .truncate()
                .grow(1.0)
                .min_w(0.0),
        )
        .child(el().size(44.0, 36.0))
}

fn playing_from(list: &str) -> String {
    format!("Playing from {list}")
}

/// The title and the artist, and beside them like and ⋯.
fn meta(s: &State, song: &Song) -> El {
    let p = &s.player;
    let center = p.prefs.title_align == TitleAlign::Center;
    let k = p.prefs.title_scale;
    let line = |t: El| {
        let t = t.w_full().truncate();
        if center { t.align(Align::Center) } else { t }
    };
    let title = TextStyle {
        tracking: -0.3 * k,
        ..style(30.0 * k, 300.0, 36.0 * k)
    };
    let words = col()
        .grow(1.0)
        .min_w(0.0)
        .child(line(
            text(song.title.clone())
                .key("player-title")
                .role("heading")
                .level(1)
                .font(title),
        ))
        .child(line(
            text(song.artist_text())
                .key("player-artist")
                .font(style(18.0 * k, 400.0, 24.0 * k))
                .color(white(INK_LOW)),
        ));
    let liked = s.pages.liked(song);
    let like = is_video_id(&song.id).then(|| {
        let song = song.clone();
        button("player-like", like_words(liked))
            .size(44.0, 44.0)
            .radius(ui::PILL)
            .fill(white(0.07))
            .hover_fill(white(0.14))
            .child(heart_icon(liked, 20.0))
            .on_press(move |s: &mut State| s.like(song.clone(), !liked))
    });
    let menu = Menu::Song(Box::new(song.clone()));
    let more = button(PLAYER_MORE, format!("More for {}", song.title))
        .has_popup(HasPopup::Menu)
        .expanded(is_open(s, &menu))
        .size(44.0, 44.0)
        .radius(ui::PILL)
        .fill(white(0.07))
        .hover_fill(white(0.14))
        .child(icon(&MORE_ICON, 20.0))
        .on_press(move |s: &mut State| {
            s.open_menu(menu.clone(), PLAYER_MORE.into(), PLAYER_MORE.into());
        });
    row()
        .w_full()
        .mt(24.0)
        .gap(8.0)
        .items_center()
        .child(words)
        .children(like)
        .child(more)
}

fn seek_line(p: &Player) -> El {
    let total = p.duration();
    let (at, end) = (p.position(), total.unwrap_or(0.0));
    let value = match total {
        Some(d) => format!("{} of {}", time(at), time(d)),
        None => time(at),
    };
    let bar = row()
        .key("player-seek")
        .role("slider")
        .label("Position in the song")
        .w_full()
        // The line is 4 px; what takes the pointer is taller.
        .h(24.0)
        .items_center()
        .cursor(Cursor::Pointer)
        .range_value(at, 0.0, end)
        .range_step(SEEK_STEP)
        .a11y_value(value)
        .disabled(total.is_none())
        .on_step(|s: &mut State, by, _| s.seek_by(f64::from(by) * SEEK_STEP))
        .on_step_limit(|s: &mut State, last, _| {
            // The end itself would be the next song.
            let end = s.player.duration().unwrap_or(0.0) - SEEK_STEP;
            s.seek_to(if last { end } else { 0.0 });
        })
        .on_set_value(|s: &mut State, to, _| s.seek_to(to))
        .on_drag(scrub)
        .child(
            el().w_full()
                .h(4.0)
                .radius(2.0)
                .fill(white(0.2))
                .child(light(p.progress(), 4.0).key("player-played")),
        );
    let (elapsed, left) = match p.prefs.times {
        Times::Both => (true, true),
        Times::Elapsed => (true, false),
        Times::Left => (false, true),
        Times::None => (false, false),
    };
    let number = |on: bool, t: String| {
        let t = text(if on { t } else { String::new() });
        // Equal sides, so that what stands between them is centred.
        t.font(figures(14.0)).color(white(INK_LOW)).min_w(56.0)
    };
    // Of whole seconds, so that the two times always add up.
    let left_over = |d: f64| format!("−{}", time((d.floor() - at.floor()).max(0.0)));
    let left_over = total.map_or(String::new(), left_over);
    let trouble = p.trouble();
    let wrong = trouble.is_some();
    let said = trouble.or_else(|| p.notice().map(str::to_owned));
    let aloud = said.is_some();
    let quality = p.now.quality.clone().unwrap_or_default();
    let status = text(said.unwrap_or(quality))
        .key("player-status")
        .role("status")
        .live_region(if aloud {
            LiveRegion::Polite
        } else {
            LiveRegion::Off
        })
        .font(style(14.0, 400.0, 18.0))
        .color(if wrong { rgb(WARN) } else { white(INK_LOW) })
        .align(Align::Center)
        .truncate()
        .grow(1.0)
        .min_w(0.0);
    col().w_full().mt(12.0).child(bar).child(
        row()
            .w_full()
            .gap(8.0)
            .child(number(elapsed, time(at)).key("player-elapsed"))
            .child(status)
            .child(number(left, left_over).key("player-left").align(Align::End)),
    )
}

fn scrub(s: &mut State, d: &mut Drag, _: &mut Tx) {
    let Some(total) = s.player.duration() else {
        return;
    };
    let to = f64::from((d.x / d.w.max(1.0)).clamp(0.0, 1.0)) * total;
    match d.phase {
        Phase::Down | Phase::Move => s.player.scrub = Some(to),
        Phase::Up => {
            s.player.scrub = None;
            if !d.cancelled() {
                s.seek_to(to);
            }
        }
    }
}

fn play_label(p: &Player) -> &'static str {
    if p.playing() { "Pause" } else { "Play" }
}

fn play_icon(p: &Player) -> &'static Icon {
    if p.playing() { &PAUSE } else { &PLAY_ICON }
}

/// Without a song to follow it only looks and reads as disabled: focus stays on it when the last one starts.
fn next_button(p: &Player, b: El) -> El {
    let last = p.now.queue.coming().is_none();
    b.aria_disabled(last)
        .opacity(if last { 0.3 } else { 1.0 })
        .on_press(State::next)
}

fn transport(p: &Player) -> El {
    // Round to its first colour again.
    let stops = (0..=5).map(|i| (i as f32 / 5.0, rgb(LIGHT[i % 5])));
    let stops: Vec<_> = stops.collect();
    let ring = el()
        .key("player-ring")
        .size(92.0, 92.0)
        .absolute(0.0, 0.0)
        .radius(ui::PILL)
        .conic_gradient([0.5, 0.5], 0.0, stops);
    let ring = if p.loading() {
        ring.looping(LoopSpec::rotation(1.2))
    } else {
        ring
    };
    let disc = el()
        .size(84.0, 84.0)
        .absolute(4.0, 4.0)
        .radius(ui::PILL)
        .fill(white(1.0))
        .center()
        .child(icon(play_icon(p), 40.0).color(black(1.0)));
    let play = button(PLAY, play_label(p))
        .size(92.0, 92.0)
        .radius(ui::PILL)
        .child(ring)
        .child(disc)
        .busy(p.loading())
        .description(if p.loading() { "Loading" } else { "" })
        .on_press(State::play_or_pause);
    let previous = icon_button("player-previous", "Previous", &PREVIOUS, 56.0, 34.0)
        .on_press(|s: &mut State| s.ask(Ask::Previous));
    let next = next_button(p, icon_button("player-next", "Next", &NEXT, 56.0, 34.0));
    let middle = row()
        .items_center()
        .gap(53.0)
        .child(previous)
        .child(play)
        .child(next);
    let line = row().w_full().mt(14.0).items_center();
    if !p.prefs.shuffle_repeat {
        return line.justify_center().child(middle);
    }
    let q = &p.now.queue;
    let mode = |key, label, glyph, on: bool| {
        let dot = el().size(4.0, 4.0).radius(2.0).absolute(20.0, 38.0);
        icon_button(key, label, glyph, 44.0, 24.0)
            .role("switch")
            .checked(on)
            .child(dot.fill(white(if on { 1.0 } else { 0.0 })))
    };
    let repeat = q.repeat();
    let said = match repeat {
        Repeat::Off => "Repeat",
        Repeat::All => "Repeat all",
        Repeat::One => "Repeat this song",
    };
    let one = text(if repeat == Repeat::One { "1" } else { "" })
        .font(style(10.0, 700.0, 12.0))
        .absolute(31.0, 6.0)
        .a11y_hidden();
    line.justify_between()
        .child(
            mode("player-shuffle", "Shuffle", &SHUFFLE, q.shuffled())
                .on_press(|s: &mut State| s.ask(Ask::Shuffle)),
        )
        .child(middle.gap(20.0))
        .child(
            mode("player-repeat", said, &REPEAT, repeat != Repeat::Off)
                .child(one)
                .on_press(|s: &mut State| s.ask(Ask::Repeat)),
        )
}

/// The capsule: what stands beside the cover.
fn panes(p: &Player) -> El {
    let line = row().w_full().mt(22.0).justify_center();
    if p.prefs.buttons.is_empty() {
        return line;
    }
    // Only in the Cover layout does a second press put the pane away.
    let (group, one) = match p.prefs.layout {
        Layout::Cover => ("group", "switch"),
        Layout::Standard | Layout::Lyrics => ("tablist", "tab"),
    };
    let capsule = row()
        .role(group)
        .label("Beside the cover")
        .px(14.0)
        .py(8.0)
        .gap(8.0)
        .radius(ui::PILL)
        .fill(white(0.1))
        .border(1.0, white(0.14));
    line.child(p.prefs.buttons.iter().fold(capsule, |capsule, pane| {
        let (key, label, glyph) = match pane {
            Pane::Lyrics => ("player-lyrics", "Lyrics", &LYRICS),
            Pane::UpNext => ("player-up-next", "Up next", &UP_NEXT),
        };
        let (pane, on) = (*pane, p.pane == Some(*pane));
        let b = icon_button(key, label, glyph, 52.0, 22.0)
            .size(52.0, 40.0)
            .role(one)
            .checked(on)
            .on_press(move |s: &mut State| s.show_pane(pane));
        capsule.child(if on { b.fill(white(0.16)) } else { b })
    }))
}

// ---------------------------------------------------------------- beside the cover

/// Until lyrics come (M3) no song has any here.
fn no_lyrics() -> El {
    col().w_full().pt(128.0).items_center().child(
        text("No lyrics for this song yet.")
            .key("player-message")
            .font(style(20.0, 400.0, 28.0))
            .color(white(INK_HIGH)),
    )
}

fn heading(t: String) -> El {
    text(t.to_uppercase())
        .role("heading")
        .level(2)
        .label(t)
        .font(TextStyle {
            tracking: 1.2,
            ..style(12.0, 500.0, 16.0)
        })
        .color(white(INK_HIGH))
        .truncate()
}

fn up_next(s: &State) -> El {
    let p = &s.player;
    let q = &p.now.queue;
    let from = match q.source().title.as_str() {
        "" => "Playing now".to_owned(),
        title => playing_from(title),
    };
    let now = q.current().map(|i| {
        song_line(s, &i.song)
            .key("queue-now")
            .w_full()
            .h(ROW)
            .px(10.0)
            .radius(14.0)
            .fill(white(NOW_LIGHT))
    });
    let rows = col()
        .key("queue-rows")
        .role("list")
        .label("Up next")
        .w_full()
        .growth(GrowthSpec::default())
        .virtual_rows(
            p.rows.len(),
            ROW,
            |s: &State, i| match &s.player.rows[i] {
                Row::Song(item) => row_key(item.key).into(),
                Row::Radio(_) => "queue-radio".into(),
            },
            |s: &State, i| match &s.player.rows[i] {
                Row::Song(item) => queue_row(s, i, item),
                Row::Radio(title) => row()
                    .w_full()
                    .h(HEADING)
                    .items_center()
                    .offset(0.0, s.player.aside(i))
                    .child(heading(format!("Then: radio from {title}"))),
            },
        );
    let songs_follow = matches!(p.rows.first(), Some(Row::Song(_)));
    let list = col()
        .key(QUEUE)
        .scroll(ScrollSpec::default())
        .w_full()
        .grow(1.0)
        .min_h(0.0)
        .pt(46.0)
        .pb(24.0)
        .child(heading(from).mb(12.0))
        .children(now)
        // Not over nothing: when only the radio follows, it has a heading of its own.
        .children(songs_follow.then(|| heading("Up next".into()).mt(22.0).mb(12.0)))
        .child(rows);
    let page = col().w_full().h_full().child(list);
    match (p.undo_until, q.removed()) {
        (Some(_), Some(gone)) => page.child(undo_bar(&gone.song.title)),
        _ => page,
    }
}

fn song_line(s: &State, song: &Song) -> El {
    row()
        .items_center()
        .gap(14.0)
        .child(cover(s, song, 48.0, ui::SMALL_ART))
        .child(
            col()
                .grow(1.0)
                .min_w(0.0)
                .child(
                    text(song.title.clone())
                        .font(style(16.0, 500.0, 20.0))
                        .truncate(),
                )
                .child(
                    text(song.artist_text())
                        .font(style(13.0, 400.0, 16.0))
                        .color(white(INK_HIGH))
                        .truncate(),
                ),
        )
}

fn queue_row(s: &State, i: usize, item: &Item) -> El {
    let key = item.key;
    let p = &s.player;
    let held = p.grab.is_some_and(|g| g.key == key);
    let play = song_line(s, &item.song)
        .key(row_key(key))
        .role("button")
        .label(format!(
            "{} by {}",
            item.song.title,
            item.song.artist_text()
        ))
        .description_static("Enter plays it, Delete removes it, Alt with an arrow moves it")
        .focusable(true)
        .grow(1.0)
        .min_w(0.0)
        .h_full()
        .radius(14.0)
        .on_press(move |s: &mut State| s.ask(Ask::SkipTo(key)))
        .on_key(move |s: &mut State, ev, tx| s.row_key_pressed(key, ev, tx));
    // Delete does the same from the keyboard, so neither of these is one more stop for Tab.
    let remove = icon_button(
        &format!("queue-remove-{key}"),
        &format!("Remove {}", item.song.title),
        &CLOSE,
        40.0,
        18.0,
    )
    .focusable(false)
    .group_opacity(0.0, 0.85)
    .on_press_tx(move |s: &mut State, tx| s.remove_row(key, tx));
    let handle = el()
        .key(format!("queue-drag-{key}"))
        .size(40.0, 48.0)
        .center()
        .a11y_hidden()
        .cursor(if held { Cursor::Grabbing } else { Cursor::Grab })
        .opacity(0.6)
        .child(icon(&HANDLE, 20.0))
        .on_drag(move |s: &mut State, d, _| drag_row(s, key, d));
    let line = row()
        .hover_group()
        .w_full()
        .h(ROW)
        .pl(10.0)
        .pr(1.0)
        .radius(14.0)
        .items_center()
        .offset(0.0, p.aside(i))
        .child(play)
        .child(remove)
        .child(handle);
    if held {
        // Opaque: it passes over the others.
        line.offset_motion(rune::Anim::INSTANT)
            .raise()
            .fill(rgb(0x3a3236))
            .shadow(8.0, 24.0, black(0.4))
    } else {
        line.hover_fill(white(0.06))
    }
}

fn drag_row(s: &mut State, key: u64, d: &mut Drag) {
    match d.phase {
        Phase::Down | Phase::Move => s.player.grab = Some(Grab { key, dy: d.dy }),
        Phase::Up if d.cancelled() => s.player.grab = None,
        Phase::Up => s.drop_row(),
    }
}

fn undo_bar(title: &str) -> El {
    row()
        .key("queue-removed")
        .w_full()
        .h(48.0)
        .mb(16.0)
        .pl(16.0)
        .pr(6.0)
        .radius(12.0)
        .items_center()
        .fill(rgb(0x3a3236))
        .child(
            text(format!("Removed {title}"))
                .font(style(14.0, 400.0, 18.0))
                .truncate()
                .grow(1.0)
                .min_w(0.0),
        )
        .child(
            button(UNDO, "Undo")
                .h(36.0)
                .px(14.0)
                .radius(ui::PILL)
                .hover_fill(white(0.07))
                .press_fill(white(0.14))
                .child(text("Undo").font(style(14.0, 500.0, 18.0)))
                .on_press_tx(State::undo_remove),
        )
}

// ---------------------------------------------------------------- the mini player

/// Over the foot of every page while a song is up; `None` without one.
pub fn mini(s: &State, scheme: &Scheme) -> Option<El> {
    let p = &s.player;
    let song = p.song()?;
    let ink = scheme.on_surface.to_rune();
    let soft = |a: f32| Color { a, ..ink };
    let small = |key, label, glyph| {
        icon_button(key, label, glyph, 44.0, 24.0)
            .hover_fill(soft(0.06))
            .press_fill(soft(0.12))
    };
    let said = p.trouble().or_else(|| p.notice().map(str::to_owned));
    let under = text(said.clone().unwrap_or_else(|| song.artist_text()))
        .key("mini-status")
        .font(style(14.0, 400.0, 18.0))
        .color(scheme.ink2(0).to_rune())
        .truncate();
    let under = match said {
        Some(_) => under.role("status").live_region(LiveRegion::Polite),
        None => under,
    };
    let open = row()
        .key(MINI)
        .role("button")
        .label(format!(
            "Open the player: {} by {}",
            song.title,
            song.artist_text()
        ))
        .focusable(true)
        .press_on_return()
        .grow(1.0)
        .min_w(0.0)
        .h(54.0)
        .gap(14.0)
        .radius(12.0)
        .items_center()
        .child(cover(s, song, 50.0, ui::SMALL_ART))
        .child(
            col()
                .grow(1.0)
                .min_w(0.0)
                .child(
                    text(song.title.clone())
                        .font(style(16.0, 500.0, 20.0))
                        .truncate(),
                )
                .child(under),
        )
        .on_press_tx(|s: &mut State, tx| s.open_player(tx.focus_visible(), tx));
    let bar = row()
        .key("mini")
        .role("region")
        .label("Now playing")
        .pin(Some(88.0 + 32.0), None, Some(32.0), Some(MINI_EDGE))
        .h(MINI_HEIGHT)
        .pl(14.0)
        .pr(12.0)
        .pt(6.0)
        .items_start()
        .radius(ui::CARD)
        .fill(scheme.surface_container_high.to_rune())
        .color(ink)
        .shadow(8.0, 28.0, black(0.4))
        .child(open)
        .child(
            row()
                .h(54.0)
                .items_center()
                .child(
                    small("mini-previous", "Previous", &PREVIOUS)
                        .on_press(|s: &mut State| s.ask(Ask::Previous)),
                )
                .child(
                    small("mini-play", play_label(p), play_icon(p)).on_press(State::play_or_pause),
                )
                .child(next_button(p, small("mini-next", "Next", &NEXT))),
        )
        .child(
            el().key("mini-line")
                .a11y_hidden()
                .pin(Some(22.0), None, Some(22.0), Some(8.0))
                .h(3.0)
                .radius(1.5)
                .fill(soft(0.2))
                .child(light(p.progress(), 3.0)),
        );
    Some(bar)
}
