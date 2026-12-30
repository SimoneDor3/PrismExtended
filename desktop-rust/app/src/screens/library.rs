//! Library (design/library.md, mockups library-*.png), and the pages that show tiles as it does: a folder's, and the
//! whole of a row of an artist's.

use crate::State;
use crate::library::{
    COLUMNS, DONE, Grab, HEADING, LINK, PAGE, Played, ROW, id_of, row_key, songs_of, tile_key,
};
use crate::pages::{Menu, Open};
use crate::screens::pages::{
    PLAY, SHUFFLE, Track, WARN, action, block, foot, is_open, round, scrolling, title, top_bar,
    track,
};
use crate::screens::player::{button, rgb, spectrum, style};
use crate::screens::search::{
    CARD_GAP, EDGE, Look, chip, chip_shape, chip_text, inside, message, picture, two_lines, under,
};
use crate::shell::{self, Dest, glyph};
use crate::theme::{Scheme, ToRune, TypeRole, type_style, ui};
use prism_core::library::is_own;
use prism_core::my_library::{NEW_PLAYLIST, Tab, Tile, Yours, count_of};
use prism_core::pages::{How, Items, Page, Place};
use prism_core::search::Trouble;
use rune::{Cursor, El, GrowthSpec, HasPopup, Icon, Phase, ScrollSpec, col, el, icon, row, text};
use std::rc::Rc;

glyph!(EDIT, "Edit");
glyph!(LIST, "Queue");
glyph!(SLIDERS, "Settings");
glyph!(LINK_ICON, "Link");
glyph!(SWAP, "SwapVertical");
glyph!(CHECK, "Check");
glyph!(SORT, "Sort");
glyph!(ADD, "Add");
glyph!(FOLDER, "Folder");
glyph!(UPLOAD, "Upload");
glyph!(MORE, "More");
glyph!(PIN, "Pin");
glyph!(HANDLE, "DragHandle");

/// A cover at the usual window's width.
const TILE: f32 = 170.0;
/// Placeholders while the tiles load.
const BLANKS: usize = 9;
/// The narrowest one is, whatever the listener chose.
const LEAST: f32 = 96.0;
/// The two lines under a cover, and the gap to the next row.
const CAPTION: f32 = 62.0;
/// The second of the two.
const DETAIL: f32 = 18.0;

/// One line of what scrolls under the page's head.
#[derive(Clone, Copy)]
enum Line {
    /// The tiles from this one.
    Tiles(usize),
    Song(usize),
    Played(usize),
    Arranged(usize),
    /// Placeholders: a row of tiles from this one, or of songs.
    Blank(usize),
    BlankSong,
    Trouble,
    Foot,
}

/// How the tiles stand: how many beside each other, and a cover's side.
#[derive(Clone, Copy)]
struct Grid {
    columns: usize,
    side: f32,
    list: bool,
    /// The line under each name.
    details: bool,
}

impl Grid {
    fn new(yours: &Yours, list: bool, window: f32) -> Grid {
        let width = window - shell::RAIL - 2.0 * EDGE;
        let fit = |side: f32| ((width + CARD_GAP) / (side + CARD_GAP)).floor().max(1.0) as usize;
        let columns = match yours.number(COLUMNS) {
            Some(n) if n > 0 => (n as usize).min(fit(LEAST)),
            _ => fit(TILE),
        };
        let columns = if list { 1 } else { columns };
        Grid {
            columns,
            side: (width - (columns - 1) as f32 * CARD_GAP) / columns as f32,
            list,
            details: yours.flag("library_subtitles", true),
        }
    }

    fn height(self) -> f32 {
        match (self.list, self.details) {
            (true, _) => ROW,
            (_, true) => self.side + CAPTION,
            (_, false) => self.side + CAPTION - DETAIL,
        }
    }

    fn lines(self, tiles: usize) -> impl Iterator<Item = Line> {
        (0..tiles).step_by(self.columns).map(Line::Tiles)
    }
}

