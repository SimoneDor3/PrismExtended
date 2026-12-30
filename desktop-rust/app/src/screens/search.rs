//! Search (design/search.md, mockups search-*.png).

use crate::State;
use crate::covers::{MEDIUM, SMALL};
use crate::pages::opens;
use crate::player::time;
use crate::screens::player::{LIGHT, MINI_SPACE, button, figures, rgb, style};
use crate::search::{BOX, FAILED, FILTERS, PAGE, Pick, SEARCHES_SHOWN, nothing, playable, reason};
use crate::shell::{self, Dest, glyph, spinner};
use crate::theme::{Scheme, ToRune, TypeRole, type_style, ui};
use prism_core::search::{Ask, Found, LONGEST, Paging, Results, Trouble, is_video};
use prism_core::ytm::model::BrowseItem;
use prism_core::ytm::req::SearchFilter;
use prism_core::ytm::search_rank::{Section, TopSearch};
use rune::{
    Align, AutoComplete, Color, El, GrowthSpec, HasPopup, InputMode, Key, ScrollSpec, Tx, col, el,
    icon, row, text, text_input,
};
use std::f32::consts::FRAC_PI_2;

glyph!(SEARCH, "Search");
glyph!(CLOSE, "Close");
glyph!(HISTORY, "History");
glyph!(PERSON, "Person");

const SUGGESTIONS: &str = "search-suggestions";
/// The page's edge, and the widest the box is.
pub(crate) const EDGE: f32 = 40.0;
const BOX_WIDTH: f32 = 760.0;
pub(crate) const CARD: f32 = 150.0;
pub(crate) const CARD_GAP: f32 = 18.0;
/// A row of a list: 44 px of picture with 7 above and below.
pub(crate) const ROW: f32 = 58.0;
/// The songs beside the top result.
const BESIDE: usize = 4;

/// The page's inks and fills.
pub(crate) struct Look<'a>(pub(crate) &'a Scheme);

impl Look<'_> {
    /// Quieter text.
    pub(crate) fn quiet(&self) -> Color {
        self.0.ink2(0).to_rune()
    }

    pub(crate) fn soft(&self, a: f32) -> Color {
        self.0.on_surface.alpha(a).to_rune()
    }

    pub(crate) fn raised(&self) -> Color {
        self.0.surface_container_high.to_rune()
    }

    /// What is raised, with its hairline.
    pub(crate) fn panel(&self, e: El) -> El {
        e.fill(self.raised()).border(1.0, self.soft(0.1))
    }
}

pub fn view(s: &State, scheme: &Scheme, window: f32) -> El {
    let look = Look(scheme);
    let page = &s.search;
    let picks = page.picks();
    // What shows is for the box's text: while suggestions for it are up, there is nothing under them.
    let body: Vec<El> = if !picks.is_empty() {
        vec![suggestions(s, &look, &picks)]
    } else if let Some(asked) = &page.asked {
        let mut all = vec![chips(&look, asked.filter)];
        all.extend(match page.results() {
            None => loading(&look, asked.filter, window),
            Some(r) => results(s, &look, r, &asked.query, window),
        });
        all
    } else {
        landing(s, &look)
    };
    let foot = if s.player.song().is_some() {
        MINI_SPACE
    } else {
        30.0
    };
    let content = col()
        .key(PAGE)
        .scroll(ScrollSpec::default())
        .grow(1.0)
        .min_w(0.0)
        .h_full()
        .pt(30.0)
        .child(
            inside(text("Search"))
                .key("search-heading")
                .role("heading")
                .level(1)
                .font(type_style(TypeRole::DisplayMedium)),
        )
        .child(search_box(s, &look, !picks.is_empty()))
        .children(
            body.into_iter()
                .enumerate()
                .map(|(i, part)| col().key(format!("search-part-{i}")).w_full().child(part)),
        )
        // Not padding, which the scrolling leaves out.
        .child(el().key("search-foot").h(foot));
    row()
        .w_full()
        .grow(1.0)
        .min_h(0.0)
        .child(shell::rail(scheme, Dest::Search))
        .child(content)
}

/// Between the page's edges. Rows that scroll sideways reach past them.
pub(crate) fn inside(e: El) -> El {
    e.mx(EDGE)
}

