//! Home (design/home.md, mockups home-*.png). Its Podcasts and Customize buttons come with their pages, and what Prism
//! makes itself (Made for you) with the mixes.

use crate::covers::SMALL;
use crate::home::{AGAIN, CONTINUE, LIKED, PAGE, SIGN_IN, going_on, shows_liked, tiles, words};
use crate::library::HEADING;
use crate::screens::first_sync::avatar_circle;
use crate::screens::pages::{block, foot, shelf, title};
use crate::screens::player::{button, rgb, spectrum, style};
use crate::screens::search::{CARD, EDGE, Look, aside, cards_row, inside, try_again};
use crate::shell::{self, Dest, glyph};
use crate::theme::{Scheme, ToRune, ui};
use crate::{State, text as names};
use prism_core::my_library::Yours;
use prism_core::pages::Place;
use prism_core::ytm::model::Shelf;
use rune::{El, ScrollSpec, col, el, icon, row, text};
use std::f32::consts::FRAC_PI_4;

glyph!(CHEVRON, "ChevronRight");
glyph!(HEART, "Heart", crate::shell::solid_icon);

/// The widest "Continue …" gets.
const PILL: f32 = 460.0;
const TILE: f32 = 64.0;
const TILE_GAP: f32 = 12.0;
/// The narrowest a tile gets before there is one fewer in a row, and the most in one.
const TILE_LEAST: f32 = 230.0;
const TILES_ACROSS: usize = 3;
/// Placeholders in a row while YouTube Music's shelves are on their way.
const BLANKS: usize = 7;

pub fn view(s: &State, scheme: &Scheme, window: f32) -> El {
    let look = Look(scheme);
    let home = &s.pages.now.home;
    let trouble = s.home_trouble();
    let coming = home.is_empty() && trouble.is_none();
    let picks = home.picks.iter().map(|p| section(s, &look, "picks", p));
    let shelves = home.shelves.iter();
    let shelves = shelves.map(|p| section(s, &look, &format!("home-{}", p.title), p));
    let scrolled = s.home_scrolled.clone();
    let content = col()
        .key(PAGE)
        .scroll(ScrollSpec::default())
        .on_scroll_offset(move |at| scrolled.set(at.offset[1]))
        .grow(1.0)
        .min_w(0.0)
        .h_full()
        .pt(36.0)
        .child(header(s, &look))
        .children(shortcuts(s, &look, window))
        .children(trouble.map(|why| {
            let again = try_again(&look, AGAIN)
                .mt(0.0)
                .on_press_tx(State::home_again);
            let panel = inside(look.panel(row()))
                .key("home-trouble")
                .mt(30.0)
                .px(20.0)
                .py(16.0)
                .gap(14.0)
                .radius(ui::ART)
                .items_center();
            let said = text(words(why)).font(style(15.0, 400.0, 20.0)).wrap();
            panel.child(said.grow(1.0).min_w(0.0)).child(again)
        }))
        .children(picks)
        .children(shelves)
        .children((0..2).filter(|_| coming).map(|i| blank(&look, i)))
        .child(foot(s));
    row()
        .w_full()
        .grow(1.0)
        .min_h(0.0)
        .child(shell::rail(scheme, Dest::Home))
        .child(content)
}

/// The date, the greeting and the name, what to go on with, and who is signed in.
fn header(s: &State, look: &Look) -> El {
    let yours = &s.pages.now.yours;
    let now = s.last.moment;
    let own = names::plain(yours.text("greeting_text").unwrap_or_default(), 60);
    let greeting = if own.is_empty() {
        now.greeting().into()
    } else {
        own
    };
    let account = s.last.account.as_ref();
    let name = account.map_or(String::new(), |a| names::person_name(&a.name));
    let named = !name.is_empty() && yours.flag("greeting_show_name", true);
    let left = col()
        .grow(1.0)
        .min_w(0.0)
        .items_start()
        .child(
            text(now.date().to_uppercase())
                .label(now.date())
                .font(title(12.0, 500.0, 14.0, 1.2))
                .color(look.quiet()),
        )
        .child(
            text(greeting)
                .key(HEADING)
                .role("heading")
                .level(1)
                .font(title(48.0, 200.0, 54.0, -0.96))
                .mt(6.0)
                .truncate(),
        )
        .children(named.then(|| {
            text(name.clone())
                .font(style(18.0, 400.0, 23.0))
                .color(look.quiet())
                .mt(2.0)
                .truncate()
        }))
        .children(go_on(look, yours));
    let who = match account {
        Some(a) => {
            let label = match name.is_empty() {
                true => "Your account".into(),
                false => format!("Your account: {name}"),
            };
            let initial = names::initial(&a.name, &a.email);
            avatar_circle("home-account", label, s.last.avatar.as_ref(), initial)
        }
        None => button(SIGN_IN, "Sign in with your phone")
            .h(48.0)
            .px(26.0)
            .radius(ui::PILL)
            .fill(rgb(0xffffff))
            .hover_fill(rgb(0xe6e6e6))
            .child(
                text("Sign in")
                    .font(style(16.0, 500.0, 20.0))
                    .color(rgb(0x000000)),
            )
            .on_press_tx(State::sign_in_here),
    };
    inside(row())
        .key("home-header")
        .gap(20.0)
        .items_start()
        .child(left)
        .child(who.mt(30.0))
}