pub fn view(s: &State, scheme: &Scheme, window: f32) -> El {
    let look = Look(scheme);
    let (l, now) = (&s.library, &s.pages.now);
    let yours = &now.yours;
    let grid = Grid::new(yours, yours.as_list(l.tab), window);
    let tiles = l.tab.has_tiles();
    let failed = unread(s).is_some();
    let empty = match l.tab {
        Tab::Playlists => yours.playlists.is_empty() && yours.folders.is_empty() && !yours.uploads,
        Tab::Albums | Tab::Artists => l.tiles.is_empty(),
        Tab::Songs => l.songs.is_empty(),
        Tab::History => l.played.is_empty(),
    };
    let coming = empty
        && match l.tab {
            Tab::History => l.of_account && now.history.is_none(),
            tab => now.reading.contains(&tab),
        };
    let mut lines: Vec<Line> = match l.tab {
        _ if coming && tiles && !grid.list => {
            (0..BLANKS).step_by(grid.columns).map(Line::Blank).collect()
        }
        _ if coming => vec![Line::BlankSong; 8],
        Tab::Songs => (0..l.songs.len()).map(Line::Song).collect(),
        Tab::History => (0..l.played.len()).map(Line::Played).collect(),
        _ => match &l.order {
            Some(order) => (0..order.len()).map(Line::Arranged).collect(),
            None => grid.lines(l.tiles.len()).collect(),
        },
    };
    let nothing = empty && !coming && !failed;
    if nothing {
        lines.clear();
    }
    if failed {
        lines.push(Line::Trouble);
    }
    lines.push(Line::Foot);
    let scrolled = l.scrolled.clone();
    let content = col()
        .key(PAGE)
        .scroll(ScrollSpec::default())
        .on_scroll_offset(move |at| scrolled.set(at.offset[1]))
        .grow(1.0)
        .min_w(0.0)
        .h_full()
        .pt(30.0)
        .child(head(s, &look))
        .child(tabs(s, &look))
        .children((!nothing || l.tab == Tab::History).then(|| tools(s, &look, coming)))
        .children(nothing.then(|| nothing_yet(s, &look)))
        .child(list("library-list", l.tab.label(), grid, lines));
    row()
        .w_full()
        .grow(1.0)
        .min_h(0.0)
        .child(shell::rail(scheme, Dest::Library))
        .child(content)
}

/// What scrolls, only the part of it that shows.
fn list(key: &str, label: &str, grid: Grid, lines: Vec<Line>) -> El {
    let lines = Rc::<[Line]>::from(lines);
    let of = lines.clone();
    let height = match lines.first() {
        Some(Line::Tiles(_) | Line::Blank(_)) => grid.height(),
        _ => ROW,
    };
    col()
        .key(key.to_owned())
        .role("list")
        .label(label.to_owned())
        .mx(EDGE)
        .growth(GrowthSpec::default())
        .virtual_rows(
            lines.len(),
            height,
            move |s: &State, i| match of[i] {
                Line::Tiles(at) => match tile_at(s, at) {
                    Some(tile) => format!("tiles-{}", id_of(&tile)).into(),
                    None => format!("tiles-{at}").into(),
                },
                Line::Song(at) => match s.library.songs.get(at) {
                    Some(song) => format!("song-row-{}", song.id).into(),
                    None => format!("liked-{at}").into(),
                },
                Line::Played(at) => format!("played-{at}").into(),
                Line::Arranged(at) => match arranged(s, at) {
                    Some(item) => format!("arranged-{}", item.id()).into(),
                    None => format!("arranged-{at}").into(),
                },
                Line::Blank(_) | Line::BlankSong => format!("library-blank-{i}").into(),
                Line::Trouble => "library-trouble".into(),
                Line::Foot => "library-foot".into(),
            },
            move |s: &State, i| {
                let look = Look(s.scheme());
                match lines[i] {
                    Line::Tiles(at) => {
                        let tiles = (at..at + grid.columns).filter_map(|i| tile_at(s, i));
                        let e = row().w_full().gap(CARD_GAP).items_start();
                        e.children(tiles.map(|t| tile(s, &look, t, grid)))
                    }
                    Line::Song(at) => liked(s, &look, at),
                    Line::Played(at) => played(s, &look, at),
                    Line::Arranged(at) => arranged_row(s, &look, at),
                    Line::Blank(at) => blank_tiles(s, &look, grid, at),
                    Line::BlankSong => blank_song(&look),
                    Line::Trouble => trouble(s, &look),
                    Line::Foot => foot(s),
                }
            },
        )
}