pub(crate) fn heading(t: &str) -> El {
    text(t.to_owned())
        .role("heading")
        .level(2)
        .font(style(22.0, 400.0, 28.0))
        .truncate()
}

/// A small button of text beside a heading.
pub(crate) fn aside(look: &Look, key: String, label: &str, said: String) -> El {
    button(key, said)
        .px(10.0)
        .py(5.0)
        .radius(ui::PILL)
        .hover_fill(look.soft(0.06))
        .press_fill(look.soft(0.12))
        .child(
            text(label.to_owned())
                .font(style(14.0, 500.0, 18.0))
                .color(look.quiet()),
        )
}

// ---------------------------------------------------------------- the box

fn search_box(s: &State, look: &Look, listed: bool) -> El {
    let page = &s.search;
    let input = text_input(&page.edit, style(18.0, 400.0, 24.0))
        .key(BOX)
        .single_line()
        .role("combobox")
        .label("Search")
        .has_popup(HasPopup::Listbox)
        .auto_complete(AutoComplete::List)
        .expanded(listed)
        .input_mode(InputMode::Search)
        .max_len(LONGEST)
        .placeholder("Songs, albums, artists, lyrics…", look.quiet())
        .grow(1.0)
        .min_w(0.0)
        .on_edit(|s: &mut State| &mut s.search.edit)
        .on_input_change(|s: &mut State, _| s.typed())
        .on_input_key(|s: &mut State, ev, tx| s.box_key(ev, tx))
        .on_submit(|s: &mut State, tx| s.submit(tx))
        .on_focus_change(|s: &mut State, on, _| {
            if !on {
                s.search.open = false;
                s.search.picked = None;
            }
        });
    let input = match &page.picked {
        Some(key) => input.active_descendant(key.clone()),
        None => input,
    };
    let input = if listed {
        input.controls(SUGGESTIONS)
    } else {
        input
    };
    let end = if !page.edit.text.is_empty() && !page.open {
        button("search-clear", "Clear the search")
            .size(40.0, 40.0)
            .radius(ui::PILL)
            .hover_fill(look.soft(0.06))
            .press_fill(look.soft(0.12))
            .child(icon(&CLOSE, 20.0))
            .on_press_tx(State::clear_search)
    } else {
        text("Ctrl K")
            .a11y_hidden()
            .font(style(13.0, 500.0, 18.0))
            .color(look.quiet())
            .mr(9.0)
    };
    let front = if page.waiting() {
        spinner("search-waiting", 18.0).mx(2.0)
    } else {
        icon(&SEARCH, 22.0)
    };
    let line = row()
        .key("search-line")
        .h(56.0)
        .max_w(BOX_WIDTH)
        .mt(18.0)
        .pl(20.0)
        .pr(11.0)
        .gap(14.0)
        .items_center()
        .radius(ui::PILL)
        .focus_within_ring(2.0, 2.0, look.0.primary.to_rune())
        .child(front)
        .child(input)
        .child(end);
    inside(look.panel(line))
}

fn suggestions(s: &State, look: &Look, picks: &[Pick]) -> El {
    let count = picks.len();
    let lines = picks.iter().enumerate().map(|(i, pick)| {
        let key = pick.key();
        let on = s.search.picked.as_ref() == Some(&key);
        let line = row()
            .key(key.clone())
            .role("option")
            .checked(on)
            .position_in_set(i + 1, count)
            .w_full()
            .px(14.0)
            .py(10.0)
            .gap(12.0)
            .radius(14.0)
            .items_center()
            .hover_fill(look.soft(0.06))
            // The box keeps the focus, and with it the suggestions.
            .preserve_focus_on_press(true)
            .on_press_tx(move |s: &mut State, tx| s.pick(&key, tx));
        let line = match pick {
            Pick::Text(t) => line
                .label(t.clone())
                .child(icon(&SEARCH, 22.0))
                .child(text(t.clone()).font(style(16.0, 400.0, 22.0)).truncate()),
            Pick::Typed(t) => {
                let t = format!("Search for “{t}”");
                line.label(t.clone())
                    .child(icon(&SEARCH, 22.0))
                    .child(text(t).font(style(16.0, 400.0, 22.0)).truncate())
            }
            Pick::Item(item) => {
                let under = under(item, true);
                line.label(format!("{}, {under}", item.title()))
                    .child(picture(s, look, item, 40.0, 8.0))
                    .child(two_lines(look, item.title(), 16.0, 22.0, under))
            }
        };
        if on {
            line.fill(look.0.surface_container_highest.to_rune())
        } else {
            line
        }
    });
    let list = col()
        .key(SUGGESTIONS)
        .role("listbox")
        .label("Suggestions")
        .max_w(BOX_WIDTH)
        .mt(6.0)
        .px(8.0)
        .py(8.0)
        .radius(ui::CARD)
        .children(lines);
    inside(look.panel(list))
}

