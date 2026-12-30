//! The album, artist and playlist pages (design/{album,artist,playlist}.md, mockups of the same names), their menus, and
//! the word at the window's foot about what was done.

use crate::State;
use crate::covers::LARGE;
use crate::pages::{
    BACK, FILTER, MORE, Menu, Open, SORT, didnt_load, gone, opens, scroll_key, song_key,
};
use crate::player::time;
use crate::screens::player::{MINI_SPACE, button, figures, rgb, style};
use crate::screens::search::{
    CARD, CARD_GAP, EDGE, Look, ROW, aside, card, cards_row, didnt_load as trouble, heading,
    inside, message, picture, try_again, two_lines, under,
};
use crate::search::playable;
use crate::shell::{self, Dest, glyph, spinner};
use crate::theme::{Scheme, ToRune, ui};
use prism_core::about::{CreditPart, split_credit};
use prism_core::library::{LONGEST_NAME, is_mix, is_own};
use prism_core::pages::{Artist, Collection, Page, Place};
use prism_core::search::{Paging, Trouble};
use prism_core::ytm::model::{BrowseItem, CollectionKind, CollectionPage, Song};
use rune::tok::TextStyle;
use rune::{
    Align, Color, El, GrowthSpec, HasPopup, Icon, Key, PointerButton, ScrollSpec, Side, SurfaceFit,
    Tx, col, el, icon, row, text, text_input,
};
use std::f32::consts::PI;

glyph!(ARROW_BACK, "ArrowBack");
glyph!(PIN, "Pin");
glyph!(MORE_ICON, "More");
glyph!(PLAY, "Play");
glyph!(SHUFFLE, "Shuffle");
glyph!(BOOKMARK, "Bookmark");
glyph!(SEARCH, "Search");
glyph!(CLOSE, "Close");
glyph!(SORT_ICON, "Sort");
glyph!(STAR, "Star");
glyph!(RADIO, "Radio");
glyph!(ADD, "Add");
glyph!(CHECK, "Check");

/// An album's row; a playlist's, with its cover, is [ROW].
const TRACK: f32 = 49.0;
const BANNER: f32 = 328.0;
/// An artist's top songs before "Show all".
const TOP_SHOWN: usize = 10;
const WARN: u32 = 0xffd3a1;

pub fn view(s: &State, scheme: &Scheme, dest: Dest, window: f32) -> El {
    let look = Look(scheme);
    let Some(open) = s.pages.top() else {
        return el();
    };
    let artist = matches!(open.place, Place::Artist(_));
    let body = match s.pages.page() {
        Page::Artist(a) => artist_page(s, &look, open, a, window),
        Page::Collection(c) => collection(s, &look, open, c, window),
        Page::Coming if artist => artist_loading(&look, open, window),
        Page::Coming => collection_loading(&look, window),
        Page::Failed(why) => failed(&look, open, *why),
        Page::Gone => alone(open, message(&look, gone(&open.place).into())),
    };
    row()
        .w_full()
        .grow(1.0)
        .min_h(0.0)
        .on_button(|s: &mut State, button, tx| {
            let back = button == PointerButton::Back;
            if back {
                s.go_back(tx);
            }
            back
        })
        .child(shell::rail(scheme, dest))
        .child(body)
}

/// A page with nothing but a message, and the way back: that button stays where the page's others have it, so that it
/// keeps the focus while one becomes another.
fn alone(open: &Open, message: El) -> El {
    let bar = top_bar(Vec::new());
    // The mockup's place for it, whatever stands above.
    let message = message.key("page-message").mt(42.0);
    if matches!(open.place, Place::Artist(_)) {
        let head = col().key("page-head").w_full().child(bar);
        return scrolling(open).h_full().child(head).child(message);
    }
    col()
        .grow(1.0)
        .min_w(0.0)
        .h_full()
        .child(bar)
        .child(message)
}

fn failed(look: &Look, open: &Open, why: Trouble) -> El {
    let what = didnt_load(&open.place);
    alone(
        open,
        trouble(look, &what, why)
            .child(try_again(look, "page-again").on_press_tx(State::load_again)),
    )
}

// ---------------------------------------------------------------- the parts of both

/// A page's title, its letters `tracking` further apart.
fn title(size: f32, weight: f32, line: f32, tracking: f32) -> TextStyle {
    TextStyle {
        tracking,
        ..style(size, weight, line)
    }
}

/// `on`: a switch that is on, which has its accent's fill.
fn round(look: &Look, key: &str, label: &str, glyph: &'static Icon, on: bool) -> El {
    let b = look
        .panel(button(key, label))
        .size(48.0, 48.0)
        .radius(ui::PILL);
    let glyph = icon(glyph, 20.0);
    if on {
        let fill = look.0.primary.to_rune();
        return b
            .fill(fill)
            .hover_fill(fill)
            .child(glyph.color(look.0.on_primary.to_rune()));
    }
    b.hover_fill(look.0.surface_container_highest.to_rune())
        .child(glyph)
}

/// Back at the left, `right` at the right.
fn top_bar(right: Vec<El>) -> El {
    row()
        .key("page-bar")
        .w_full()
        .h(78.0)
        .pt(30.0)
        .px(EDGE)
        .gap(10.0)
        .child(
            button(BACK, "Back")
                .size(48.0, 48.0)
                .radius(ui::PILL)
                .fill(rgb(0x212026))
                .border(
                    1.0,
                    Color {
                        r: 1.0,
                        g: 1.0,
                        b: 1.0,
                        a: 0.1,
                    },
                )
                .child(icon(&ARROW_BACK, 20.0))
                .on_press_tx(State::go_back),
        )
        .child(el().grow(1.0))
        .children(right)
}