// ---------------------------------------------------------------- the page's head

fn head(s: &State, look: &Look) -> El {
    let tab = s.library.tab;
    let menu = |key: &'static str, label, glyph, menu: Menu| {
        let open = is_open(s, &menu);
        round(look, key, label, glyph, false)
            .has_popup(HasPopup::Menu)
            .expanded(open)
            .on_press(move |s: &mut State| s.open_menu(menu.clone(), key.into(), key.into()))
    };
    let tiles = tab.has_tiles();
    let on = s.pages.now.yours.as_list(tab);
    let view = tiles.then(|| {
        round(look, "library-view", "Show as a list", &LIST, on)
            .role("switch")
            .checked(on)
            .on_press(State::turn_view)
    });
    let options = tiles.then(|| menu("library-options", "Options", &SLIDERS, Menu::Options));
    inside(row())
        .key("library-head")
        .items_center()
        .gap(10.0)
        .child(
            text("Library")
                .key(HEADING)
                .role("heading")
                .level(1)
                .font(type_style(TypeRole::DisplayMedium))
                .grow(1.0),
        )
        .child(menu("library-edit", "Edit what shows", &EDIT, Menu::Shown))
        .children(view)
        .children(options)
}

fn tabs(s: &State, look: &Look) -> El {
    let shown = Tab::ALL.into_iter();
    let shown = shown.filter(|t| s.pages.now.yours.shows_tab(*t));
    let chips = shown.map(|tab| {
        chip(
            look,
            format!("tab-{}", tab.label()),
            tab.label(),
            tab == s.library.tab,
        )
        .on_press_tx(move |s: &mut State, tx| s.show_tab(tab, tx))
    });
    inside(row())
        .key("library-tabs")
        .role("tablist")
        .label("Library")
        .mt(12.0)
        .gap(8.0)
        .children(chips)
}

/// A small button in the line over the list.
fn tool(look: &Look, key: &str, label: &str, glyph: &'static Icon) -> El {
    look.panel(chip_shape(key.to_owned(), label.to_owned()))
        .gap(9.0)
        .hover_fill(look.0.surface_container_highest.to_rune())
        .child(icon(glyph, 16.0))
        .child(chip_text(label))
}

/// How many there are, what can be done with them all, and their order.
fn tools(s: &State, look: &Look, coming: bool) -> El {
    let l = &s.library;
    let yours = &s.pages.now.yours;
    let count = match l.tab {
        Tab::Playlists => count_of(l.playlists, "playlist"),
        Tab::Songs => count_of(l.songs.len(), "song"),
        Tab::Albums => count_of(l.tiles.len(), "album"),
        Tab::Artists => count_of(l.tiles.len(), "artist"),
        Tab::History => String::new(),
    };
    let count = (!coming && !count.is_empty()).then(|| {
        text(count)
            .key("library-count")
            .font(style(15.0, 400.0, 20.0))
            .color(look.quiet())
    });
    let mut all: Vec<El> = Vec::new();
    match l.tab {
        Tab::Playlists if l.order.is_some() => {
            all.push(tool(look, DONE, "Done", &CHECK).on_press(State::rearrange));
        }
        Tab::Playlists => {
            all.push(
                tool(look, LINK, "Open a link", &LINK_ICON)
                    .has_popup(HasPopup::Dialog)
                    .expanded(is_open(s, &Menu::Link))
                    .on_press(|s: &mut State| s.open_menu(Menu::Link, LINK.into(), LINK.into())),
            );
            if l.playlists > 1 {
                all.push(tool(look, DONE, "Rearrange", &SWAP).on_press(State::rearrange));
            }
        }
        Tab::Songs if !coming => {
            let play = tool(look, "library-play", "Play", &PLAY);
            let shuffle = tool(look, "library-shuffle", "Shuffle", &SHUFFLE);
            all.push(play.on_press(|s: &mut State| s.play_liked(0, false)));
            all.push(shuffle.on_press(|s: &mut State| s.play_liked(0, true)));
        }
        Tab::History if yours.signed_in => {
            for (label, of_account) in [("This PC", false), ("Your account", true)] {
                let on = l.of_account == of_account;
                let key = format!("history-{of_account}");
                all.push(
                    chip(look, key, label, on)
                        .on_press(move |s: &mut State| s.show_history(of_account)),
                );
            }
        }
        _ => {}
    }
    let sorts = l.tab.sorts().iter();
    let mut sort = sorts.filter(|(name, _)| *name == yours.sort(l.tab));
    let sort = sort.next().filter(|_| l.order.is_none()).map(|(_, label)| {
        let menu = Menu::LibrarySort(l.tab);
        let open = is_open(s, &menu);
        let key = "library-sort";
        button(key, format!("Sort by: {label}"))
            .has_popup(HasPopup::Menu)
            .expanded(open)
            .h(39.0)
            .px(10.0)
            .mr(-10.0)
            .radius(ui::PILL)
            .hover_fill(look.soft(0.06))
            .press_fill(look.soft(0.12))
            .child(
                row()
                    .h_full()
                    .items_center()
                    .gap(10.0)
                    .child(icon(&SORT, 18.0))
                    .child(chip_text(label)),
            )
            .on_press(move |s: &mut State| s.open_menu(menu.clone(), key.into(), key.into()))
    });
    inside(row())
        .key("library-tools")
        .mt(16.0)
        .mb(14.0)
        .min_h(39.0)
        .gap(12.0)
        .items_center()
        .children(count)
        .children(all)
        .child(el().grow(1.0))
        .children(sort)
}