// ---------------------------------------------------------------- items

/// "Artist", "Album · Daft Punk": the line under an item. `kind`: it stands among other kinds, so a song says what it is.
pub(crate) fn under(item: &BrowseItem, kind: bool) -> String {
    let name = match item {
        BrowseItem::Song { song, .. } if song.is_episode => "Episode",
        BrowseItem::Song { .. } if is_video(item) => "Video",
        BrowseItem::Song { .. } => "Song",
        BrowseItem::Album { .. } => "Album",
        BrowseItem::Playlist { .. } => "Playlist",
        BrowseItem::Artist { .. } => "Artist",
        BrowseItem::Podcast { .. } => "Podcast",
        BrowseItem::Mood { .. } => "Mood",
    };
    // YouTube's own line says the kind already.
    let said = item.subtitle().replace(" • ", " · ");
    match item {
        BrowseItem::Song { .. } if kind => format!("{name} · {said}"),
        // Beside what is typed it only says how many listen.
        BrowseItem::Artist { .. } if kind && !said.is_empty() && !said.starts_with(name) => {
            format!("{name} · {said}")
        }
        _ if said.is_empty() => name.into(),
        _ => said,
    }
}

fn round(item: &BrowseItem) -> bool {
    matches!(item, BrowseItem::Artist { .. })
}

/// The item's picture; an artist's is round, and without one shows a person.
pub(crate) fn picture(s: &State, look: &Look, item: &BrowseItem, side: f32, radius: f32) -> El {
    let px = if side * 2.0 > SMALL as f32 {
        MEDIUM
    } else {
        SMALL
    };
    let art = item.thumbnail().and_then(|url| s.art(url, px));
    let tile = el()
        .size(side, side)
        .radius(if round(item) { side / 2.0 } else { radius })
        .fill(look.soft(0.08))
        .center()
        .a11y_hidden();
    match art {
        Some(p) => tile.pixels(&p),
        None if round(item) => tile.child(icon(&PERSON, side * 0.4).opacity(0.6)),
        None => tile,
    }
}

pub(crate) fn two_lines(look: &Look, title: &str, size: f32, line: f32, under: String) -> El {
    let weight = if size > 15.0 { 400.0 } else { 500.0 };
    col()
        .grow(1.0)
        .min_w(0.0)
        .child(
            text(title.to_owned())
                .font(style(size, weight, line))
                .truncate(),
        )
        .child(
            text(under)
                .font(style(13.0, 400.0, 18.0))
                .color(look.quiet())
                .truncate(),
        )
}

/// What a press on `item` does, and how it looks: a song plays, what has a page opens, and the rest only shows.
fn pressable(
    e: El,
    look: &Look,
    item: &BrowseItem,
    under: &str,
    press: impl Fn(&mut State, &mut Tx) + 'static,
) -> El {
    let e = e.label(format!("{}, {under}", item.title()));
    if playable(item).is_some() || opens(item) {
        return e
            .role("button")
            .focusable(true)
            .press_on_return()
            .hover_fill(look.soft(0.06))
            .press_fill(look.soft(0.12))
            .on_press_tx(press);
    }
    let e = e.role("group");
    match item {
        BrowseItem::Song { .. } if is_video(item) => {
            e.description_static("Music videos don't play here yet")
        }
        BrowseItem::Song { .. } => e.opacity(0.4).description_static("Not available"),
        _ => e,
    }
}