fn more_button(s: &State, look: &Look) -> El {
    let open = matches!(&s.pages.popup, Some(p) if p.anchor == MORE);
    round(look, MORE, "More", &MORE_ICON, false)
        .has_popup(HasPopup::Menu)
        .expanded(open)
        .on_press(|s: &mut State| s.open_menu(Menu::Page, MORE.into(), MORE.into()))
}

/// Play, Shuffle, Follow, Radio. `main`: the one in white.
fn action(look: &Look, key: &str, label: &str, glyph: &'static Icon, main: bool) -> El {
    let b = button(key, label)
        .h(52.0)
        .px(if main { 30.0 } else { 31.0 })
        .radius(ui::PILL);
    let ink = rgb(if main { 0x000000 } else { 0xffffff });
    let line = row()
        .items_center()
        .gap(10.0)
        .child(icon(glyph, 22.0).color(ink))
        .child(
            text(label.to_owned())
                .font(style(16.0, 500.0, 20.0))
                .color(ink),
        );
    if main {
        return b.fill(rgb(0xffffff)).hover_fill(rgb(0xe6e6e6)).child(line);
    }
    look.panel(b)
        .hover_fill(look.0.surface_container_highest.to_rune())
        .child(line)
}

/// A song: its number or cover, title and artists, and its length; under the pointer, its ⋯. A right-click opens the same.
struct Track<'a> {
    song: &'a Song,
    number: Option<usize>,
    art: bool,
    /// One of the album's most played.
    popular: bool,
    height: f32,
}

fn track(s: &State, look: &Look, t: Track, press: impl Fn(&mut State, &mut Tx) + 'static) -> El {
    let song = t.song;
    let key = song_key(&song.id);
    let more = format!("song-more-{}", song.id);
    let on = s.player.song().is_some_and(|now| now.id == song.id);
    let names: Vec<&str> = song.artists.iter().map(|a| a.name.as_str()).collect();
    let names = match names.is_empty() {
        true => song.artist_text(),
        false => names.join(" · "),
    };
    let length = (song.duration_sec > 0).then(|| time(song.duration_sec.into()));
    let mut said = match t.number {
        Some(n) => format!("{n}. {} by {}", song.title, song.artist_text()),
        None => format!("{} by {}", song.title, song.artist_text()),
    };
    for part in length.iter().map(String::as_str) {
        said = format!("{said}, {part}");
    }
    if t.popular {
        said += ", one of the most played";
    }
    let title = text(song.title.clone())
        .font(style(15.0, 500.0, 18.0))
        .truncate();
    let title = match on {
        true => title.color(s.pages.accent().unwrap_or(look.0.primary).to_rune()),
        false => title,
    };
    let item = BrowseItem::Song {
        song: song.clone(),
        plays: None,
    };
    let play = row()
        .key(key.clone())
        .role("button")
        .label(said)
        .description_static(if song.unavailable {
            "Not available"
        } else if on {
            "Playing"
        } else {
            ""
        })
        .focusable(true)
        .press_on_return()
        .grow(1.0)
        .min_w(0.0)
        .h_full()
        .px(10.0)
        .gap(14.0)
        .radius(14.0)
        .items_center()
        .press_fill(look.soft(0.06))
        .aria_disabled(song.unavailable)
        .opacity(if song.unavailable { 0.4 } else { 1.0 })
        .children(t.number.map(|n| {
            text(n.to_string())
                .font(figures(15.0))
                .color(look.quiet())
                .align(Align::End)
                .w(26.0)
        }))
        .children(t.art.then(|| picture(s, look, &item, 44.0, ui::SMALL_ART)))
        .child(
            col().grow(1.0).min_w(0.0).child(title).child(
                text(names)
                    .font(style(13.0, 400.0, 17.0))
                    .color(look.quiet())
                    .truncate(),
            ),
        )
        .children(t.popular.then(|| icon(&STAR, 14.0).color(look.quiet())))
        // Room for the ⋯, which stands over it.
        .child(el().w(30.0))
        .child(
            text(length.unwrap_or_default())
                .font(figures(14.0))
                .color(look.quiet())
                .align(Align::End)
                .min_w(38.0),
        );
    let unavailable = song.unavailable;
    let play = play.on_press_tx(move |s: &mut State, tx| {
        if !unavailable {
            press(s, tx);
        }
    });
    let menu = Menu::Song(Box::new(song.clone()));
    let (by_press, anchor, back) = (menu.clone(), more.clone(), key.clone());
    row()
        .key(format!("song-row-{}", song.id))
        .hover_group()
        .w_full()
        .h(t.height)
        .radius(14.0)
        .hover_fill(look.soft(0.06))
        // The Menu key too, while the song has the focus: so the ⋯ is not one more stop for Tab.
        .on_secondary_press({
            let (anchor, back) = (anchor.clone(), back.clone());
            move |s: &mut State, _, _| s.open_menu(menu.clone(), anchor.clone(), back.clone())
        })
        .child(play)
        .child(
            button(more, format!("More for {}", song.title))
                .focusable(false)
                .has_popup(HasPopup::Menu)
                .size(36.0, 36.0)
                .pin(None, Some((t.height - 36.0) / 2.0), Some(54.0), None)
                .radius(ui::PILL)
                .hover_fill(look.soft(0.1))
                .group_opacity(0.0, 1.0)
                .child(icon(&MORE_ICON, 18.0))
                .on_press(move |s: &mut State| {
                    s.open_menu(by_press.clone(), anchor.clone(), back.clone());
                }),
        )
}