fn nothing_yet(s: &State, look: &Look) -> El {
    let l = &s.library;
    let yours = &s.pages.now.yours;
    let words = match l.tab {
        Tab::Playlists => "Your playlists and saved albums will be here.",
        Tab::Songs => "Songs you like will be here.",
        Tab::Albums => "Albums you save will be here.",
        Tab::Artists => "Artists you follow will be here.",
        Tab::History => "What you play will be here.",
    };
    let key = "library-new";
    let new = (l.tab == Tab::Playlists).then(|| {
        action(look, key, "New playlist", &ADD, false)
            .has_popup(HasPopup::Dialog)
            .expanded(is_open(s, &Menu::NewList))
            .on_press(move |s: &mut State| s.open_menu(Menu::NewList, key.into(), key.into()))
    });
    let sign_in = (!yours.signed_in && l.tab != Tab::History).then(|| {
        button("library-sign-in", "Sign in with your phone")
            .h(48.0)
            .px(26.0)
            .radius(ui::PILL)
            .fill(rgb(0xffffff))
            .hover_fill(rgb(0xe6e6e6))
            .child(
                text("Sign in with your phone")
                    .font(style(16.0, 500.0, 20.0))
                    .color(rgb(0x000000)),
            )
            .on_press_tx(State::sign_in_here)
    });
    message(look, words.into()).child(
        row()
            .mt(14.0)
            .gap(12.0)
            .items_center()
            .children(new)
            .children(sign_in),
    )
}

/// Why the account's part of the tab didn't load, when it didn't.
fn unread(s: &State) -> Option<Trouble> {
    let (l, now) = (&s.library, &s.pages.now);
    if l.tab == Tab::History {
        let read = now.history.as_ref().filter(|_| l.of_account)?;
        return read.as_ref().err().copied();
    }
    let mut unread = now.unread.iter();
    unread.find(|(t, _)| *t == l.tab).map(|(_, why)| *why)
}

/// What of the account didn't load; a press asks for it again.
fn trouble(s: &State, look: &Look) -> El {
    let tab = s.library.tab;
    let what = tab.label().to_lowercase();
    let why = unread(s).and_then(Trouble::reason);
    let why = why.map_or(String::new(), |why| format!("{why} "));
    let said = format!("Your YouTube Music {what} didn't load. {why}Try again.");
    row().w_full().pt(8.0).pb(8.0).child(
        look.panel(button("library-again", said.clone()))
            .min_w(0.0)
            .px(18.0)
            .py(10.0)
            .radius(ui::PILL)
            .hover_fill(look.0.surface_container_highest.to_rune())
            .child(
                text(said)
                    .font(style(15.0, 500.0, 20.0))
                    .color(rgb(WARN))
                    .truncate(),
            )
            .on_press_tx(State::sync_again),
    )
}

// ---------------------------------------------------------------- tiles