/// A row of a list: picture, title and line, and a song's length.
fn line(s: &State, look: &Look, item: &BrowseItem, among: bool) -> El {
    let under = under(item, false);
    let id = item.id().to_owned();
    let length = match item {
        BrowseItem::Song { song, .. } if song.duration_sec > 0 => {
            Some(time(song.duration_sec.into()))
        }
        _ => None,
    };
    let e = row()
        .key(format!("found-{id}"))
        .w_full()
        .h(ROW)
        .px(10.0)
        .gap(14.0)
        .radius(14.0)
        .items_center()
        .child(picture(s, look, item, 44.0, ui::SMALL_ART))
        .child(two_lines(look, item.title(), 15.0, 18.0, under.clone()))
        .children(length.map(|t| text(t).font(figures(14.0)).color(look.quiet())));
    pressable(e, look, item, &under, move |s, tx| {
        if among {
            s.play_among(&id);
        } else {
            s.use_listed(&id, tx);
        }
    })
}

/// A card's picture and, under it, its two lines.
pub(crate) fn card(s: &State, look: &Look, item: &BrowseItem, under: String) -> El {
    let line = |t: El| {
        let t = t.w_full().truncate();
        if round(item) {
            t.align(Align::Center)
        } else {
            t
        }
    };
    col()
        .w(CARD)
        .radius(ui::ART)
        .child(picture(s, look, item, CARD, ui::ART).mb(8.0))
        .child(line(
            text(item.title().to_owned()).font(style(15.0, 500.0, 20.0)),
        ))
        .child(line(
            text(under)
                .font(style(13.0, 400.0, 18.0))
                .color(look.quiet()),
        ))
}

// ---------------------------------------------------------------- before a search

fn landing(s: &State, look: &Look) -> Vec<El> {
    let now = &s.search.now;
    let mut out = Vec::new();
    if !now.opened.is_empty() {
        out.push(inside(heading("Recently opened")).mt(26.0).mb(12.0));
        out.push(shelf(s, look, "opened", "Recently opened", &now.opened));
    }
    if !now.searches.is_empty() {
        out.push(recent(s, look));
    }
    if !now.artists.is_empty() {
        out.push(inside(heading("Your artists")).mt(26.0).mb(12.0));
        out.push(shelf(s, look, "artist", "Your artists", &now.artists));
    }
    out
}

/// A row of cards that scrolls sideways, to the window's edge. What was opened can be taken away.
fn shelf(s: &State, look: &Look, name: &'static str, label: &str, items: &[BrowseItem]) -> El {
    let forgets = name == "opened";
    let key = move |id: &str| format!("{name}-{id}");
    let cards = items.iter().enumerate().map(|(i, item)| {
        let under = under(item, true);
        let beside = items.get(i + 1).or_else(|| items.get(i.wrapping_sub(1)));
        let beside = beside.map(|b| key(b.id()));
        let (id, picked) = (item.id().to_owned(), item.clone());
        let e = card(s, look, item, under.clone())
            .key(key(&id))
            .role("button")
            .label(format!("{}, {under}", item.title()))
            .focusable(true)
            .press_on_return()
            .on_press_tx(move |s: &mut State, tx| s.open_item(&picked, tx));
        if !forgets {
            return e;
        }
        let (gone, next) = (id.clone(), beside.clone());
        let e =
            e.description_static("Delete takes it away")
                .on_key(move |s: &mut State, ev, tx| {
                    let delete = ev.key == Key::Delete;
                    if delete && !tx.key_repeat() {
                        s.forget(Ask::ForgetOpened(gone.clone()), next.clone(), true, tx);
                    }
                    delete
                });
        el().hover_group().child(e).child(
            cross(look, format!("opened-remove-{id}"), item.title())
                .absolute(CARD - 40.0, 8.0)
                .on_press_tx(move |s: &mut State, tx| {
                    s.forget(Ask::ForgetOpened(id.clone()), beside.clone(), false, tx);
                }),
        )
    });
    cards_row(format!("{name}-shelf"), label, EDGE).children(cards)
}

/// A row of cards that scrolls sideways, up to `edge` past them.
pub(crate) fn cards_row(key: String, label: &str, edge: f32) -> El {
    row()
        .key(key)
        .role("group")
        .label(label.to_owned())
        .w_full()
        .scroll_x()
        // Room for the focus ring, which the scrolling would cut.
        .py(6.0)
        .my(-6.0)
        .px(edge)
        .gap(CARD_GAP)
}

/// The cross that shows under the pointer. Delete does the same, so it is not one more stop for Tab.
fn cross(look: &Look, key: String, of: &str) -> El {
    button(key, format!("Remove {of}"))
        .focusable(false)
        .size(32.0, 32.0)
        .radius(ui::PILL)
        .fill(look.0.surface_container_highest.to_rune())
        .group_opacity(0.0, 1.0)
        .child(icon(&CLOSE, 16.0))
}