/// A row of albums, artists or playlists, each with its page.
fn shelf(s: &State, look: &Look, name: &str, label: &str, items: &[BrowseItem], edge: f32) -> El {
    let cards = items.iter().map(|item| {
        let under = under(item, false);
        let e = card(s, look, item, under.clone())
            .key(format!("{name}-{}", item.id()))
            .label(format!("{}, {under}", item.title()));
        if !opens(item) && playable(item).is_none() {
            return e.role("group");
        }
        let picked = item.clone();
        e.role("button")
            .focusable(true)
            .press_on_return()
            .on_press_tx(move |s: &mut State, tx| s.open_or_play(&picked, tx))
    });
    cards_row(format!("{name}-row"), label, edge).children(cards)
}

fn block(look: &Look, w: f32, h: f32, radius: f32) -> El {
    el().size(w, h).radius(radius).fill(look.soft(0.08))
}

/// What the page keeps free at its foot.
fn foot(s: &State) -> El {
    let mini = s.player.song().is_some();
    el().key("page-foot")
        .h(if mini { MINI_SPACE } else { 30.0 })
}

/// Scrolls, and remembers how far for coming back.
fn scrolling(open: &Open) -> El {
    let scrolled = open.scrolled.clone();
    col()
        .key(scroll_key(&open.place))
        .scroll(ScrollSpec::default())
        .on_scroll_offset(move |at| scrolled.set(at.offset[1]))
        .grow(1.0)
        .min_h(0.0)
        .min_w(0.0)
}

// ---------------------------------------------------------------- an album or a playlist

/// The left column's width.
fn left(window: f32) -> f32 {
    if window < 1100.0 { 268.0 } else { 380.0 }
}

fn columns(bar: Vec<El>, window: f32, one: El, other: El) -> El {
    let gap = if window < 1100.0 { 24.0 } else { 44.0 };
    col()
        .grow(1.0)
        .min_w(0.0)
        .h_full()
        .child(top_bar(bar))
        .child(
            row()
                .w_full()
                .grow(1.0)
                .min_h(0.0)
                .child(
                    // The padding is inside the scrolling, which would cut the cover's shadow.
                    one.w(EDGE + left(window) + gap)
                        .h_full()
                        .pl(EDGE)
                        .pr(gap)
                        .pt(14.0),
                )
                .child(other.grow(1.0).min_w(0.0).h_full().pt(14.0).pr(EDGE)),
        )
}

fn collection(s: &State, look: &Look, open: &Open, c: &Collection, window: f32) -> El {
    let pinned = s.pages.pinned();
    let pin = round(look, "page-pin", "Pin to Home", &PIN, pinned)
        .role("switch")
        .checked(pinned)
        .on_press(State::pin_page);
    let bar = vec![pin, more_button(s, look)];
    let about = col()
        .key("page-about")
        .scroll(ScrollSpec::default())
        .child(front(s, look, c, left(window)))
        .children(
            c.page
                .description
                .as_deref()
                .filter(|d| !d.trim().is_empty())
                .map(|d| about_box(look, d, open.all).mt(16.0)),
        )
        .child(foot(s));
    let songs = col()
        .child(filter_box(s, look, open, c))
        .child(scrolling(open).mt(8.0).child(song_list(s, look, open, c)));
    columns(bar, window, about, songs)
}

/// The cover, the title, who and how much, and what can be done.
fn front(s: &State, look: &Look, c: &Collection, width: f32) -> El {
    let page = &c.page;
    let side = width.min(300.0);
    let art = page.thumbnail.as_deref().and_then(|u| s.art(u, LARGE));
    let cover = block(look, side, side, ui::ART)
        .key("page-cover")
        .a11y_hidden()
        .shadow(
            12.0,
            40.0,
            Color {
                r: 0.0,
                g: 0.0,
                b: 0.0,
                a: 0.4,
            },
        );
    let cover = match art {
        Some(p) => cover.pixels(&p),
        None => cover,
    };
    let empty = s.pages.rows() == 0;
    let main = |e: El| {
        e.aria_disabled(empty)
            .opacity(if empty { 0.5 } else { 1.0 })
    };
    let saved = s.pages.saved();
    let save = || {
        round(look, "page-save", "Save to your library", &BOOKMARK, saved)
            .role("switch")
            .checked(saved)
            .on_press(State::save_page)
    };
    col()
        .w_full()
        .child(cover)
        .child(
            text(page.title.clone())
                .key("page-title")
                .role("heading")
                .level(1)
                .font(title(34.0, 300.0, 40.0, -0.5))
                // A little into the gap: the mockup's title fills the column to the pixel.
                .w(width + 8.0)
                .max_lines(3)
                .mt(18.0),
        )
        .child(credits(look, page, c.paging))
        .child(
            row()
                .w_full()
                .flex_wrap()
                .items_center()
                .gap(12.0)
                .mt(17.0)
                .child(main(
                    action(look, "page-play", "Play", &PLAY, true)
                        .on_press(|s: &mut State| s.play_rows(0, false)),
                ))
                .child(main(
                    action(look, "page-shuffle", "Shuffle", &SHUFFLE, false)
                        .on_press(|s: &mut State| s.play_rows(0, true)),
                ))
                // A mix is made anew each time, and Prism's own playlists are in the library.
                .children((!is_own(&page.id) && !is_mix(&page.id)).then(save)),
        )
}