/// Tile `i` of what shows: of the page that is open, or of Library.
fn tile_at(s: &State, i: usize) -> Option<Tile> {
    if s.pages.top().is_none() {
        return s.library.tiles.get(i).cloned();
    }
    match s.pages.page() {
        Page::Items(page) => page.items.get(i).cloned().map(Tile::Item),
        _ => None,
    }
}

/// Its title and the line under it.
fn words(yours: &Yours, tile: &Tile) -> (String, String) {
    match tile {
        Tile::New if yours.signed_in => ("New playlist".into(), "On YouTube Music".into()),
        Tile::New => ("New playlist".into(), "Kept here, synced".into()),
        Tile::Uploads => ("Uploads".into(), "YouTube Music".into()),
        Tile::Folder(f) => {
            let lists = count_of(yours.lists_in(f).len(), "playlist");
            (f.name.clone(), format!("Folder · {lists}"))
        }
        Tile::Item(i) => (i.title().into(), under(i, false)),
    }
}

/// The cover, or what stands for one.
fn face(s: &State, look: &Look, tile: &Tile, side: f32, radius: f32) -> El {
    let plain = |fill, glyph: &'static Icon| {
        el().size(side, side)
            .radius(radius)
            .fill(fill)
            .center()
            .a11y_hidden()
            .child(icon(glyph, if side > 60.0 { 34.0 } else { 20.0 }))
    };
    match tile {
        Tile::New => plain(rgb(0x7c5cff), &ADD),
        Tile::Uploads => plain(look.raised(), &UPLOAD),
        Tile::Folder(f) => match s.pages.now.yours.lists_in(f).first() {
            Some(first) if first.thumbnail().is_some() => picture(s, look, first, side, radius),
            _ => plain(look.raised(), &FOLDER),
        },
        Tile::Item(item) if is_own(item.id()) => {
            let out = side + 4.0;
            let light = el()
                .absolute(-2.0, -2.0)
                .size(out, out)
                .radius(radius + 2.0);
            // Opaque under the cover: the light is only its edge.
            let under = el().absolute(0.0, 0.0).size(side, side);
            el().size(side, side)
                .a11y_hidden()
                .child(spectrum(light))
                .child(under.radius(radius).fill(look.raised()))
                .child(picture(s, look, item, side, radius))
        }
        Tile::Item(item) => picture(s, look, item, side, radius),
    }
}