fn recent(s: &State, look: &Look) -> El {
    let all = &s.search.now.searches;
    let shown = if s.search.all {
        all.len()
    } else {
        all.len().min(SEARCHES_SHOWN)
    };
    let key = |q: &str| format!("recent-{q}");
    let chips = all[..shown].iter().enumerate().map(|(i, query)| {
        let beside = all.get(i + 1).or_else(|| all.get(i.wrapping_sub(1)));
        let beside = beside.map(|q| key(q));
        let (find, gone, crossed) = (query.clone(), query.clone(), query.clone());
        let next = beside.clone();
        let chip = look
            .panel(chip_shape(key(query), query.clone()))
            .description_static("Delete takes it away")
            .gap(9.0)
            .max_w(320.0)
            .hover_fill(look.0.surface_container_highest.to_rune())
            .child(icon(&HISTORY, 16.0))
            .child(chip_text(query))
            .on_press_tx(move |s: &mut State, tx| s.find(&find, SearchFilter::Top, tx))
            .on_key(move |s: &mut State, ev, tx| {
                let delete = ev.key == Key::Delete;
                if delete && !tx.key_repeat() {
                    s.forget(Ask::Forget(gone.clone()), next.clone(), true, tx);
                }
                delete
            });
        el().hover_group().child(chip).child(
            cross(look, format!("recent-remove-{query}"), query)
                .pin(None, Some(3.0), Some(4.0), None)
                .on_press_tx(move |s: &mut State, tx| {
                    s.forget(Ask::Forget(crossed.clone()), beside.clone(), false, tx);
                }),
        )
    });
    let title = row()
        .items_center()
        .gap(8.0)
        .mt(26.0)
        .mb(12.0)
        .child(heading("Recent searches"))
        .children((all.len() > SEARCHES_SHOWN).then(|| {
            let (label, said) = match s.search.all {
                true => ("Show fewer", "Show fewer recent searches"),
                false => ("Show all", "Show all recent searches"),
            };
            aside(look, "recent-all".into(), label, said.into())
                .on_press(|s: &mut State| s.search.all = !s.search.all)
        }))
        .child(
            aside(
                look,
                "recent-clear".into(),
                "Clear all",
                "Clear all recent searches".into(),
            )
            .on_press_tx(|s: &mut State, tx| s.forget(Ask::ForgetAll, None, true, tx)),
        );
    inside(col()).child(title).child(
        row()
            .key("recent")
            .role("group")
            .label("Recent searches")
            .w_full()
            .flex_wrap()
            .gap(8.0)
            .children(chips),
    )
}

// ---------------------------------------------------------------- the chips

fn chip_shape(key: String, label: String) -> El {
    button(key, label)
        .h(39.0)
        .px(16.0)
        .radius(ui::PILL)
        .items_center()
}

fn chip_text(t: &str) -> El {
    text(t.to_owned())
        .font(style(15.0, 500.0, 20.0))
        .min_w(0.0)
        .truncate()
}

fn chips(look: &Look, chosen: SearchFilter) -> El {
    let chips = FILTERS.iter().map(|(filter, label)| {
        let (filter, on) = (*filter, *filter == chosen);
        let chip = chip_shape(format!("filter-{label}"), (*label).into())
            .role("tab")
            .checked(on)
            .on_press_tx(move |s: &mut State, tx| s.filter(filter, tx));
        if !on {
            return look
                .panel(chip)
                .hover_fill(look.0.surface_container_highest.to_rune())
                .child(chip_text(label));
        }
        // The light goes round the chosen one.
        let stops = LIGHT.iter().enumerate();
        let stops: Vec<_> = stops.map(|(i, c)| (i as f32 / 4.0, rgb(*c))).collect();
        chip.px(2.0).linear_gradient(FRAC_PI_2, stops).child(
            row()
                .h(35.0)
                .px(15.0)
                .radius(ui::PILL)
                .items_center()
                .fill(look.raised())
                .child(chip_text(label)),
        )
    });
    inside(row())
        .key("search-filters")
        .role("tablist")
        .label("What to show")
        .mt(16.0)
        .gap(8.0)
        .children(chips)
}