/// "Daft Punk · 2013 · 13 songs · 74 min". An artist with a page is a link to it.
fn credits(look: &Look, page: &CollectionPage, paging: Paging) -> El {
    let n = page.songs.len();
    let minutes = page
        .songs
        .iter()
        .map(|s| u64::from(s.duration_sec))
        .sum::<u64>()
        / 60;
    let mut rest: Vec<String> = Vec::new();
    let named = !page.artists.is_empty();
    if page.kind == CollectionKind::Playlist && !is_own(&page.id) {
        rest.push("Playlist".into());
    }
    if !named {
        let parts = page.subtitle.split('•').map(str::trim);
        rest.extend(
            parts
                .filter(|p| !p.is_empty() && *p != "Playlist")
                .map(str::to_owned),
        );
    }
    if page.kind == CollectionKind::Album {
        rest.extend(page.year().map(|y| y.to_string()));
    }
    if n > 0 {
        // While the rest is coming the count would only grow.
        let more = if paging == Paging::Idle { "" } else { "+" };
        rest.push(match n {
            1 => "1 song".into(),
            n => format!("{n}{more} songs"),
        });
    }
    if minutes > 0 && paging == Paging::Idle {
        rest.push(format!("{minutes} min"));
    }
    let blue = |t: &str| {
        text(t.to_owned())
            .font(style(15.0, 400.0, 20.0))
            .color(look.0.primary.to_rune())
    };
    let mut parts: Vec<El> = Vec::new();
    for (i, a) in page.artists.iter().enumerate() {
        let last = i + 1 == page.artists.len() && rest.is_empty();
        let name = blue(&a.name);
        parts.push(match a.id.clone() {
            Some(id) => button(format!("page-artist-{id}"), a.name.clone())
                .role("link")
                .radius(4.0)
                .hover_fill(look.soft(0.08))
                .child(name)
                .on_press_tx(move |s: &mut State, tx| {
                    let from = tx.focused().map(str::to_owned);
                    s.open_page(Place::Artist(id.clone()), from, tx);
                }),
            None => name,
        });
        if !last {
            parts.push(blue("·").a11y_hidden());
        }
    }
    if !rest.is_empty() {
        parts.push(blue(&rest.join(" · ")).wrap().min_w(0.0));
    }
    row()
        .key("page-credits")
        .w_full()
        .flex_wrap()
        .gap(4.0)
        .mt(3.0)
        .children(parts)
}

/// What the page is about, with the credit its licence asks for (`AboutBox`).
fn about_box(look: &Look, description: &str, all: bool) -> El {
    let about = split_credit(description);
    // Longer than the two lines show.
    let long = about.body.chars().count() > 96 || about.body.lines().count() > 2;
    let body = text(about.body)
        .key("page-about-text")
        .font(style(14.0, 400.0, 20.0))
        .color(look.0.ink2(0).to_rune());
    let body = if all { body.wrap() } else { body.max_lines(2) };
    let part = |(i, p): (usize, CreditPart)| {
        let t = text(p.text.trim().to_owned())
            .font(style(12.0, 400.0, 18.0))
            .color(look.quiet());
        match p.url {
            Some(url) => t
                .key(format!("page-credit-{i}"))
                .focusable(true)
                .radius(4.0)
                .hover_fill(look.soft(0.08))
                .href(url),
            None => t,
        }
    };
    let credit: Vec<El> = about
        .credit
        .unwrap_or_default()
        .into_iter()
        .enumerate()
        .map(part)
        .collect();
    let label = if all { "Show less" } else { "Show more" };
    let more = long.then(|| {
        button("page-about-more", label)
            .self_start()
            .radius(4.0)
            .hover_fill(look.soft(0.08))
            .child(
                text(label)
                    .font(style(14.0, 400.0, 20.0))
                    .color(look.0.primary.to_rune()),
            )
            .on_press(show_all)
    });
    let credit = (!credit.is_empty()).then(|| row().w_full().flex_wrap().gap(4.0).children(credit));
    look.panel(col())
        .w_full()
        .px(18.0)
        .py(16.0)
        .gap(2.0)
        .radius(ui::CARD)
        .child(body)
        .children(more)
        .children(credit)
}

fn show_all(s: &mut State) {
    if let Some(open) = s.pages.open.last_mut() {
        open.all = !open.all;
    }
}

