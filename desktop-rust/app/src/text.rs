//! Text that comes from another device or account (hello names, the account's name, the PC's name), made plain for
//! the screen. The result goes into Rune `text()` only, never into anything that reads markup or links.

use prism_core::link::peer::reason;

/// Bidi controls and invisible characters: removed.
fn invisible(c: char) -> bool {
    matches!(c,
        '\u{061C}'
        | '\u{200B}'..='\u{200F}'
        | '\u{202A}'..='\u{202E}'
        | '\u{2060}'..='\u{2064}'
        | '\u{2066}'..='\u{2069}'
        | '\u{FEFF}'
        | '\u{FFF9}'..='\u{FFFB}')
}

/// Control characters become spaces, bidi and invisible characters go, runs of whitespace become one space, the
/// ends are trimmed; over [max_chars] it is cut to `max_chars - 1` and `…` is added.
pub fn plain(s: &str, max_chars: usize) -> String {
    let mut out = String::with_capacity(s.len());
    for c in s.chars().filter(|c| !invisible(*c)) {
        let c = if c.is_control() { ' ' } else { c };
        if c.is_whitespace() {
            if !out.is_empty() && !out.ends_with(' ') {
                out.push(' ');
            }
        } else {
            out.push(c);
        }
    }
    let out = out.trim_end();
    if out.chars().count() > max_chars {
        let mut cut: String = out.chars().take(max_chars.saturating_sub(1)).collect();
        cut.push('…');
        cut
    } else {
        out.to_string()
    }
}

/// A phone's name as the screen shows it.
pub fn phone_name(raw: &str) -> String {
    let name = plain(raw, 60);
    if name.is_empty() {
        reason::ANOTHER_DEVICE.into()
    } else {
        name
    }
}

/// A person's name as the screen shows it.
pub fn person_name(raw: &str) -> String {
    plain(raw, 80)
}

/// The avatar's letter (`AccountScreens.kt:92-95`): the name's first, else the email's, upper-cased.
pub fn initial(name: &str, email: &str) -> Option<char> {
    [name, email]
        .iter()
        .find_map(|s| plain(s, 80).chars().next())
        .and_then(|c| c.to_uppercase().next())
}

/// Six digits as `185 557`; anything else unchanged.
pub fn format_code(code: &str) -> String {
    if code.len() == 6 && code.bytes().all(|b| b.is_ascii_digit()) {
        format!("{} {}", &code[..3], &code[3..])
    } else {
        code.to_string()
    }
}