// ---------------------------------------------------------------- the results

fn results(s: &State, look: &Look, r: &Results, query: &str, window: f32) -> Vec<El> {
    match &r.found {
        Found::Failed(why) => vec![failed(look, *why)],
        found if found.is_empty() => vec![message(look, nothing(query))],
        Found::Top(top) => tops(s, look, top, window),
        Found::List(_) => vec![list(s, r)],
    }
}

pub(crate) fn message(look: &Look, t: String) -> El {
    inside(col()).mt(98.0).items_center().child(
        text(t)
            .key("search-message")
            .font(style(18.0, 400.0, 26.0))
            .color(look.quiet())
            .align(Align::Center)
            .wrap(),
    )
}

fn failed(look: &Look, why: Trouble) -> El {
    didnt_load(look, FAILED, why)
        .child(try_again(look, "search-again").on_press_tx(State::search_again))
}

/// What didn't load, and why.
pub(crate) fn didnt_load(look: &Look, what: &str, why: Trouble) -> El {
    message(
        look,
        match reason(why) {
            Some(why) => format!("{what}\n{why}"),
            None => what.into(),
        },
    )
}

pub(crate) fn try_again(look: &Look, key: &str) -> El {
    let again = button(key, "Try again")
        .h(50.0)
        .mt(14.0)
        .px(30.0)
        .radius(ui::PILL)
        .hover_fill(look.0.surface_container_highest.to_rune())
        .child(text("Try again").font(style(16.0, 500.0, 20.0)));
    look.panel(again)
}

/// How many cards fit beside each other.
fn fit(window: f32) -> usize {
    let width = window - shell::RAIL - 2.0 * EDGE;
    ((width + CARD_GAP) / (CARD + CARD_GAP)).floor().max(1.0) as usize
}

fn tops(s: &State, look: &Look, top: &TopSearch, window: f32) -> Vec<El> {
    let songs = |(kind, _): &&Section| *kind == SearchFilter::Songs;
    let beside = top.sections.iter().find(songs);
    let mut out = vec![
        inside(row())
            .mt(44.0)
            .gap(CARD_GAP)
            .items_start()
            .children(top.top.as_ref().map(|t| best(s, look, t)))
            .children(beside.map(|(kind, items)| {
                let lines = items.iter().take(BESIDE);
                col()
                    .grow(1.0)
                    .min_w(0.0)
                    .child(title(look, *kind, items.len() > BESIDE).mb(12.0))
                    .children(lines.map(|item| line(s, look, item, true)))
            })),
    ];
    let most = fit(window);
    let rest = top.sections.iter().filter(|section| !songs(section));
    out.extend(rest.map(|(kind, items)| {
        let cards = items.iter().take(most).map(|item| {
            let under = under(item, false);
            let id = item.id().to_owned();
            let e = card(s, look, item, under.clone()).key(format!("card-{id}"));
            let picked = item.clone();
            pressable(e, look, item, &under, move |s, tx| {
                s.use_result(&picked, tx)
            })
        });
        inside(col())
            .child(title(look, *kind, items.len() > most).mt(26.0).mb(12.0))
            .child(
                row()
                    .role("group")
                    .label(kind_name(*kind))
                    .gap(CARD_GAP)
                    .items_start()
                    .children(cards),
            )
    }));
    out
}

fn kind_name(kind: SearchFilter) -> &'static str {
    match kind {
        SearchFilter::Top => "Top result",
        SearchFilter::Songs => "Songs",
        SearchFilter::Videos => "Videos",
        SearchFilter::Albums => "Albums",
        SearchFilter::Artists => "Artists",
        SearchFilter::FeaturedPlaylists | SearchFilter::Playlists => "Playlists",
        SearchFilter::Podcasts => "Podcasts",
        SearchFilter::Episodes => "Episodes",
    }
}

/// A kind's heading, with the way to all of it when there is more.
fn title(look: &Look, kind: SearchFilter, more: bool) -> El {
    let name = kind_name(kind);
    let chip = FILTERS.iter().any(|(f, _)| *f == kind);
    row()
        .h(28.0)
        .items_center()
        .gap(8.0)
        .child(heading(name))
        .children((more && chip).then(|| {
            let said = format!("See all {}", name.to_lowercase());
            aside(look, format!("all-{name}"), "See all", said)
                .on_press_tx(move |s: &mut State, tx| s.filter(kind, tx))
        }))
}