fn filter_box(s: &State, look: &Look, open: &Open, c: &Collection) -> El {
    let label = match c.page.kind {
        CollectionKind::Album => format!("Search in {}", c.page.title),
        CollectionKind::Playlist => "Search in this playlist".into(),
    };
    let input = text_input(&open.filter, style(15.0, 400.0, 20.0))
        .key(FILTER)
        .single_line()
        .role("searchbox")
        .label(label.clone())
        .max_len(100)
        .placeholder(label, look.quiet())
        .grow(1.0)
        .min_w(0.0)
        .on_edit(|s: &mut State| match s.pages.open.last_mut() {
            Some(open) => &mut open.filter,
            // Never drawn without a page: the edit goes nowhere that is shown.
            None => &mut s.search.edit,
        })
        .on_input_change(|s: &mut State, _| s.filter_page())
        .on_input_key(|s: &mut State, ev, tx| {
            let typed = s.pages.top().is_some_and(|o| !o.filter.text.is_empty());
            let clear = ev.key == Key::Escape && typed;
            if clear {
                s.clear_filter(tx);
            }
            clear
        });
    let small = |key: &str, label: &str, glyph| {
        button(key, label)
            .size(36.0, 36.0)
            .radius(ui::PILL)
            .hover_fill(look.soft(0.06))
            .press_fill(look.soft(0.12))
            .child(icon(glyph, 20.0))
    };
    let clear = (!open.filter.text.is_empty())
        .then(|| small("page-filter-clear", "Clear", &CLOSE).on_press_tx(State::clear_filter));
    let sorting = matches!(&s.pages.popup, Some(p) if p.menu == Menu::Sort);
    look.panel(row())
        .key("page-filter-line")
        .w_full()
        .h(46.0)
        .pl(18.0)
        .pr(11.0)
        .gap(12.0)
        .items_center()
        .radius(ui::PILL)
        .focus_within_ring(2.0, 2.0, look.0.primary.to_rune())
        .child(icon(&SEARCH, 22.0))
        .child(input)
        .children(clear)
        .child(
            small(SORT, "Sort by", &SORT_ICON)
                .has_popup(HasPopup::Menu)
                .expanded(sorting)
                .on_press(|s: &mut State| s.open_menu(Menu::Sort, SORT.into(), SORT.into())),
        )
}

#[derive(Clone, Copy)]
enum Under {
    /// The rest of a long playlist is still to come, or didn't.
    Rest,
    Versions,
    More,
    Foot,
}

fn song_list(s: &State, look: &Look, open: &Open, c: &Collection) -> El {
    let album = c.page.kind == CollectionKind::Album;
    if c.page.songs.is_empty() && c.paging == Paging::Idle {
        let add = look
            .panel(button("page-add-songs", "Add songs"))
            .h(52.0)
            .mt(14.0)
            .px(30.0)
            .radius(ui::PILL)
            .hover_fill(look.0.surface_container_highest.to_rune())
            .child(
                row()
                    .items_center()
                    .gap(12.0)
                    .child(icon(&ADD, 20.0))
                    .child(text("Add songs").font(style(16.0, 500.0, 20.0))),
            )
            .on_press_tx(State::type_a_search);
        let own = is_own(&c.page.id);
        return message(look, "Nothing here yet.".into())
            .mt(52.0)
            .children(own.then_some(add));
    }
    if s.pages.rows() == 0 && c.paging != Paging::Coming {
        let words = open.filter.text.trim();
        return message(look, format!("No songs match “{words}”.")).mt(52.0);
    }
    let height = if album { TRACK } else { ROW };
    // Under the songs, in one list with them: Rune grows only the last thing of what scrolls.
    let mut under = Vec::new();
    if c.paging != Paging::Idle {
        under.push(Under::Rest);
    }
    if !c.page.other_versions.is_empty() {
        under.push(Under::Versions);
    }
    if !c.more.is_empty() && by(c).is_some() {
        under.push(Under::More);
    }
    under.push(Under::Foot);
    let below = under.clone();
    col()
        .key("page-songs")
        .role("list")
        .label("Songs")
        .w_full()
        .growth(GrowthSpec::default())
        .virtual_rows(
            s.pages.rows() + under.len(),
            height,
            move |s: &State, i| match s.pages.row(i) {
                Some((_, song)) => format!("song-row-{}", song.id).into(),
                None => match below.get(i - s.pages.rows()) {
                    Some(Under::Rest) => "page-rest".into(),
                    Some(Under::Versions) => "page-versions".into(),
                    Some(Under::More) => "page-more-by".into(),
                    _ => "page-foot".into(),
                },
            },
            move |s: &State, i| {
                let look = Look(s.scheme());
                let Some((at, song)) = s.pages.row(i) else {
                    return match under.get(i - s.pages.rows()) {
                        Some(Under::Rest) => rest(s, &look, height),
                        Some(Under::Versions) => versions(s, &look),
                        Some(Under::More) => more_by(s, &look),
                        _ => foot(s),
                    };
                };
                let popular = s
                    .pages
                    .collection()
                    .is_some_and(|c| c.popular.contains(&song.id));
                let t = Track {
                    song,
                    number: album.then_some(at + 1),
                    art: !album,
                    popular,
                    height,
                };
                track(s, &look, t, move |s, _| s.play_rows(i, false))
            },
        )
}

/// Under the songs of a long playlist, until all of it is here.
fn rest(s: &State, look: &Look, height: f32) -> El {
    let failed = matches!(s.pages.collection(), Some(c) if c.paging == Paging::Failed);
    let e = row().w_full().h(height).center().gap(14.0);
    if !failed {
        return e.child(spinner("page-rest-waiting", 18.0));
    }
    e.child(
        text("The rest didn't load.")
            .font(style(15.0, 400.0, 20.0))
            .color(look.quiet()),
    )
    .child(
        aside(
            look,
            "page-rest-again".into(),
            "Try again",
            "Try again".into(),
        )
        .on_press(State::load_rest),
    )
}

/// The artist whose other albums stand under an album's songs: the first with a page.
fn by(c: &Collection) -> Option<(&str, &str)> {
    let mut all = c.page.artists.iter();
    all.find_map(|a| Some((a.name.as_str(), a.id.as_deref()?)))
}

