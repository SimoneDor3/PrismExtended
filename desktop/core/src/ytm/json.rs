//! Port of Android's `Json.kt`: walking YouTube's nested renderer JSON without hard-coding every layout. Nothing here
//! panics; a wrong shape gives `None` or nothing.

use serde_json::{Map, Value};

/// The value under `keys`, one object key at a time. No keys is `v` itself; a key never indexes an array.
pub fn at<'a>(v: Option<&'a Value>, keys: &[&str]) -> Option<&'a Value> {
    let mut cur = v?;
    for k in keys {
        cur = cur.as_object()?.get(*k)?;
    }
    Some(cur)
}

/// As Kotlin's `str`: strings, numbers and bools give their text; JSON null, objects, arrays and missing give `None`.
pub fn str_at(v: Option<&Value>, keys: &[&str]) -> Option<String> {
    match at(v, keys)? {
        Value::Null => None,
        x => primitive_text(x),
    }
}

/// A JSON primitive's content as Kotlin's `JsonPrimitive.content` gives it (null is "null").
fn primitive_text(v: &Value) -> Option<String> {
    match v {
        Value::String(s) => Some(s.clone()),
        Value::Number(n) => Some(n.to_string()),
        Value::Bool(b) => Some(b.to_string()),
        Value::Null => Some("null".to_owned()),
        _ => None,
    }
}

pub fn obj<'a>(v: Option<&'a Value>, keys: &[&str]) -> Option<&'a Map<String, Value>> {
    at(v, keys)?.as_object()
}

pub fn arr<'a>(v: Option<&'a Value>, keys: &[&str]) -> Option<&'a Vec<Value>> {
    at(v, keys)?.as_array()
}

/// The text of a `{ simpleText }` or `{ runs: [...] }` node. `None` if `v` is not an object or has neither.
pub fn text(v: Option<&Value>) -> Option<String> {
    let o = v?.as_object()?;
    if let Some(simple) = o.get("simpleText") {
        return primitive_text(simple);
    }
    let runs = o.get("runs")?.as_array()?;
    Some(
        runs.iter()
            .map(|r| str_at(Some(r), &["text"]).unwrap_or_default())
            .collect(),
    )
}

/// The object entries of `v.runs`.
pub fn runs(v: Option<&Value>) -> Vec<&Map<String, Value>> {
    arr(v, &["runs"])
        .map(|a| a.iter().filter_map(Value::as_object).collect())
        .unwrap_or_default()
}

/// The last `url` of the first `thumbnails` array found under `v`.
pub fn best_thumbnail(v: Option<&Value>) -> Option<String> {
    let list = find_first(v?, "thumbnails")?.as_array()?;
    str_at(list.last(), &["url"])
}

/// Depth-first: the value under `key` on an object comes before anything deeper in it.
pub fn find_first<'a>(v: &'a Value, key: &str) -> Option<&'a Value> {
    match v {
        Value::Object(o) => o
            .get(key)
            .or_else(|| o.values().find_map(|x| find_first(x, key))),
        Value::Array(a) => a.iter().find_map(|x| find_first(x, key)),
        _ => None,
    }
}

/// Every object stored under `key`, depth-first in document order. A match is not searched inside.
pub fn find_all<'a>(v: &'a Value, key: &str) -> Vec<&'a Map<String, Value>> {
    let mut out = Vec::new();
    collect(v, key, &mut out);
    out
}

fn collect<'a>(v: &'a Value, key: &str, out: &mut Vec<&'a Map<String, Value>>) {
    match v {
        Value::Object(o) => {
            for (k, x) in o {
                match x {
                    Value::Object(m) if k == key => out.push(m),
                    _ => collect(x, key, out),
                }
            }
        }
        Value::Array(a) => a.iter().for_each(|x| collect(x, key, out)),
        _ => {}
    }
}