/// The Top result card's column, 360 wide.
fn top_column(look: &Look, inner: El) -> El {
    col()
        .w(360.0)
        .child(title(look, SearchFilter::Top, false).mb(12.0))
        .child(look.panel(inner.w_full().px(20.0).py(20.0).radius(ui::CARD)))
}

fn best(s: &State, look: &Look, item: &BrowseItem) -> El {
    let under = under(item, true);
    let inner = col()
        .key("search-top")
        .child(picture(s, look, item, 110.0, ui::ART).mb(14.0))
        .child(
            text(item.title().to_owned())
                .font(style(28.0, 300.0, 35.0))
                .truncate(),
        )
        .child(
            text(under.clone())
                .font(style(14.0, 400.0, 18.0))
                .color(look.quiet())
                .truncate(),
        );
    let picked = item.clone();
    top_column(
        look,
        pressable(inner, look, item, &under, move |s, tx| {
            s.use_result(&picked, tx)
        }),
    )
}

/// One kind's results, all the way down.
fn list(s: &State, r: &Results) -> El {
    let more = usize::from(r.next.is_some());
    inside(col())
        .key("search-list")
        .role("list")
        .label("Results")
        .mt(22.0)
        .growth(GrowthSpec::default())
        .virtual_rows(
            s.search.list().len() + more,
            ROW,
            |s: &State, i| match s.search.list().get(i) {
                Some(item) => format!("found-{}", item.id()).into(),
                // Another one for each page: coming into view is what asks for the next.
                None => format!("more-{i}").into(),
            },
            |s: &State, i| {
                let look = Look(s.scheme());
                match s.search.list().get(i) {
                    Some(item) => line(s, &look, item, false),
                    None => next_page(s, &look),
                }
            },
        )
}

fn next_page(s: &State, look: &Look) -> El {
    let failed = s
        .search
        .results()
        .is_some_and(|r| r.paging == Paging::Failed);
    let e = row().w_full().h(ROW).center().gap(14.0);
    if failed {
        return e
            .child(
                text("The rest didn't load.")
                    .font(style(15.0, 400.0, 20.0))
                    .color(look.quiet()),
            )
            .child(
                aside(look, "more-again".into(), "Try again", "Try again".into())
                    .on_press(State::more_results),
            );
    }
    e.child(spinner("more-waiting", 18.0))
        .on_mount(|s: &mut State, _| s.more_results())
}

// ---------------------------------------------------------------- while it loads

/// Placeholders of the shape that comes.
fn loading(look: &Look, filter: SearchFilter, window: f32) -> Vec<El> {
    let block = |w: f32, h: f32, radius: f32| el().size(w, h).radius(radius).fill(look.soft(0.08));
    let artists = filter == SearchFilter::Artists;
    let line = || {
        let art = if artists { 22.0 } else { ui::SMALL_ART };
        row()
            .h(ROW)
            .px(10.0)
            .gap(14.0)
            .items_center()
            .child(block(44.0, 44.0, art))
            .child(
                col()
                    .gap(6.0)
                    .child(block(180.0, 14.0, 7.0))
                    .child(block(110.0, 14.0, 7.0)),
            )
    };
    if filter != SearchFilter::Top {
        let lines = col().mt(22.0).children((0..8).map(|_| line()));
        return vec![inside(lines).key("search-loading").a11y_hidden()];
    }
    let best = col()
        .child(block(110.0, 110.0, 55.0).mb(14.0))
        .child(block(200.0, 26.0, 7.0).mt(4.0).mb(9.0))
        .child(block(140.0, 14.0, 7.0));
    let songs = col()
        .child(heading("Songs").mb(12.0))
        .children((0..BESIDE).map(|_| line()));
    let cards = (0..fit(window)).map(|_| block(CARD, CARD, ui::ART));
    vec![
        inside(row())
            .key("search-loading")
            .a11y_hidden()
            .mt(44.0)
            .gap(CARD_GAP)
            .items_start()
            .child(top_column(look, best))
            .child(songs),
        inside(col())
            .key("search-loading-cards")
            .a11y_hidden()
            .child(heading("Albums").mt(26.0).mb(12.0))
            .child(row().gap(CARD_GAP).children(cards)),
    ]
}