/// "Other versions": deluxe, clean, live.
fn versions(s: &State, look: &Look) -> El {
    let items = s.pages.collection().map(|c| &c.page.other_versions);
    let title = "Other versions";
    col()
        .w_full()
        .pt(26.0)
        .child(heading(title).mb(12.0))
        .children(items.map(|items| shelf(s, look, "version", title, items, 0.0)))
}

/// `MoreBy`: the other albums and singles of the album's artist.
fn more_by(s: &State, look: &Look) -> El {
    let c = s.pages.collection();
    let Some((c, (name, id))) = c.and_then(|c| Some((c, by(c)?))) else {
        return el();
    };
    let title = format!("More from {name}");
    let row_ = shelf(s, look, "more", &title, &c.more, 0.0);
    let place = Place::Artist(id.to_owned());
    let all = aside(
        look,
        "page-more-by-all".into(),
        "See all",
        format!("See all of {name}"),
    )
    .on_press_tx(move |s: &mut State, tx| {
        let from = tx.focused().map(str::to_owned);
        s.open_page(place.clone(), from, tx);
    });
    let head = row()
        .mb(12.0)
        .gap(8.0)
        .items_center()
        .child(heading(&title))
        .child(all);
    col().w_full().pt(26.0).child(head).child(row_)
}

fn collection_loading(look: &Look, window: f32) -> El {
    let width = left(window);
    let side = width.min(300.0);
    let one = col()
        .key("page-loading")
        .a11y_hidden()
        .child(block(look, side, side, ui::ART))
        .child(block(look, width, 40.0, 8.0).mt(18.0))
        .child(block(look, 220.0, 16.0, 7.0).mt(6.0))
        .child(
            row()
                .mt(17.0)
                .gap(12.0)
                .child(block(look, 123.0, 52.0, 26.0))
                .child(block(look, 144.0, 52.0, 26.0)),
        );
    let line = || {
        col()
            .h(TRACK)
            .pl(50.0)
            .pt(7.0)
            .gap(6.0)
            .child(block(look, 200.0, 14.0, 7.0))
            .child(block(look, 120.0, 14.0, 7.0))
    };
    let other = col()
        .key("page-loading-songs")
        .a11y_hidden()
        .child(look.panel(el().w_full().h(46.0).radius(ui::PILL)).mb(8.0))
        .children((0..8).map(|_| line()));
    columns(Vec::new(), window, one, other)
}

// ---------------------------------------------------------------- an artist

/// The picture across the page's top, fading into it.
fn banner(look: &Look, art: Option<rune::Pixels>, window: f32) -> El {
    let page = look.0.background.to_rune();
    let width = window - shell::RAIL;
    let whole = || el().pin(Some(0.0), Some(0.0), Some(0.0), Some(0.0));
    let fade = vec![
        (0.0, Color { a: 0.15, ..page }),
        (0.35, Color { a: 0.3, ..page }),
        (1.0, page),
    ];
    el().key("page-banner")
        .a11y_hidden()
        .pin(Some(0.0), Some(0.0), Some(0.0), None)
        .h(BANNER)
        .clip_rounded(0.0)
        .fill(look.soft(0.08))
        // Its upper part, where faces are.
        .children(art.map(|p| {
            el().absolute(0.0, -(width - BANNER) * 0.25)
                .size(width, width)
                .pixels_fit(&p, SurfaceFit::Fill)
        }))
        .child(whole().linear_gradient(PI, fade))
}

fn artist_page(s: &State, look: &Look, open: &Open, a: &Artist, window: f32) -> El {
    let page = &a.page;
    let art = page.thumbnail.as_deref().and_then(|u| s.art(u, LARGE));
    let following = s.pages.now.library.starred.contains(&page.id);
    let follow = action(
        look,
        "page-follow",
        if following { "Following" } else { "Follow" },
        &STAR,
        false,
    )
    .label("Follow")
    .role("switch")
    .checked(following)
    .on_press(State::follow);
    let nothing = a.top.is_empty() && page.shuffle_playlist_id.is_none();
    let able = |e: El| {
        e.aria_disabled(nothing)
            .opacity(if nothing { 0.5 } else { 1.0 })
    };
    let radio = page
        .radio_playlist_id
        .is_some()
        .then(|| action(look, "page-radio", "Radio", &RADIO, false).on_press(State::artist_radio));
    let mut line = row().gap(4.0).mt(1.0);
    if let Some(n) = page.subscribers.as_deref().filter(|n| !n.is_empty()) {
        line = line.child(
            text(listeners(n))
                .font(style(15.0, 400.0, 19.0))
                .color(look.quiet()),
        );
    }
    if let Some(why) = a.kept {
        let dot = page.subscribers.as_deref().is_some_and(|n| !n.is_empty());
        let why = match why {
            Trouble::Offline => "Offline: as last seen",
            _ => "Didn't load: as last seen",
        };
        line = line
            .children(dot.then(|| text("·").font(style(15.0, 400.0, 19.0)).color(look.quiet())))
            .child(
                text(why)
                    .key("page-kept")
                    .font(style(15.0, 400.0, 19.0))
                    .color(rgb(WARN)),
            )
            .child(
                aside(
                    look,
                    "page-kept-again".into(),
                    "Try again",
                    "Try again".into(),
                )
                .py(0.0)
                .on_press_tx(State::load_again),
            );
    }
    let head = col()
        .key("page-head")
        .w_full()
        .child(banner(look, art, window))
        .child(top_bar(vec![more_button(s, look)]))
        .child(
            inside(text(page.name.clone()))
                .key("page-title")
                .role("heading")
                .level(1)
                .font(title(64.0, 200.0, 70.0, -1.6))
                .truncate()
                .mt(121.0),
        )
        .child(inside(line))
        .child(
            inside(row())
                .flex_wrap()
                .gap(12.0)
                .mt(14.0)
                .child(able(
                    action(look, "page-play", "Play", &PLAY, true).on_press(State::play_artist),
                ))
                .child(able(
                    action(look, "page-shuffle", "Shuffle", &SHUFFLE, false)
                        .on_press(State::shuffle_artist),
                ))
                .child(follow)
                .children(radio),
        );
    let shelves = a.shelves.iter().enumerate().map(|(i, shelf_)| {
        col()
            .key(format!("page-shelf-{i}"))
            .w_full()
            .child(inside(heading(&shelf_.title)).mt(26.0).mb(12.0))
            .child(shelf(
                s,
                look,
                &format!("shelf-{i}"),
                &shelf_.title,
                &shelf_.items,
                EDGE,
            ))
    });
    let about = page.description.as_deref().filter(|d| !d.trim().is_empty());
    scrolling(open)
        .h_full()
        .child(head)
        .children((!a.top.is_empty()).then(|| top_songs(s, look, a, open.all, window)))
        .children(shelves)
        .children(about.map(|d| {
            inside(col())
                .key("page-artist-about")
                .max_w(760.0)
                .child(heading("About").mt(26.0).mb(12.0))
                .child(about_box(look, d, open.all))
        }))
        .child(foot(s))
}

