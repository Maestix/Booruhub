//! e621's blacklist rules: each line is a set of terms that must all hold;
//! "-tag" must be absent, "rating:x" matches the rating, "*" is a wildcard.

use std::collections::HashSet;

use crate::model::Post;

enum Term {
    Tag(String),
    Wild(Vec<String>),
    Rating(char),
    /// `score:<-5`, `id:>100`, `width:1000..2000`.
    Num(Field, Cmp),
    /// `type:webm`: the file's extension.
    Ext(String),
}

#[derive(Clone, Copy)]
enum Field {
    Score,
    Id,
    Width,
    Height,
}

enum Cmp {
    Lt(i64),
    Le(i64),
    Gt(i64),
    Ge(i64),
    Eq(i64),
    Range(i64, i64),
}

impl Cmp {
    fn parse(v: &str) -> Option<Self> {
        let n = |t: &str| t.trim().parse::<i64>().ok();
        Some(if let Some(r) = v.strip_prefix("<=") {
            Cmp::Le(n(r)?)
        } else if let Some(r) = v.strip_prefix(">=") {
            Cmp::Ge(n(r)?)
        } else if let Some(r) = v.strip_prefix('<') {
            Cmp::Lt(n(r)?)
        } else if let Some(r) = v.strip_prefix('>') {
            Cmp::Gt(n(r)?)
        } else if let Some((a, b)) = v.split_once("..") {
            Cmp::Range(n(a)?, n(b)?)
        } else {
            Cmp::Eq(n(v)?)
        })
    }

    fn holds(&self, x: i64) -> bool {
        match *self {
            Cmp::Lt(v) => x < v,
            Cmp::Le(v) => x <= v,
            Cmp::Gt(v) => x > v,
            Cmp::Ge(v) => x >= v,
            Cmp::Eq(v) => x == v,
            Cmp::Range(a, b) => a <= x && x <= b,
        }
    }
}

impl Term {
    fn parse(t: &str) -> Self {
        let t = t.to_lowercase();
        if let Some(r) = t.strip_prefix("rating:") {
            return Term::Rating(r.chars().next().unwrap_or('s'));
        }
        if let Some(e) = t.strip_prefix("type:") {
            return Term::Ext(e.to_owned());
        }
        for (name, field) in [("score:", Field::Score), ("id:", Field::Id), ("width:", Field::Width), ("height:", Field::Height)] {
            if let Some(v) = t.strip_prefix(name)
                && let Some(c) = Cmp::parse(v)
            {
                return Term::Num(field, c);
            }
        }
        if t.contains('*') { Term::Wild(t.split('*').map(str::to_owned).collect()) } else { Term::Tag(t) }
    }

    fn hits(&self, p: &Post, tags: &HashSet<&str>, rating: char) -> bool {
        match self {
            Term::Tag(t) => tags.contains(t.as_str()),
            Term::Rating(r) => *r == rating,
            Term::Wild(parts) => tags.iter().any(|t| wild(parts, t)),
            Term::Ext(e) => p.ext.eq_ignore_ascii_case(e),
            Term::Num(f, c) => c.holds(match f {
                Field::Score => p.score,
                Field::Id => i64::try_from(p.id).unwrap_or(i64::MAX),
                Field::Width => i64::from(p.w),
                Field::Height => i64::from(p.h),
            }),
        }
    }
}

/// One line: every plain term must hold ("-x" must not), and when the line
/// has "~" terms, at least one of them must hold too — as on e621.
struct Rule {
    all: Vec<(bool, Term)>,
    any: Vec<Term>,
}

/// Rules parsed once, when the list changes, and matched against every post
/// the core hands out.
#[derive(Default)]
pub struct Rules(Vec<Rule>);

impl Rules {
    pub fn parse<S: AsRef<str>>(lines: &[S]) -> Self {
        Self(
            lines
                .iter()
                .map(|l| {
                    let mut rule = Rule { all: Vec::new(), any: Vec::new() };
                    for t in l.as_ref().split_whitespace() {
                        if let Some(o) = t.strip_prefix('~').filter(|o| !o.is_empty()) {
                            rule.any.push(Term::parse(o));
                        } else if let Some(n) = t.strip_prefix('-').filter(|n| !n.is_empty()) {
                            rule.all.push((true, Term::parse(n)));
                        } else {
                            rule.all.push((false, Term::parse(t)));
                        }
                    }
                    rule
                })
                .filter(|r| !r.all.is_empty() || !r.any.is_empty())
                .collect(),
        )
    }

    pub fn is_empty(&self) -> bool {
        self.0.is_empty()
    }

    pub fn blocks(&self, p: &Post) -> bool {
        if self.0.is_empty() {
            return false;
        }
        let tags: HashSet<&str> = p.all_tags().collect();
        let rating = p.rating.chars().next().unwrap_or('s');
        self.0.iter().any(|rule| {
            rule.all.iter().all(|(neg, term)| term.hits(p, &tags, rating) != *neg)
                && (rule.any.is_empty() || rule.any.iter().any(|term| term.hits(p, &tags, rating)))
        })
    }
}

/// `parts` are a mask split at its "*": the first must start the tag, the
/// last must end it, and the rest must appear in order between.
fn wild(parts: &[String], tag: &str) -> bool {
    let (Some(first), Some(last)) = (parts.first(), parts.last()) else { return false };
    if !tag.starts_with(first.as_str()) || tag.len() < first.len() + last.len() || !tag.ends_with(last.as_str()) {
        return false;
    }
    let mut rest = &tag[first.len()..tag.len() - last.len()];
    for mid in &parts[1..parts.len() - 1] {
        match rest.find(mid.as_str()) {
            Some(i) => rest = &rest[i + mid.len()..],
            None => return false,
        }
    }
    true
}

#[cfg(test)]
mod tests {
    use super::*;

    fn post(rating: &str, tags: &[&str]) -> Post {
        serde_json::from_value(serde_json::json!({
            "id": 1, "rating": rating, "tags": { "general": tags }
        }))
        .unwrap()
    }

    #[test]
    fn rules_match_as_on_the_site() {
        let r = Rules::parse(&["gore", "fox -solo", "blood*", "rating:e feral", "*_tail"]);
        assert!(r.blocks(&post("s", &["gore"])));
        assert!(r.blocks(&post("s", &["fox", "duo"])));
        assert!(!r.blocks(&post("s", &["fox", "solo"])));
        assert!(r.blocks(&post("s", &["bloody"])));
        assert!(r.blocks(&post("e", &["feral"])));
        assert!(!r.blocks(&post("s", &["feral"])));
        assert!(r.blocks(&post("s", &["fox_tail", "solo"])));
        assert!(!r.blocks(&post("s", &["cat"])));
    }

    #[test]
    fn any_of_and_metatags() {
        let r = Rules::parse(&["~gore ~blood", "fox ~solo ~duo", "score:<-5", "type:webm feral"]);
        assert!(r.blocks(&post("s", &["blood"])));
        assert!(!r.blocks(&post("s", &["cat"])));
        assert!(r.blocks(&post("s", &["fox", "duo"])));
        assert!(!r.blocks(&post("s", &["fox", "group"])));
        let low: Post = serde_json::from_value(serde_json::json!({ "id": 2, "score": -9, "tags": {} })).unwrap();
        assert!(r.blocks(&low));
        let vid: Post = serde_json::from_value(serde_json::json!({ "id": 3, "ext": "webm", "tags": { "general": ["feral"] } })).unwrap();
        assert!(r.blocks(&vid));
    }
}