/// "Continue Blinding Lights": the album of the song heard last.
fn go_on(look: &Look, yours: &Yours) -> Option<El> {
    let (id, name) = going_on(yours)?;
    let place = Place::Album(id.into());
    let label = format!("Continue {name}");
    let pill = look
        .panel(button(CONTINUE, label.clone()))
        .max_w(PILL)
        .h(37.0)
        .mt(14.0)
        .px(18.0)
        .radius(ui::PILL)
        .hover_fill(look.0.surface_container_highest.to_rune())
        .child(
            row()
                .items_center()
                .gap(10.0)
                .child(spectrum(el().size(26.0, 3.0).radius(1.5)))
                .child(
                    text(label)
                        .font(style(15.0, 400.0, 19.0))
                        .max_w(PILL - 100.0)
                        .truncate(),
                )
                .child(icon(&CHEVRON, 14.0).opacity(0.7)),
        )
        .on_press_tx(move |s: &mut State, tx| {
            s.open_page(place.clone(), Some(CONTINUE.into()), tx);
        });
    Some(pill)
}

/// Liked songs, and what was played last.
fn shortcuts(s: &State, look: &Look, window: f32) -> Option<El> {
    let yours = &s.pages.now.yours;
    let width = window - shell::RAIL - 2.0 * EDGE;
    let fit = ((width + TILE_GAP) / (TILE_LEAST + TILE_GAP)).floor() as usize;
    let across = fit.clamp(1, TILES_ACROSS);
    let side = (width - (across - 1) as f32 * TILE_GAP) / across as f32;
    let tile = |key: String, name: &str, art: El| {
        look.panel(button(key, name))
            .size(side, TILE)
            .radius(ui::ART)
            .hover_fill(look.0.surface_container_highest.to_rune())
            .child(
                row()
                    .size(side, TILE)
                    .items_center()
                    .gap(14.0)
                    .pr(14.0)
                    .child(
                        art.size(TILE, TILE)
                            .corners([ui::ART, 0.0, 0.0, ui::ART])
                            .a11y_hidden(),
                    )
                    .child(
                        text(name.to_owned())
                            .font(style(15.0, 500.0, 20.0))
                            .grow(1.0)
                            .min_w(0.0)
                            .truncate(),
                    ),
            )
    };
    let liked = shows_liked(yours).then(|| {
        let ends = [(0.0, rgb(0xff5d8f)), (1.0, rgb(0xffb627))];
        let heart = icon(&HEART, 24.0).color(rgb(0xffffff));
        let art = el().linear_gradient(3.0 * FRAC_PI_4, ends).center();
        tile(LIKED.into(), "Liked songs", art.child(heart)).on_press_tx(State::open_liked)
    });
    let recent = tiles(yours).into_iter().map(|song| {
        let name = song.album.as_ref().map(|a| &a.title);
        let name = name.filter(|t| !t.trim().is_empty()).unwrap_or(&song.title);
        let art = song.thumbnail.as_ref().and_then(|url| s.art(url, SMALL));
        let base = el().fill(look.soft(0.08));
        let art = art.map_or(base, |p| el().pixels(&p));
        let key = format!("recent-{}", song.id);
        let (song, from) = (song.clone(), key.clone());
        tile(key, name, art).on_press_tx(move |s: &mut State, tx| {
            s.open_recent(&song, from.clone(), tx);
        })
    });
    let all: Vec<El> = liked.into_iter().chain(recent).collect();
    let tiles = inside(row())
        .key("home-tiles")
        .role("group")
        .label("Shortcuts")
        .mt(26.0)
        .gap(TILE_GAP)
        .flex_wrap();
    (!all.is_empty()).then(|| tiles.children(all))
}

/// One of YouTube Music's rows, with the line over its title, and the way to all of it where there is more.
fn section(s: &State, look: &Look, name: &str, shown: &Shelf) -> El {
    let line = shown.strapline.as_deref().filter(|l| !l.trim().is_empty());
    let all = shown.more_browse_id.clone().map(|id| {
        let place = Place::Shelf {
            id,
            params: shown.more_params.clone(),
            title: shown.title.clone(),
        };
        let key = format!("{name}-all");
        let said = format!("See all of {}", shown.title);
        let from = key.clone();
        aside(look, key, "See all", said).on_press_tx(move |s: &mut State, tx| {
            s.open_page(place.clone(), Some(from.clone()), tx);
        })
    });
    let titles = col()
        .grow(1.0)
        .min_w(0.0)
        .children(line.map(|l| {
            text(l.to_owned())
                .font(style(13.0, 400.0, 16.0))
                .color(look.quiet())
                .truncate()
        }))
        .child(
            text(shown.title.clone())
                .role("heading")
                .level(2)
                .font(title(26.0, 300.0, 32.0, -0.26))
                .truncate(),
        );
    let head = inside(row()).mb(12.0).gap(10.0).items_end();
    let head = head.child(titles).children(all);
    let cards = shelf(s, look, name, &shown.title, &shown.items, EDGE);
    col()
        .key(format!("{name}-section"))
        .w_full()
        .mt(30.0)
        .child(head)
        .child(cards)
}

fn blank(look: &Look, i: usize) -> El {
    let cards = (0..BLANKS).map(|_| block(look, CARD, CARD, ui::ART));
    let label = if i == 0 { "Loading" } else { "" };
    col()
        .key(format!("home-blank-{i}"))
        .w_full()
        .mt(30.0)
        .child(inside(block(look, 190.0, 26.0, 8.0)).mb(15.0))
        .child(cards_row(format!("home-blank-row-{i}"), label, EDGE).children(cards))
}