/// YouTube says "monthly audience" where Prism says listeners.
fn listeners(n: &str) -> String {
    n.replace("monthly audience", "monthly listeners")
}

fn top_songs(s: &State, look: &Look, a: &Artist, all: bool, window: f32) -> El {
    let shown = match all {
        true => a.top.len(),
        false => a.top.len().min(TOP_SHOWN),
    };
    let columns = if window < 1000.0 { 1 } else { 2 };
    let line = |i: usize| {
        let t = Track {
            song: &a.top[i],
            number: Some(i + 1),
            art: true,
            popular: false,
            height: ROW,
        };
        track(s, look, t, move |s, _| s.play_top(i))
    };
    let rows = (0..shown).step_by(columns).map(|i| {
        let cell = |i: usize| {
            col()
                .grow(1.0)
                .min_w(0.0)
                .children((i < shown).then(|| line(i)))
        };
        row()
            .key(format!("page-top-{i}"))
            .w_full()
            .gap(30.0)
            .children((i..i + columns).map(cell))
    });
    let title = row()
        .h(28.0)
        .mt(26.0)
        .mb(12.0)
        .gap(8.0)
        .items_center()
        .child(heading("Top songs"))
        .children((a.top.len() > TOP_SHOWN).then(|| {
            let (label, said) = match all {
                true => ("Show fewer", "Show fewer top songs"),
                false => ("Show all", "Show all top songs"),
            };
            aside(look, "page-top-all".into(), label, said.into()).on_press(show_all)
        }));
    inside(col()).key("page-top").child(title).children(rows)
}

fn artist_loading(look: &Look, open: &Open, window: f32) -> El {
    let head = col()
        .key("page-head")
        .w_full()
        .child(banner(look, None, window))
        .child(top_bar(Vec::new()))
        .child(inside(block(look, 300.0, 52.0, 12.0)).mt(130.0))
        .child(
            inside(row())
                .mt(43.0)
                .gap(12.0)
                .child(block(look, 123.0, 52.0, 26.0))
                .child(block(look, 144.0, 52.0, 26.0))
                .child(block(look, 140.0, 52.0, 26.0))
                .child(block(look, 135.0, 52.0, 26.0)),
        );
    let line = || {
        row()
            .grow(1.0)
            .h(ROW)
            .pl(50.0)
            .gap(14.0)
            .items_center()
            .child(block(look, 44.0, 44.0, ui::SMALL_ART))
            .child(block(look, 160.0, 14.0, 7.0))
    };
    let rows = (0..4).map(|_| row().w_full().gap(30.0).child(line()).child(line()));
    let cards = (0..6).map(|_| block(look, CARD, CARD, ui::ART));
    scrolling(open)
        .h_full()
        .child(head)
        .child(
            inside(heading("Top songs"))
                .key("page-loading-top")
                .mt(26.0)
                .mb(12.0),
        )
        .child(
            inside(col())
                .key("page-loading")
                .a11y_hidden()
                .children(rows),
        )
        .child(
            inside(heading("Albums"))
                .key("page-loading-albums")
                .mt(26.0)
                .mb(12.0),
        )
        .child(
            inside(row())
                .a11y_hidden()
                .key("page-loading-cards")
                .gap(CARD_GAP)
                .children(cards),
        )
}

// ---------------------------------------------------------------- over the pages