/// A tile: a cover with its two lines, or a row of the list. A right-click, the Menu key, or the ⋯ under the pointer
/// opens its menu.
fn tile(s: &State, look: &Look, tile: Tile, grid: Grid) -> El {
    let yours = &s.pages.now.yours;
    let (title, under) = words(yours, &tile);
    let key = tile_key(&tile);
    let pinned = yours.pinned(&id_of(&tile));
    let pin = pinned.then(|| icon(&PIN, 13.0).color(look.quiet()));
    let said = format!("{title}, {under}{}", if pinned { ", pinned" } else { "" });
    let menu = match &tile {
        Tile::Folder(f) => Some(Menu::Folder(f.clone())),
        Tile::Item(i) => Some(Menu::Item(i.clone())),
        Tile::New | Tile::Uploads => None,
    };
    let round = matches!(&tile, Tile::Item(i) if matches!(Place::of(i), Some(Place::Artist(_))));
    let open = tile.clone();
    let press = col()
        .key(key.clone())
        .role("button")
        .label(said)
        .focusable(true)
        .press_on_return()
        .on_press_tx(move |s: &mut State, tx| s.press_tile(&open, tx));
    let press = if grid.list {
        press.w_full().h(ROW).px(10.0).radius(14.0).child(
            row()
                .h_full()
                .gap(14.0)
                .items_center()
                .child(face(s, look, &tile, 44.0, ui::SMALL_ART))
                .child(match grid.details {
                    true => two_lines(look, &title, 15.0, 18.0, under),
                    false => text(title.clone())
                        .font(style(15.0, 500.0, 18.0))
                        .truncate()
                        .grow(1.0)
                        .min_w(0.0),
                })
                .children(pin)
                // Room for the ⋯, which stands over it.
                .child(el().w(44.0)),
        )
    } else {
        let line = |t: El| match round {
            true => t.w_full().truncate().align(rune::Align::Center),
            false => t.w_full().truncate(),
        };
        let captions = {
            let title = line(text(title.clone()).font(style(15.0, 500.0, 20.0))).min_w(0.0);
            let title = row().w_full().gap(6.0).items_center().child(title.shrink());
            let under = grid.details.then(|| {
                let font = style(13.0, 400.0, DETAIL);
                line(text(under).font(font).color(look.quiet()))
            });
            col()
                .w_full()
                .mt(8.0)
                .child(title.children(pin))
                .children(under)
        };
        press
            .w(grid.side)
            .radius(ui::ART)
            .child(face(s, look, &tile, grid.side, ui::ART))
            .child(captions)
    };
    let place = row().key(format!("cell-{}", id_of(&tile))).hover_group();
    let place = match grid.list {
        true => place.w_full().radius(14.0).hover_fill(look.soft(0.06)),
        false => place.w(grid.side).mb(16.0),
    };
    let Some(menu) = menu else {
        return place.child(press);
    };
    let anchor = format!("tile-more-{}", id_of(&tile));
    let (by_press, more, back) = (menu.clone(), anchor.clone(), key.clone());
    let more_button = button(anchor.clone(), format!("More for {title}"))
        .focusable(false)
        .has_popup(HasPopup::Menu)
        .expanded(is_open(s, &menu))
        .size(36.0, 36.0)
        .radius(ui::PILL)
        .group_opacity(0.0, 1.0)
        .child(icon(&MORE, 18.0))
        .on_press(move |s: &mut State| s.open_menu(by_press.clone(), more.clone(), back.clone()));
    let more_button = match grid.list {
        true => more_button
            .pin(None, Some((ROW - 36.0) / 2.0), Some(10.0), None)
            .hover_fill(look.soft(0.1)),
        // On a cover of any colour.
        false => more_button
            .pin(None, Some(8.0), Some(8.0), None)
            .fill(look.0.surface_container_highest.to_rune()),
    };
    place
        .on_secondary_press(move |s: &mut State, _, _| {
            s.open_menu(menu.clone(), anchor.clone(), key.clone());
        })
        .child(press)
        .child(more_button)
}

/// The first of them all is New playlist, which is there already.
fn blank_tiles(s: &State, look: &Look, grid: Grid, at: usize) -> El {
    let new =
        at == 0 && s.library.tab == Tab::Playlists && s.pages.now.yours.shows_tile(NEW_PLAYLIST);
    let blanks = (BLANKS - at).min(grid.columns) - usize::from(new);
    let blank = || block(look, grid.side, grid.side, ui::ART).a11y_hidden();
    row()
        .w_full()
        .h(grid.height())
        .gap(CARD_GAP)
        .items_start()
        .children(new.then(|| tile(s, look, Tile::New, grid)))
        .children((0..blanks).map(|_| blank()))
}

fn blank_song(look: &Look) -> El {
    row()
        .a11y_hidden()
        .h(ROW)
        .px(10.0)
        .gap(14.0)
        .items_center()
        .child(block(look, 44.0, 44.0, ui::SMALL_ART))
        .child(
            col()
                .gap(6.0)
                .child(block(look, 180.0, 14.0, 7.0))
                .child(block(look, 110.0, 14.0, 7.0)),
        )
}

// ---------------------------------------------------------------- songs

fn song_row<'a>(tag: &'a str, song: &'a prism_core::ytm::model::Song) -> Track<'a> {
    Track {
        tag,
        song,
        number: None,
        art: true,
        popular: false,
        height: ROW,
        moves: None,
    }
}

fn liked(s: &State, look: &Look, at: usize) -> El {
    match s.library.songs.get(at) {
        Some(song) => track(s, look, song_row("song", song), move |s, _| {
            s.play_liked(at, false);
        }),
        None => el(),
    }
}

fn played(s: &State, look: &Look, at: usize) -> El {
    match s.library.played.get(at) {
        Some(Played::Day(day)) => text(day.clone())
            .role("heading")
            .level(2)
            .font(style(18.0, 400.0, 24.0))
            .pt(if at == 0 { 0.0 } else { 20.0 })
            .pb(8.0),
        Some(Played::Song(song)) => {
            let radio = song.clone();
            // The same song may have been played more than once.
            let tag = format!("played-{at}");
            track(s, look, song_row(&tag, song), move |s, _| {
                s.ask(crate::player::Ask::Radio(radio.clone()));
            })
        }
        None => el(),
    }
}

