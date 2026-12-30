//! Port of `splitCredit` (`CollectionAbout.kt`): a description, and the credit YouTube puts at its end.

use regex::Regex;
use std::sync::LazyLock;

/// A piece of the credit line: its words, and where they lead.
#[derive(Debug, Clone, PartialEq, serde::Serialize)]
pub struct CreditPart {
    pub text: String,
    pub url: Option<String>,
}

#[derive(Debug, Clone, PartialEq, serde::Serialize)]
pub struct About {
    pub body: String,
    pub credit: Option<Vec<CreditPart>>,
}

/// A link as YouTube writes it in a description: "(https://…)", or bare. A Wikipedia page's own name can hold brackets.
static LINK: LazyLock<Regex> = LazyLock::new(|| {
    Regex::new(
        r"(\((?P<a>https?://\S+?)\))(?:\s|$)|(（(?P<b>https?://[^\s）]+)）)|(?P<c>https?://[^\s（）]+)",
    )
    .expect("a valid pattern")
});
/// What makes a line the credit: a link to Wikipedia or to the licence.
static CREDIT_LINK: LazyLock<Regex> = LazyLock::new(|| {
    Regex::new(r"(?i)https?://\S*(wikipedia\.org|creativecommons\.org)").expect("a valid pattern")
});
static SENTENCE_END: LazyLock<Regex> =
    LazyLock::new(|| Regex::new(r#"[.!?。！？]["”»)]?\s+"#).expect("a valid pattern"));

/// Goes by the links, not the words, so that any language works.
pub fn split_credit(text: &str) -> About {
    let whole = || About {
        body: text.trim().into(),
        credit: None,
    };
    let Some(first) = CREDIT_LINK.find(text) else {
        return whole();
    };
    let line = text[..first.start()].rfind('\n').map_or(0, |i| i + 1);
    // On the body's own last line, the credit starts after its last sentence.
    let ends = SENTENCE_END.find_iter(&text[line..first.start()]);
    let start = line + ends.last().map_or(0, |m| m.end());
    let credit = text[start..].trim();
    // YouTube's credit is the last line. A link to Wikipedia in the middle of someone's own description isn't one.
    if credit.is_empty() || credit.contains('\n') {
        return whole();
    }
    let mut parts = Vec::new();
    let mut add = |text: &str, url: Option<&str>| {
        parts.push(CreditPart {
            text: text.into(),
            url: url.map(str::to_owned),
        });
    };
    let mut at = 0;
    for m in LINK.captures_iter(credit) {
        let Some(url) = ["a", "b", "c"].iter().find_map(|n| m.name(n)) else {
            continue;
        };
        // With its brackets, but not the space after them.
        let link = m.get(1).or(m.get(3)).unwrap_or(url);
        let words = &credit[at..link.start()];
        let name = words.find("Creative Commons").filter(|i| *i > 0);
        if let Some(name) = name {
            add(&words[..name], None);
            add(words[name..].trim(), Some(url.as_str()));
        } else {
            let lead = words.len() - words.trim_start().len();
            if lead > 0 {
                add(&words[..lead], None);
            }
            let host = url.as_str().split("://").nth(1).unwrap_or_default();
            let host = host.split('/').next().unwrap_or_default();
            let words = words.trim();
            add(
                if words.is_empty() { host } else { words },
                Some(url.as_str()),
            );
        }
        at = link.end();
    }
    if !credit[at..].trim().is_empty() {
        add(&credit[at..], None);
    }
    About {
        body: text[..start].trim().into(),
        credit: Some(parts),
    }
}