/// The menu, or the playlist picker, that is open.
pub fn popup(s: &State, scheme: &Scheme) -> Option<El> {
    let p = s.pages.popup.as_ref()?;
    let look = Look(scheme);
    let panel = |e: El| {
        look.panel(e)
            .key("popup")
            .radius(18.0)
            .px(6.0)
            .py(6.0)
            .shadow(
                12.0,
                32.0,
                Color {
                    r: 0.0,
                    g: 0.0,
                    b: 0.0,
                    a: 0.45,
                },
            )
            .anchored_fit(p.anchor.clone(), Side::Bottom, Align::End, 6.0)
            .modal(true, |s: &mut State| s.pages.popup = None)
            .modal_secondary_repost(true)
            .focus_return(p.back.clone())
    };
    if let Menu::Lists(songs) = &p.menu {
        return Some(
            panel(picker(s, &look, songs.len()))
                .role("dialog")
                .label("Add to playlist"),
        );
    }
    let sort = p.menu == Menu::Sort;
    let lines = s.pages.lines().into_iter().enumerate().map(|(i, l)| {
        let act = l.act.clone();
        let line = menu_line(&look, format!("menu-{i}"), &l.label)
            .role(if sort { "menuitemradio" } else { "menuitem" })
            .disabled(!l.enabled)
            .opacity(if l.enabled { 1.0 } else { 0.5 })
            .child(
                text(l.label.clone())
                    .font(style(15.0, 400.0, 20.0))
                    .grow(1.0),
            );
        let line = match l.enabled {
            true => line.on_press_tx(move |s: &mut State, tx| s.act(act.clone(), tx)),
            false => line,
        };
        match l.chosen {
            Some(on) => line.checked(on).children(on.then(|| icon(&CHECK, 18.0))),
            None => line,
        }
    });
    let label = match &p.menu {
        Menu::Song(song) => song.title.as_str(),
        Menu::Sort => "Sort by",
        _ => "More",
    };
    Some(
        panel(col())
            .role("menu")
            .label(label.to_owned())
            .focus_group()
            .min_w(210.0)
            .children(lines),
    )
}

fn menu_line(look: &Look, key: String, label: &str) -> El {
    row()
        .key(key)
        .label(label.to_owned())
        .focusable(true)
        .press_on_return()
        .w_full()
        .h(40.0)
        .px(12.0)
        .gap(12.0)
        .radius(12.0)
        .items_center()
        .focus_highlight(look.soft(0.1))
}

/// Prism's playlists, and a new one.
fn picker(s: &State, look: &Look, count: usize) -> El {
    let Some(p) = &s.pages.popup else {
        return el();
    };
    let title = match count {
        1 => "Add to playlist".to_owned(),
        n => format!("Add {n} songs to playlist"),
    };
    let name = text_input(&p.name, style(15.0, 400.0, 20.0))
        .key("new-list-name")
        .single_line()
        .label("Name of a new playlist")
        .placeholder("New playlist", look.quiet())
        .max_len(LONGEST_NAME)
        .grow(1.0)
        .min_w(0.0)
        .on_edit(|s: &mut State| match &mut s.pages.popup {
            Some(p) => &mut p.name,
            // Never drawn without the picker: the edit goes nowhere that is shown.
            None => &mut s.search.edit,
        })
        .on_submit(|s: &mut State, _| s.add_to(None));
    let new = row()
        .w_full()
        .h(44.0)
        .mb(6.0)
        .pl(14.0)
        .pr(4.0)
        .gap(8.0)
        .items_center()
        .radius(ui::PILL)
        .fill(look.soft(0.06))
        .focus_within_ring(2.0, 0.0, look.0.primary.to_rune())
        .child(name)
        .child(
            aside(
                look,
                "new-list".into(),
                "Create",
                "Create the playlist and add".into(),
            )
            .on_press(|s: &mut State| s.add_to(None)),
        );
    let lists = s.pages.now.library.lists.iter().map(|l| {
        let id = l.id.clone();
        let songs = match l.songs {
            1 => "1 song".to_owned(),
            n => format!("{n} songs"),
        };
        menu_line(look, format!("list-{id}"), &format!("{}, {songs}", l.title))
            .role("button")
            .h(50.0)
            .on_press(move |s: &mut State| s.add_to(Some(id.clone())))
            .child(two_lines(look, &l.title, 15.0, 18.0, songs))
    });
    col()
        .w(320.0)
        .child(
            text(title)
                .role("heading")
                .level(2)
                .font(style(16.0, 500.0, 20.0))
                .px(12.0)
                .pt(8.0)
                .pb(10.0),
        )
        .child(new)
        .child(
            col()
                .key("picker-lists")
                .scroll(ScrollSpec::default())
                .w_full()
                .max_h(300.0)
                .shrink()
                .min_h(0.0)
                .children(lists),
        )
}

/// What was just done, for a moment.
pub fn toast(s: &State, scheme: &Scheme) -> Option<El> {
    let (word, _) = s.pages.toast.as_ref()?;
    let look = Look(scheme);
    let foot = if s.player.song().is_some() {
        MINI_SPACE
    } else {
        24.0
    };
    // The screen reader has heard it already ([crate::pages::Pages::said]).
    Some(
        row()
            .key("toast")
            .a11y_hidden()
            .pin(Some(shell::RAIL), None, Some(0.0), Some(foot))
            .justify_center()
            .child(
                look.panel(row())
                    .px(20.0)
                    .py(12.0)
                    .max_w(520.0)
                    .radius(ui::PILL)
                    .fill(look.0.surface_container_highest.to_rune())
                    .shadow(
                        8.0,
                        24.0,
                        Color {
                            r: 0.0,
                            g: 0.0,
                            b: 0.0,
                            a: 0.4,
                        },
                    )
                    .child(text(word.clone()).font(style(14.0, 500.0, 18.0)).truncate()),
            ),
    )
}