// ---------------------------------------------------------------- the listener's own order

fn arranged(s: &State, at: usize) -> Option<&prism_core::ytm::model::BrowseItem> {
    s.library.order.as_ref()?.get(at)
}

fn arranged_row(s: &State, look: &Look, at: usize) -> El {
    let Some(item) = arranged(s, at) else {
        return el();
    };
    let l = &s.library;
    let held = l.grab.is_some_and(|g| g.from == at);
    let under = under(item, false);
    let line = row()
        .key(row_key(item))
        .role("listitem")
        .label(format!("{}, {under}", item.title()))
        .description_static("Alt with an arrow moves it")
        .focusable(true)
        .grow(1.0)
        .min_w(0.0)
        .h_full()
        .pl(10.0)
        .gap(14.0)
        .radius(14.0)
        .items_center()
        .child(face(
            s,
            look,
            &Tile::Item(item.clone()),
            44.0,
            ui::SMALL_ART,
        ))
        .child(two_lines(look, item.title(), 15.0, 18.0, under))
        .on_key(move |s: &mut State, ev, tx| s.arrange_key(at, ev, tx));
    let handle = el()
        .key(format!("arrange-drag-{}", item.id()))
        .size(48.0, 48.0)
        .center()
        .a11y_hidden()
        .cursor(if held { Cursor::Grabbing } else { Cursor::Grab })
        .opacity(0.6)
        .child(icon(&HANDLE, 20.0))
        .on_drag(move |s: &mut State, d, _| match d.phase {
            Phase::Down | Phase::Move => s.library.grab = Some(Grab { from: at, dy: d.dy }),
            Phase::Up if d.cancelled() => s.library.grab = None,
            Phase::Up => s.drop_list(),
        });
    let e = row()
        .w_full()
        .h(ROW)
        .radius(14.0)
        .items_center()
        .offset(0.0, l.aside(at, &s.pages.now.yours))
        .child(line)
        .child(handle);
    match held {
        // Opaque: it passes over the others.
        true => e
            .offset_motion(rune::Anim::INSTANT)
            .raise()
            .fill(look.0.surface_container_highest.to_rune()),
        false => e.hover_fill(look.soft(0.06)),
    }
}

// ---------------------------------------------------------------- the pages of tiles

/// A folder's playlists, or the whole of a row of an artist's page.
pub(crate) fn items_page(s: &State, look: &Look, open: &Open, page: &Items, window: f32) -> El {
    let grid = Grid::new(&s.pages.now.yours, false, window);
    let folder = match &open.place {
        Place::Folder(id) => s.pages.now.yours.folder(id).cloned(),
        _ => None,
    };
    let any = page.items.iter().any(|i| songs_of(i).is_some());
    let play = folder.filter(|_| any).map(|f| {
        let shuffled = f.clone();
        row()
            .mt(17.0)
            .gap(12.0)
            .child(
                action(look, "page-play", "Play", &PLAY, true)
                    .on_press(move |s: &mut State| s.gather_folder(&f, How::Play)),
            )
            .child(
                action(look, "page-shuffle", "Shuffle", &SHUFFLE, false)
                    .on_press(move |s: &mut State| s.gather_folder(&shuffled, How::Shuffle)),
            )
    });
    let mut lines: Vec<Line> = grid.lines(page.items.len()).collect();
    lines.push(Line::Foot);
    let body = scrolling(open).h_full().child(top_bar(Vec::new())).child(
        inside(col())
            .key("page-head")
            .mt(14.0)
            .mb(20.0)
            .child(
                text(page.title.clone())
                    .key("page-title")
                    .role("heading")
                    .level(1)
                    .font(title(34.0, 300.0, 40.0, -0.5))
                    .truncate(),
            )
            .children(play),
    );
    let nothing = page.items.is_empty();
    let nothing = nothing.then(|| message(look, "Nothing in here yet.".into()).mt(52.0));
    body.children(nothing)
        .child(list("page-items", &page.title, grid, lines))
}
