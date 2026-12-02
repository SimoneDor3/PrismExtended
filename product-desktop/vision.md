# Prism Desktop: vision

## Problem

Prism exists only on Android phones and TVs. At the computer, the owner has nothing like it: YouTube
Music in a browser, without Prism's lyrics, Canvas, Sing or the library that lives on the phone.
Prism Desktop is first a personal tool for the owner, and a way to learn Rust by building a real
desktop app. If it works out, it is shared with other Prism users.

## People

- **First:** the owner, on a Windows computer, as a daily listener and as the developer learning Rust.
- **Later, if shared:** Prism Android users who also listen at a computer, on Windows first, then
  Linux and macOS.
- **Not for, for now:** desktop listeners who don't use Prism on a phone (a later idea, F-001), and
  people who want a full YouTube client (videos, comments, uploads).

## Promise

Prism on your computer, continuing where the phone left off: your YouTube Music library, played the
Prism way, with lyrics that light up word by word. Library, history, downloads, Replay and settings
move between the phone and the computer, beyond what the YouTube Music account syncs on its own.

## Experience

The same experience and style as Prism on Android, exactly: the same screens, colors taken from the
album art, word-by-word lyrics, Canvas behind the player. Someone who knows Prism on the phone knows
Prism Desktop.

## Non-goals

- Phone- and TV-only parts of Prism: the lock screen player, Android Auto, sharing Prism with a TV.
- A store release: no Microsoft Store or winget at first; a download from GitHub Releases, like the
  Android APK.
- A full YouTube client: no browsing videos, comments or uploads.
- Not in the first version, but wanted later: Sing (F-002).

## Constraints

- Rust; the UI framework is still to be confirmed (Q-001, "Rune").
- Windows first, then Linux and macOS.
- Released on GitHub Releases, under GPL-3.0-or-later like Prism, as an unofficial app not affiliated
  with Google or YouTube.
- Built by one person, learning Rust along the way.
- No deadline and no budget: a side project, done when it's done. Only free tools and services, so
  sync (Q-002) cannot rely on a paid server.

## Success

- **Main measure:** Prism Desktop replaces YouTube Music in the browser on the owner's PC. The owner
  listens with it every day, and moving between phone and computer loses nothing.
- **Ready to share:** stable enough that the owner puts a release on GitHub for other Prism users.
