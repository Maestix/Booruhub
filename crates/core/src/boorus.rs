//! Danbooru, Gelbooru and Rule34 next to e621: one set of calls for all four.
//!
//! The app speaks e621's tag language (`rating:s`, `order:hot`, `type:webm`,
//! `date:week`…); [`translate`] turns a query into each site's own. Their
//! answers become the same [`Post`] e621's do, with `site` saying where it is
//! from, ratings folded into e621's three (s, q, e) and tag categories into
//! e621's numbers.
//!
//! - Danbooru: open to all, two tags a search without Gold (ratings free);
//!   the login is a name and an API key, sent as HTTP basic auth.
//! - Gelbooru and Rule34: the old Gelbooru API, which by 2026 answers only
//!   with `user_id` and `api_key` in the query. No favourites through it.

use crate::sync::UnpoisonedRw;
use std::collections::{BTreeSet, HashMap};
use std::sync::{Arc, RwLock};
use std::time::Duration;

use reqwest::{Method, RequestBuilder, header};
use serde_json::{Map, Value};

use crate::e621::{Client, Error, Result, garbled, is_challenge};
use crate::model::{Comment, FLAT, Post, TagHint};

mod extras;

/// The agent for every site but e621: a browser's agent without that site's
/// Cloudflare cookie is what Cloudflare stops (Danbooru's CDN answers it 403).
/// How long the mixed feed waits for the other sites once one has answered.
const MIX_GRACE_SECS: u64 = 6;

/// "Popular" on the old Gelbooru API, which has no such sort: the best by
/// score among about the last week's posts, counted back from the newest id.
fn recent_window(site: Site) -> u64 {
    match site {
        // Measured in December 2026: Rule34 about 9 000 posts a day, Gelbooru about 7 000.
        Site::Rule34 => 70_000,
        _ => 50_000,
    }
}

/// How long a site's newest post id is taken as it is.
const NEWEST_FOR: Duration = Duration::from_secs(10 * 60);

/// How old an id kept from an earlier launch may be and still serve.
const NEWEST_KEPT_FOR: Duration = Duration::from_secs(6 * 60 * 60);

/// What Danbooru's tag-limit answer becomes; `posts` retries on it.
const DANBOORU_TAG_LIMIT: &str = "Danbooru без Gold ищет не больше двух тегов";

pub const APP_AGENT: &str = concat!("booruhub/", env!("CARGO_PKG_VERSION"), " (Android)");

/// The site page a booru's file servers expect to be linked from: without
/// it, Gelbooru's CDN redirects to its gallery page instead of the file.
pub fn referer_for(host: &str) -> Option<&'static str> {
    if host == "gelbooru.com" || host.ends_with(".gelbooru.com") {
        Some("https://gelbooru.com/")
    } else if host == "rule34.xxx" || host.ends_with(".rule34.xxx") {
        Some("https://rule34.xxx/")
    } else if host.ends_with("donmai.us") {
        Some("https://danbooru.donmai.us/")
    } else {
        None
    }
}

/// The site a file host belongs to, by name, for what an error says.
pub fn name_for_host(host: &str) -> &str {
    let on = |d: &str| host == d || host.ends_with(&format!(".{d}"));
    if on("e621.net") {
        "e621"
    } else if on("donmai.us") {
        "Danbooru"
    } else if on("gelbooru.com") {
        "Gelbooru"
    } else if on("rule34.xxx") {
        "Rule34"
    } else if on("konachan.net") {
        "Konachan"
    } else {
        host
    }
}

#[derive(Clone, Copy, Debug, PartialEq, Eq, Hash)]
pub enum Site {
    E621,
    Danbooru,
    Gelbooru,
    Rule34,
    Konachan,
}

impl Site {
    pub fn parse(code: &str) -> Option<Site> {
        Some(match code {
            "e621" => Site::E621,
            "danbooru" => Site::Danbooru,
            "gelbooru" => Site::Gelbooru,
            "rule34" => Site::Rule34,
            "konachan" => Site::Konachan,
            _ => return None,
        })
    }

    pub fn code(self) -> &'static str {
        match self {
            Site::E621 => "e621",
            Site::Danbooru => "danbooru",
            Site::Gelbooru => "gelbooru",
            Site::Rule34 => "rule34",
            Site::Konachan => "konachan",
        }
    }

    pub fn name(self) -> &'static str {
        match self {
            Site::E621 => "e621",
            Site::Danbooru => "Danbooru",
            Site::Gelbooru => "Gelbooru",
            Site::Rule34 => "Rule34",
            Site::Konachan => "Konachan",
        }
    }

    fn api(self) -> &'static str {
        match self {
            Site::E621 => crate::e621::BASE,
            Site::Danbooru => "https://danbooru.donmai.us",
            Site::Gelbooru => "https://gelbooru.com",
            Site::Rule34 => "https://api.rule34.xxx",
            Site::Konachan => "https://konachan.net",
        }
    }

    /// The domain its pages and file servers share.
    fn domain(self) -> &'static str {
        match self {
            Site::E621 => "e621.net",
            Site::Danbooru => "donmai.us",
            Site::Gelbooru => "gelbooru.com",
            Site::Rule34 => "rule34.xxx",
            Site::Konachan => "konachan.net",
        }
    }

    /// The old Gelbooru API: Gelbooru itself and Rule34.
    fn gel(self) -> bool {
        matches!(self, Site::Gelbooru | Site::Rule34)
    }
}

pub struct Boorus {
    pub e621: Arc<Client>,
    /// Danbooru: (name, API key). Gelbooru, Rule34: (user id, API key).
    logins: RwLock<HashMap<Site, (String, String)>>,
    /// The WebView's cookies for each site but e621: after a Cloudflare check
    /// there, its `cf_clearance` (tied to the WebView's agent) goes along.
    cookies: RwLock<HashMap<Site, String>>,
    /// A browser session rejected on a read that succeeded with API auth alone.
    rejected_danbooru_session: RwLock<Option<String>>,
    /// Each site's newest post id and when it was asked, for "popular" there.
    newest: std::sync::Mutex<HashMap<Site, (std::time::Instant, u64)>>,
    /// Where the newest ids are kept between launches, so the first "popular"
    /// page after a start needs no extra request.
    newest_file: Option<std::path::PathBuf>,
}

type Pair = (String, String);

impl Boorus {
    pub fn new(e621: Arc<Client>) -> Self {
        Self {
            e621,
            logins: RwLock::new(HashMap::new()),
            cookies: RwLock::new(HashMap::new()),
            rejected_danbooru_session: RwLock::new(None),
            newest: Default::default(),
            newest_file: None,
        }
    }

    /// Keeps the newest ids in `dir` across launches.
    pub fn keeping_in(mut self, dir: &std::path::Path) -> Self {
        self.newest_file = Some(dir.join("newest.json"));
        self
    }

    /// Opens a connection to each site's API ahead of the first request: the
    /// TLS handshake (slow over a VPN) is then paid while the app draws.
    pub async fn warm(&self, sites: &[Site]) {
        // Sent as an API call would be (agent, cookies, login): a bare request
        // is what Cloudflare takes for a bot.
        let all = sites.iter().map(|&s| match s {
            Site::E621 => self.e621.warm_request().send(),
            _ => self.request(s, Method::HEAD, &format!("{}/", s.api()), None).timeout(Duration::from_secs(10)).send(),
        });
        let _ = futures_util::future::join_all(all).await;
    }

    /// `{"danbooru": ["name", "key"], ...}` from the app; a site left out is signed out.
    pub fn set_logins(&self, v: &Value) {
        let mut map = HashMap::new();
        if let Some(o) = v.as_object() {
            for (code, pair) in o {
                let (Some(site), Some(a)) = (Site::parse(code), pair.as_array()) else { continue };
                if let (Some(u), Some(k)) = (a.first().and_then(Value::as_str), a.get(1).and_then(Value::as_str))
                    && !u.trim().is_empty()
                    && !k.trim().is_empty()
                {
                    map.insert(site, (u.trim().to_owned(), k.trim().to_owned()));
                }
            }
        }
        *self.logins.writer() = map;
    }

    /// `{"danbooru": "<cookies>", ...}` from the app's WebView.
    pub fn set_cookies(&self, v: &Value) {
        let mut map: HashMap<Site, String> = v
            .as_object()
            .map(|o| o.iter().filter_map(|(code, c)| Some((Site::parse(code)?, c.as_str()?.to_owned()))).filter(|(_, c)| !c.is_empty()).collect())
            .unwrap_or_default();
        // Danbooru rejects API authentication mixed with a browser login.
        // Keep only Cloudflare cookies, including for the CDN.
        if let Some(cookies) = map.get_mut(&Site::Danbooru) {
            *cookies = cookies
                .split(';')
                .map(str::trim)
                .filter(|c| c.starts_with("cf_clearance=") || c.starts_with("__cf") || c.starts_with("_cfuvid="))
                .collect::<Vec<_>>()
                .join("; ");
        }
        self.e621.set_file_cookies(map.iter().map(|(s, c)| (s.domain().to_owned(), c.clone())).collect());
        *self.cookies.writer() = map;
    }

    fn login(&self, site: Site) -> Option<Pair> {
        self.logins.reader().get(&site).cloned()
    }

    fn request(&self, site: Site, method: Method, url: &str, auth: Option<Pair>) -> RequestBuilder {
        // A Cloudflare pass is the cookie and the agent that won it, together;
        // without one, the app's own agent is what these sites let through.
        let pass = self
            .cookies
            .reader()
            .get(&site)
            .filter(|c| clearance(c).is_some_and(|token| site != Site::Danbooru || self.rejected_danbooru_session.reader().as_deref() != Some(token)))
            .cloned();
        let agent = if pass.is_some() { self.e621.agent() } else { APP_AGENT };
        let mut r =
            self.e621.http().request(method, url).timeout(Duration::from_secs(40)).header(header::USER_AGENT, agent).header(header::ACCEPT, "application/json");
        if let Some(c) = pass {
            r = r.header(header::COOKIE, c);
        }
        match (site, auth.or_else(|| self.login(site))) {
            (Site::Danbooru, Some((u, k))) => r = r.basic_auth(u, Some(k)),
            (s, Some((id, key))) if s.gel() => r = r.query(&[("user_id", id), ("api_key", key)]),
            _ => {}
        }
        r
    }

    fn get(&self, site: Site, path: &str, query: &[(&str, String)]) -> RequestBuilder {
        self.request(site, Method::GET, &format!("{}{path}", site.api()), None).query(query)
    }

    // A WebView cookie can outlive the app version (and its User-Agent).
    // Only retry reads that actually used the browser session. Keep API auth.
    fn without_web_session(site: Site, request: RequestBuilder) -> Option<(RequestBuilder, String)> {
        if site != Site::Danbooru {
            return None;
        }
        let (client, req) = request.build_split();
        let mut req = req.ok()?;
        if req.method() != Method::GET {
            return None;
        }
        let cookies = req.headers_mut().remove(header::COOKIE)?;
        let token = clearance(cookies.to_str().ok()?)?.to_owned();
        req.headers_mut().insert(header::USER_AGENT, header::HeaderValue::from_static(APP_AGENT));
        Some((RequestBuilder::from_parts(client, req), token))
    }

    async fn run(&self, site: Site, r: RequestBuilder) -> Result<String> {
        // Named after the site asked: `?` alone would blame e621 for Danbooru's silence.
        let net = |e: reqwest::Error| Error::net(site.name(), e);
        let again = r.try_clone();
        let mut resp = r.send().await.map_err(net)?;
        // Too many requests: asked once more after the pause the site names
        // (a few seconds at most), then said in plain words.
        if resp.status().as_u16() == 429
            && !is_challenge(&resp)
            && let Some(again) = again.as_ref().and_then(RequestBuilder::try_clone)
        {
            let wait = resp.headers().get("retry-after").and_then(|v| v.to_str().ok()).and_then(|v| v.trim().parse::<u64>().ok()).unwrap_or(2).clamp(1, 5);
            tokio::time::sleep(Duration::from_secs(wait)).await;
            resp = again.send().await.map_err(net)?;
            if resp.status().as_u16() == 429 && !is_challenge(&resp) {
                return Err(Error::Api(format!("{} просит реже: слишком много запросов — подождите минуту", site.name())));
            }
        }
        if is_challenge(&resp)
            && let Some((plain, token)) = again.and_then(|r| Self::without_web_session(site, r))
        {
            resp = plain.send().await.map_err(net)?;
            if resp.status().is_success() {
                *self.rejected_danbooru_session.writer() = Some(token);
            }
        }
        let status = resp.status();
        if is_challenge(&resp) {
            return Err(Error::Cloudflare(site.code()));
        }
        if site == Site::Danbooru && status.as_u16() == 403 {
            return Err(Error::Api("Danbooru запретил действие. Проверьте права API-ключа и ограничения аккаунта".into()));
        }
        let body = resp.text().await.map_err(net)?;
        // The Gelbooru API says so with a 200 and a JSON string.
        let refused = body.trim_start().starts_with("\"Missing authentication") || matches!(status.as_u16(), 401 | 403);
        if refused {
            return Err(Error::Api(if site.gel() && self.login(site).is_none() {
                format!("{} пускает в API только с ключом — добавьте его в настройках", site.name())
            } else {
                format!("{} не принял логин или API-ключ", site.name())
            }));
        }
        if !status.is_success() {
            let reason = serde_json::from_str::<Value>(&body)
                .ok()
                .and_then(|v| v.get("message").or(v.get("reason")).and_then(Value::as_str).map(str::to_owned))
                .filter(|r| !r.is_empty());
            return Err(Error::Api(match reason {
                Some(r) if r.contains("more than 2 tags") => DANBOORU_TAG_LIMIT.into(),
                Some(r) => format!("{} ответил {}: {r}", site.name(), status.as_u16()),
                None => format!("{} ответил {}", site.name(), status.as_u16()),
            }));
        }
        Ok(body)
    }

    // --- posts ------------------------------------------------------------------

    /// One page of a query. `exclude` are the blacklist's plain tags, added as
    /// minus-tags where the site has room for them (not on Danbooru).
    pub async fn posts(&self, site: Site, tags: &str, exclude: &[String], page: u32, limit: u32) -> Result<Vec<Post>> {
        let mut q = translate(site, tags, exclude, self.login(site).is_some());
        if site.gel() && wants_hot(tags) {
            // Without the newest id, "popular" is the best of all time.
            if let Some(newest) = self.newest_id(site).await {
                q = format!("{q} id:>{}", newest.saturating_sub(recent_window(site)));
            }
        }
        match site {
            Site::E621 => self.e621.posts(&q, page, limit).await,
            Site::Danbooru => {
                let ask = |q: String| {
                    let pg = if q.contains("random:") { "1".into() } else { page.to_string() };
                    self.run(site, self.get(site, "/posts.json", &[("page", pg), ("tags", q), ("limit", limit.min(200).to_string())]))
                };
                // A login lets the sort ride on two tags only with Gold, which the
                // key does not tell: on the tag-limit answer, ask again without it.
                let body = match ask(q).await {
                    Err(Error::Api(m)) if m.contains(DANBOORU_TAG_LIMIT) && self.login(site).is_some() => ask(translate(site, tags, exclude, false)).await?,
                    other => other?,
                };
                // Which of these are liked is asked apart (`danbooru_faved`), so
                // the page shows without waiting for a second request.
                Ok(listed(site, &body, "posts")?.iter().filter_map(danbooru_post).collect())
            }
            Site::Konachan => {
                let query =
                    [("page", page.to_string()), ("tags", q), ("limit", limit.min(100).to_string()), ("api_version", "2".into()), ("include_tags", "1".into())];
                let body = self.run(site, self.get(site, "/post.json", &query)).await?;
                konachan_posts(&body)
            }
            Site::Gelbooru | Site::Rule34 => {
                let query = [
                    ("page", "dapi".to_owned()),
                    ("s", "post".into()),
                    ("q", "index".into()),
                    ("json", "1".into()),
                    ("tags", q),
                    ("pid", page.saturating_sub(1).to_string()),
                    ("limit", limit.min(100).to_string()),
                ];
                let body = self.run(site, self.get(site, "/index.php", &query)).await?;
                // Gelbooru wraps the list in {"post": [...]}; Rule34 sends it bare,
                // or nothing at all when nothing matches.
                Ok(listed(site, &body, "post")?.iter().filter_map(|o| gel_post(site, o)).collect())
            }
        }
    }

    /// The site's newest post id, asked at most every few minutes.
    async fn newest_id(&self, site: Site) -> Option<u64> {
        if let Some(&(at, id)) = self.newest.lock().unwrap_or_else(std::sync::PoisonError::into_inner).get(&site)
            && at.elapsed() < NEWEST_FOR
        {
            return Some(id);
        }
        let query = [("page", "dapi".to_owned()), ("s", "post".into()), ("q", "index".into()), ("json", "1".into()), ("limit", "1".into())];
        // Kept from an earlier launch, and recent enough: a few hours shift a
        // week's window by little. Taken as fresh for the next few minutes.
        if let Some((age, id)) = self.newest_kept(site)
            && age < NEWEST_KEPT_FOR
        {
            self.newest.lock().unwrap_or_else(std::sync::PoisonError::into_inner).insert(site, (std::time::Instant::now(), id));
            return Some(id);
        }
        let body = self.run(site, self.get(site, "/index.php", &query)).await.ok()?;
        let id = listed(site, &body, "post").ok()?.first().and_then(|o| num(o, "id"))? as u64;
        self.newest.lock().unwrap_or_else(std::sync::PoisonError::into_inner).insert(site, (std::time::Instant::now(), id));
        self.keep_newest(site, id);
        Some(id)
    }

    /// The id kept on disk for `site` and how old it is.
    fn newest_kept(&self, site: Site) -> Option<(Duration, u64)> {
        let file = self.newest_file.as_ref()?;
        let all: Value = serde_json::from_slice(&std::fs::read(file).ok()?).ok()?;
        let entry = all.get(site.code())?.as_array()?;
        let (at, id) = (entry.first()?.as_u64()?, entry.get(1)?.as_u64()?);
        let now = std::time::SystemTime::now().duration_since(std::time::UNIX_EPOCH).ok()?.as_secs();
        Some((Duration::from_secs(now.saturating_sub(at)), id))
    }

    fn keep_newest(&self, site: Site, id: u64) {
        let Some(file) = self.newest_file.as_ref() else { return };
        let mut all: serde_json::Map<String, Value> = std::fs::read(file).ok().and_then(|b| serde_json::from_slice(&b).ok()).unwrap_or_default();
        let now = std::time::SystemTime::now().duration_since(std::time::UNIX_EPOCH).map_or(0, |d| d.as_secs());
        all.insert(site.code().to_owned(), serde_json::json!([now, id]));
        if let Ok(bytes) = serde_json::to_vec(&all) {
            let _ = std::fs::write(file, bytes);
        }
    }

    /// Danbooru's posts carry no "favourited by you": the signed-in account's
    /// favourites among them are asked for in one more call (two tags, so
    /// open without Gold). Without an answer the hearts stay as they were.
    pub async fn danbooru_faved(&self, ids: &[u64]) -> Result<Vec<u64>> {
        let Some((name, _)) = self.login(Site::Danbooru) else { return Ok(Vec::new()) };
        if ids.is_empty() {
            return Ok(Vec::new());
        }
        let ids = ids.iter().map(u64::to_string).collect::<Vec<_>>().join(",");
        let query = [("tags", format!("fav:{} id:{ids}", name.replace(' ', "_"))), ("limit", "200".into()), ("only", "id".into())];
        let body = self.run(Site::Danbooru, self.get(Site::Danbooru, "/posts.json", &query)).await?;
        Ok(listed(Site::Danbooru, &body, "posts")?.iter().filter_map(|o| num(o, "id")).map(|v| v as u64).collect())
    }

    /// Several sites' pages at once, taken in turn, each site at its own page.
    /// A site that fails, or is still silent a few seconds after another
    /// brought posts, is left out of this round; the second list says which
    /// sites answered and with how many posts, so the app moves only those on
    /// (and drops a site that ran dry). Only when all fail is it an error.
    pub async fn mix(&self, sites: &[(Site, u32)], tags: &str, exclude: &[String], limit: u32) -> Result<(Vec<Post>, Vec<(Site, usize)>)> {
        if sites.is_empty() {
            return Ok((Vec::new(), Vec::new()));
        }
        let each = (limit / sites.len() as u32).max(20);
        let mut pending: futures_util::stream::FuturesUnordered<_> =
            sites.iter().enumerate().map(|(i, &(s, page))| async move { (i, self.posts(s, tags, exclude, page, each).await) }).collect();
        let mut done = Vec::new();
        let mut deadline: Option<tokio::time::Instant> = None;
        loop {
            let next = match deadline {
                None => futures_util::StreamExt::next(&mut pending).await,
                Some(d) => match tokio::time::timeout_at(d, futures_util::StreamExt::next(&mut pending)).await {
                    Ok(x) => x,
                    Err(_) => break,
                },
            };
            let Some((i, r)) = next else { break };
            // The wait for the slow ones starts with the first posts: sites
            // that answered "nothing" do not make the rest wait less.
            if r.as_ref().is_ok_and(|l| !l.is_empty()) && deadline.is_none() {
                deadline = Some(tokio::time::Instant::now() + Duration::from_secs(MIX_GRACE_SECS));
            }
            done.push((i, r));
        }
        // In the sources' own order, whoever came first.
        done.sort_by_key(|(i, _)| *i);
        let mut lists = Vec::new();
        let mut answered = Vec::new();
        let mut first_err = None;
        for (i, r) in done {
            match r {
                Ok(l) => {
                    answered.push((sites[i].0, l.len()));
                    lists.push(l.into_iter());
                }
                Err(e) => {
                    first_err.get_or_insert(e);
                }
            }
        }
        if lists.is_empty()
            && let Some(e) = first_err
        {
            return Err(e);
        }
        let mut out = Vec::new();
        loop {
            let before = out.len();
            for l in &mut lists {
                out.extend(l.next());
            }
            if out.len() == before {
                break;
            }
        }
        Ok((out, answered))
    }

    // --- the rest -----------------------------------------------------------------

    pub async fn comments(&self, site: Site, post: u64) -> Result<Vec<Comment>> {
        let mut out: Vec<Comment> = match site {
            Site::E621 => return self.e621.comments(post).await,
            Site::Konachan => return Err(Error::Api("Комментарии доступны на сайте Konachan".into())),
            Site::Danbooru => {
                let query = [
                    ("group_by", "comment".to_owned()),
                    ("search[post_id]", post.to_string()),
                    ("limit", "1000".into()),
                    ("only", "id,body,score,created_at,creator_id,is_deleted,creator[name]".into()),
                ];
                let body = self.run(site, self.get(site, "/comments.json", &query)).await?;
                let list = serde_json::from_str::<Value>(&body).map(|v| crate::parse::array_in(v, "comments")).unwrap_or_default();
                list.iter()
                    .filter(|o| !o.get("is_deleted").and_then(Value::as_bool).unwrap_or(false))
                    .filter_map(|o| {
                        Some(Comment {
                            id: num(o, "id")? as u64,
                            author: o.pointer("/creator/name").and_then(Value::as_str).unwrap_or("?").to_owned(),
                            user: num(o, "creator_id").unwrap_or(0) as u64,
                            body: text(o, "body"),
                            score: num(o, "score").unwrap_or(0),
                            at: text(o, "created_at"),
                            avatar: None,
                        })
                    })
                    .collect()
            }
            // Gelbooru's comment API answers "Disabled due to abuse": its
            // comments are read off the post's own page.
            Site::Gelbooru => {
                let query = [("page", "post".to_owned()), ("s", "view".into()), ("id", post.to_string())];
                let html = self.run(site, self.get(site, "/index.php", &query)).await?;
                gel_comments_html(&html)
            }
            Site::Rule34 => {
                let query = [("page", "dapi".to_owned()), ("s", "comment".into()), ("q", "index".into()), ("post_id", post.to_string())];
                let body = self.run(site, self.get(site, "/index.php", &query)).await?;
                xml_items(&body, "comment")
                    .into_iter()
                    .filter_map(|a| {
                        Some(Comment {
                            id: a.get("id")?.parse().ok()?,
                            author: a.get("creator").cloned().unwrap_or_else(|| "?".into()),
                            user: a.get("creator_id").and_then(|v| v.parse().ok()).unwrap_or(0),
                            body: a.get("body").cloned().unwrap_or_default(),
                            score: 0,
                            at: iso(a.get("created_at").map(String::as_str).unwrap_or_default()),
                            avatar: None,
                        })
                    })
                    .collect()
            }
        };
        out.sort_by_key(|c| c.id);
        out.dedup_by_key(|c| c.id);
        Ok(out)
    }

    pub async fn autocomplete(&self, site: Site, prefix: &str) -> Result<Vec<TagHint>> {
        match site {
            Site::E621 => self.e621.autocomplete(prefix).await,
            Site::Konachan => {
                let query = [("name", format!("{prefix}*")), ("order", "count".into()), ("limit", "10".into())];
                let body = self.run(site, self.get(site, "/tag.json", &query)).await?;
                Ok(hints(&body, |o| {
                    Some(TagHint { name: text(o, "name"), count: num(o, "count").unwrap_or(0), category: danbooru_cat(num(o, "type").unwrap_or(0)) })
                }))
            }
            Site::Danbooru => {
                let query = [("search[query]", prefix.to_owned()), ("search[type]", "tag_query".into()), ("limit", "10".into())];
                let body = self.run(site, self.get(site, "/autocomplete.json", &query)).await?;
                Ok(hints(&body, |o| {
                    Some(TagHint { name: text(o, "value"), count: num(o, "post_count").unwrap_or(0), category: danbooru_cat(num(o, "category").unwrap_or(0)) })
                }))
            }
            Site::Gelbooru => {
                let query = [("page", "autocomplete2".to_owned()), ("term", prefix.into()), ("type", "tag_query".into()), ("limit", "10".into())];
                let body = self.run(site, self.get(site, "/index.php", &query)).await?;
                Ok(hints(&body, |o| {
                    Some(TagHint { name: text(o, "value"), count: num(o, "post_count").unwrap_or(0), category: named_cat(&text(o, "category")) })
                }))
            }
            Site::Rule34 => {
                // Rule34's hints live on a host of their own, open to all.
                let r = self.request(site, Method::GET, "https://ac.rule34.xxx/autocomplete.php", None).query(&[("q", prefix)]);
                let body = self.run(site, r).await?;
                Ok(hints(&body, |o| {
                    // "cat_ears (211728)"
                    let label = text(o, "label");
                    let count = label.rsplit_once('(').and_then(|(_, n)| n.trim_end_matches(')').trim().parse().ok()).unwrap_or(0);
                    Some(TagHint { name: text(o, "value"), count, category: named_cat(&text(o, "type")) })
                }))
            }
        }
    }

    /// Categories for tags, in e621's numbers.
    pub async fn categories(&self, site: Site, names: &[String]) -> Result<HashMap<String, i64>> {
        let mut out = HashMap::new();
        match site {
            Site::E621 => return self.e621.categories(names).await,
            Site::Konachan => {}
            Site::Danbooru => {
                for chunk in names.chunks(100) {
                    let query = [("search[name_comma]", chunk.join(",")), ("limit", "1000".into()), ("only", "name,category".into())];
                    let body = self.run(site, self.get(site, "/tags.json", &query)).await?;
                    for o in serde_json::from_str::<Value>(&body).map(|v| crate::parse::array_in(v, "tags")).unwrap_or_default() {
                        out.insert(text(&o, "name"), danbooru_cat(num(&o, "category").unwrap_or(0)));
                    }
                }
            }
            Site::Gelbooru | Site::Rule34 => {
                for chunk in names.chunks(100) {
                    let query = [
                        ("page", "dapi".to_owned()),
                        ("s", "tag".into()),
                        ("q", "index".into()),
                        ("json", "1".into()),
                        ("names", chunk.join(" ")),
                        ("limit", "100".into()),
                    ];
                    let body = self.run(site, self.get(site, "/index.php", &query)).await?;
                    match serde_json::from_str::<Value>(&body) {
                        Ok(v) => {
                            for o in crate::parse::array_in(v, "tag") {
                                out.insert(unescape(&text(&o, "name")), gel_cat(num(&o, "type").unwrap_or(0)));
                            }
                        }
                        // Rule34 may answer tags in XML whatever is asked.
                        Err(_) => {
                            for a in xml_items(&body, "tag") {
                                if let Some(name) = a.get("name") {
                                    out.insert(name.clone(), gel_cat(a.get("type").and_then(|t| t.parse().ok()).unwrap_or(0)));
                                }
                            }
                        }
                    }
                }
            }
        }
        Ok(out)
    }

    pub async fn favorite(&self, site: Site, id: u64, on: bool) -> Result<()> {
        match site {
            Site::E621 => self.e621.favorite(id, on).await,
            Site::Danbooru => {
                let r = self.danbooru_favorite_request(id, on)?;
                let body = self.run(site, r).await?;
                validate_favorite_reply(&body, id)
            }
            _ => Err(Error::Api(format!("{} не даёт ставить избранное через API — только на сайте", site.name()))),
        }
    }

    fn danbooru_favorite_request(&self, id: u64, on: bool) -> Result<RequestBuilder> {
        let site = Site::Danbooru;
        let auth = self.login(site).ok_or_else(|| Error::Api("Избранное Danbooru — после входа в настройках".into()))?;
        let base = site.api();
        Ok(if on {
            self.request(site, Method::POST, &format!("{base}/favorites.json"), Some(auth)).form(&[("post_id", id.to_string())])
        } else {
            self.request(site, Method::DELETE, &format!("{base}/favorites/{id}.json"), Some(auth))
        })
    }

    /// Fails unless the site accepts the pair.
    pub async fn check(&self, site: Site, user: &str, key: &str) -> Result<()> {
        let pair = Some((user.trim().to_owned(), key.trim().to_owned()));
        match site {
            Site::E621 => self.e621.check(user, key).await,
            Site::Konachan => Err(Error::Api("Для Konachan вход не нужен".into())),
            Site::Danbooru => {
                let body = self.run(site, self.request(site, Method::GET, &format!("{}/profile.json", site.api()), pair)).await?;
                // A wrong key answers 401; an anonymous profile has no id.
                match serde_json::from_str::<Value>(&body).ok().and_then(|v| num(&v, "id")) {
                    Some(1..) => Ok(()),
                    _ => Err(Error::Api("Danbooru не принял логин или API-ключ".into())),
                }
            }
            Site::Gelbooru | Site::Rule34 => {
                let query = [("page", "dapi"), ("s", "post"), ("q", "index"), ("json", "1"), ("limit", "1")];
                let r = self.request(site, Method::GET, &format!("{}/index.php", site.api()), pair).query(&query);
                // A key being checked is not saved yet: a refusal is about it,
                // not about a key missing.
                match self.run(site, r).await {
                    Err(Error::Api(m)) if m.contains("только с ключом") => {
                        Err(Error::Api(format!("{} не принял логин или API-ключ", site.name())))
                    }
                    other => other.map(drop),
                }
            }
        }
    }
}

// --- the query, in each site's words ---------------------------------------------

/// Tags Danbooru does not count against its limit of two.
fn free_on_danbooru(t: &str) -> bool {
    let t = t.trim_start_matches('-');
    ["rating:", "status:", "limit:"].iter().any(|p| t.starts_with(p))
}

/// e621's query as `site` understands it; e621 itself only gets the minus-tags.
///
/// `~a ~b` ("any of") is Gelbooru's `{a ~ b}` and Rule34's `( a ~ b )`;
/// e621 and Danbooru take it as it is.
pub(crate) fn translate(site: Site, tags: &str, exclude: &[String], logged_in: bool) -> String {
    let minus = exclude.iter().filter(|e| !e.is_empty()).map(|e| format!("-{e}"));
    let words = tags.split_whitespace();
    if site == Site::E621 {
        return words.map(str::to_owned).chain(minus).collect::<Vec<_>>().join(" ");
    }
    let mut out: Vec<String> = Vec::new();
    let mut order = None;
    let mut hot = false;
    let mut any: Vec<&str> = Vec::new();
    // File types gather into one tag each way, so Danbooru counts them once.
    let (mut want, mut skip) = (BTreeSet::new(), BTreeSet::new());
    for t in words {
        if site.gel()
            && let Some(b) = t.strip_prefix('~').filter(|b| !b.is_empty())
        {
            any.push(b);
            continue;
        }
        let (neg, body) = match t.strip_prefix('-') {
            Some(b) => (true, b),
            None => (false, t),
        };
        let lower = body.to_ascii_lowercase();
        let sign = if neg { "-" } else { "" };
        if let Some(r) = lower.strip_prefix("rating:") {
            out.extend(rating(site, neg, r).unwrap_or_else(|| vec![t.to_owned()]));
        } else if let Some(o) = lower.strip_prefix("order:") {
            if !neg {
                order = sort(site, o);
                hot = o == "hot";
            }
        } else if let Some(kind) = lower.strip_prefix("type:") {
            (if neg { &mut skip } else { &mut want }).insert(kind.to_owned());
        } else if let Some(when) = lower.strip_prefix("date:") {
            if site == Site::Konachan && !matches!(when, "day" | "week" | "month" | "year") {
                out.push(t.to_owned());
            } else if site == Site::Danbooru {
                let age = match when {
                    "day" => "1d",
                    "week" => "1w",
                    "month" => "1mo",
                    "year" => "1y",
                    _ => continue,
                };
                out.push(format!("{sign}age:<{age}"));
            }
        } else if lower.starts_with("ratio:") {
            if matches!(site, Site::Danbooru | Site::Konachan) {
                out.push(t.to_owned());
            }
        } else {
            out.push(t.to_owned());
        }
    }
    match any.as_slice() {
        [] => {}
        [one] => out.push((*one).to_owned()),
        many if site == Site::Gelbooru => out.push(format!("{{{}}}", many.join(" ~ "))),
        many => out.push(format!("( {} )", many.join(" ~ "))),
    }
    for (set, sign) in [(&want, ""), (&skip, "-")] {
        if set.is_empty() {
            continue;
        }
        if site == Site::Danbooru {
            // A video there is a webm, an mp4 or an ugoira (zip, played as webm).
            let mut kinds: BTreeSet<&str> = set.iter().map(String::as_str).collect();
            if kinds.contains("webm") || kinds.contains("mp4") {
                kinds.extend(["webm", "mp4", "zip"]);
            }
            out.push(format!("{sign}filetype:{}", kinds.into_iter().collect::<Vec<_>>().join(",")));
        } else if site == Site::Konachan {
            for kind in set {
                out.push(format!("{sign}filetype:{kind}"));
            }
        } else {
            let mut tags = BTreeSet::new();
            for kind in set {
                match kind.as_str() {
                    "webm" | "mp4" => tags.insert("video"),
                    "gif" => tags.insert(if site == Site::Gelbooru { "animated_gif" } else { "gif" }),
                    _ => false,
                };
            }
            out.extend(tags.into_iter().map(|t| format!("{sign}{t}")));
        }
    }
    if site != Site::Danbooru {
        out.extend(minus);
    }
    if let Some(o) = order {
        // Gelbooru sorts its whole site in 15 seconds or more; a bound on the
        // score narrows it to a second, and the top of the list stays the same.
        // A score typed into the query is the person's own bound: none is added.
        if site == Site::Gelbooru && !hot && !out.iter().any(|t| (!t.starts_with('-') && !t.contains(':')) || t.trim_start_matches('-').starts_with("score:")) {
            match o.as_str() {
                "sort:score" => out.push("score:>100".into()),
                "sort:random" => out.push("score:>5".into()),
                _ => {}
            }
        }
        // Without Gold, a sort on top of two tags is one tag too many: the tags win.
        let counted = out.iter().filter(|t| !free_on_danbooru(t)).count();
        if site != Site::Danbooru || logged_in || counted < 2 {
            out.push(o);
        }
    }
    out.join(" ")
}

/// The "popular" tab, unless the person typed an id bound of their own.
fn wants_hot(tags: &str) -> bool {
    let words: Vec<String> = tags.split_whitespace().map(str::to_ascii_lowercase).collect();
    words.iter().any(|t| t == "order:hot") && !words.iter().any(|t| t.trim_start_matches('-').starts_with("id:"))
}

/// e621's rating letters in `site`'s words; None leaves the tag as typed.
fn rating(site: Site, neg: bool, r: &str) -> Option<Vec<String>> {
    let letter = match r {
        "s" | "safe" => 's',
        "q" | "questionable" => 'q',
        "e" | "explicit" => 'e',
        _ => return None,
    };
    let sign = if neg { "-" } else { "" };
    Some(match (site, letter) {
        // e621's safe is Danbooru's general and sensitive.
        (Site::Danbooru, 's') => vec![format!("{sign}rating:g,s")],
        (Site::Danbooru, l) => vec![format!("{sign}rating:{l}")],
        // Gelbooru has no lists: safe is "neither of the other two".
        (Site::Gelbooru, 's') if !neg => vec!["-rating:questionable".into(), "-rating:explicit".into()],
        (Site::Gelbooru, 's') => vec!["-rating:general".into(), "-rating:sensitive".into()],
        (_, 's') => vec![format!("{sign}rating:safe")],
        (_, 'q') => vec![format!("{sign}rating:questionable")],
        _ => vec![format!("{sign}rating:explicit")],
    })
}

/// e621's sort tabs in `site`'s words.
fn sort(site: Site, o: &str) -> Option<String> {
    match site {
        Site::E621 => Some(format!("order:{o}")),
        Site::Danbooru => Some(match o {
            "hot" => "order:rank".into(),
            // order:random times out on Danbooru's database by 2026; random:N
            // draws N posts afresh on every ask (and has no second page).
            "random" => "random:200".into(),
            other => format!("order:{other}"),
        }),
        Site::Konachan => match o {
            "hot" => Some("order:score".into()),
            "comment_bumped" => None,
            other => Some(format!("order:{other}")),
        },
        Site::Gelbooru | Site::Rule34 => match o {
            "hot" | "score" => Some("sort:score".into()),
            "random" => Some("sort:random".into()),
            "comment_bumped" | "id" | "id_desc" => None,
            other => Some(format!("sort:{other}")),
        },
    }
}

// --- the answers -----------------------------------------------------------------

/// A string field, or "" when missing; the old API sends numbers as strings.
/// The list of `key` in a site's answer. Nothing at all is an empty list;
/// something that is not JSON is an error, not "nothing found", or the feed
/// would end at the first maintenance page.
fn listed(site: Site, body: &str, key: &str) -> Result<Vec<Value>> {
    if body.trim().is_empty() {
        return Ok(Vec::new());
    }
    let v = serde_json::from_str::<Value>(body).map_err(|_| garbled(site.name()))?;
    Ok(crate::parse::array_in(v, key))
}

fn clearance(cookies: &str) -> Option<&str> {
    cookies.split(';').find_map(|s| s.trim().strip_prefix("cf_clearance=").filter(|value| !value.is_empty()))
}

fn validate_favorite_reply(body: &str, id: u64) -> Result<()> {
    // DELETE may return no content. Never treat an HTML login page as success.
    if body.trim().is_empty() {
        return Ok(());
    }
    let reply = serde_json::from_str::<Value>(body).map_err(|_| garbled("Danbooru"))?;
    if reply["success"] == false || reply.get("error").is_some_and(|e| !e.is_null()) {
        return Err(Error::Api("Danbooru не сохранил изменение избранного".into()));
    }
    if num(&reply, "id") != Some(id as i64) && reply["success"] != true {
        return Err(garbled("Danbooru"));
    }
    Ok(())
}

fn text(o: &Value, key: &str) -> String {
    match o.get(key) {
        Some(Value::String(s)) => s.clone(),
        Some(Value::Number(n)) => n.to_string(),
        _ => String::new(),
    }
}

fn opt(o: &Value, key: &str) -> Option<String> {
    Some(text(o, key)).filter(|s| !s.trim().is_empty())
}

fn num(o: &Value, key: &str) -> Option<i64> {
    match o.get(key)? {
        Value::Number(n) => n.as_i64(),
        Value::String(s) => s.trim().parse().ok(),
        Value::Bool(b) => Some(*b as i64),
        _ => None,
    }
}

/// A yes/no the old API may send as a bool, "true" or 1.
/// A width, height, size or id: 0 when missing or nonsense (negative).
fn whole<T: TryFrom<i64> + Default>(o: &Value, key: &str) -> T {
    num(o, key).and_then(|v| T::try_from(v).ok()).unwrap_or_default()
}

fn truthy(o: &Value, key: &str) -> bool {
    match o.get(key) {
        Some(Value::Bool(b)) => *b,
        Some(Value::String(s)) => s == "true" || s == "1",
        Some(Value::Number(n)) => n.as_i64().unwrap_or(0) != 0,
        _ => false,
    }
}

/// e621's three ratings from any site's.
fn fold_rating(r: &str) -> String {
    match r {
        "q" | "questionable" => "q",
        "e" | "explicit" => "e",
        _ => "s",
    }
    .into()
}

fn ext_of(url: &str) -> String {
    let path = url.split(['?', '#']).next().unwrap_or("");
    path.rsplit_once('.').map(|(_, e)| e.to_ascii_lowercase()).filter(|e| e.len() <= 5).unwrap_or_default()
}

fn danbooru_post(o: &Value) -> Option<Post> {
    let id = num(o, "id")? as u64;
    let file = opt(o, "file_url");
    let large = opt(o, "large_file_url");
    let variants = o.pointer("/media_asset/variants").and_then(Value::as_array);
    let variant = |kind: &str| variants.and_then(|v| v.iter().find(|x| x.get("type").and_then(Value::as_str) == Some(kind))).and_then(|x| opt(x, "url"));
    let ext = text(o, "file_ext");
    let (video, ext) = match ext.as_str() {
        "mp4" | "webm" => (file.clone(), ext),
        // An ugoira's zip is frames; Danbooru's sample of it is a webm.
        "zip" => match large.clone().filter(|u| u.ends_with(".webm")) {
            Some(u) => (Some(u), "webm".into()),
            None => (None, ext),
        },
        _ => (None, ext),
    };
    // The file saved is the one the extension names: for an ugoira, the webm.
    let file = if ext == "webm" && video.is_some() && file.as_deref().is_some_and(|f| f.ends_with(".zip")) { video.clone() } else { file };
    // An animated GIF has no smaller "large" copy: Danbooru gives the original
    // there, which a grid of them would download and animate in full.
    let sample = if video.is_some() || ext == "gif" { variant("720x720") } else { large.or_else(|| variant("720x720")) };
    let mut tags = Map::new();
    for (cat, key) in [
        ("artist", "tag_string_artist"),
        ("copyright", "tag_string_copyright"),
        ("character", "tag_string_character"),
        ("general", "tag_string_general"),
        ("meta", "tag_string_meta"),
    ] {
        let list: Vec<Value> = text(o, key).split_whitespace().map(|t| Value::String(t.to_owned())).collect();
        if !list.is_empty() {
            tags.insert(cat.into(), Value::Array(list));
        }
    }
    Some(Post {
        id,
        site: Site::Danbooru.code().into(),
        preview: variant("360x360").or_else(|| opt(o, "preview_file_url")),
        sample,
        file,
        video,
        ext,
        w: whole(o, "image_width"),
        h: whole(o, "image_height"),
        size: whole(o, "file_size"),
        rating: fold_rating(&text(o, "rating")),
        score: num(o, "score").unwrap_or(0),
        favs: num(o, "fav_count").unwrap_or(0),
        // Danbooru does not count a post's comments in its answer.
        comments: -1,
        tags,
        parent: whole(o, "parent_id"),
        children: truthy(o, "has_children"),
        notes: opt(o, "last_noted_at").is_some(),
        ..Post::default()
    })
}

fn konachan_posts(body: &str) -> Result<Vec<Post>> {
    let reply: Value = serde_json::from_str(body).map_err(|_| garbled("Konachan"))?;
    let posts = reply.as_array().or_else(|| reply["posts"].as_array()).ok_or_else(|| garbled("Konachan"))?;
    let types = reply.get("tags");
    Ok(posts
        .iter()
        .filter_map(|o| {
            let mut p = gel_post(Site::Konachan, o)?;
            if p.id == 0 || !matches!(text(o, "rating").as_str(), "s" | "q" | "e") {
                return None;
            }
            p.size = whole(o, "file_size");
            p.notes = whole::<u64>(o, "last_noted_at") > 0;
            let tags = p.tags.remove(FLAT).unwrap_or_default();
            for tag in tags.as_array().into_iter().flatten() {
                let kind = tag.as_str().and_then(|t| types.and_then(|v| v.get(t))).and_then(Value::as_str);
                let category = match kind {
                    Some("artist") => "artist",
                    Some("character") => "character",
                    Some("copyright") => "copyright",
                    Some("meta" | "metadata") => "meta",
                    _ => "general",
                };
                if let Value::Array(group) = p.tags.entry(category).or_insert_with(|| Value::Array(Vec::new())) {
                    group.push(tag.clone());
                }
            }
            Some(p)
        })
        .collect())
}

fn gel_post(site: Site, o: &Value) -> Option<Post> {
    let id = num(o, "id")? as u64;
    let file = opt(o, "file_url");
    let ext = file.as_deref().map(ext_of).filter(|e| !e.is_empty()).unwrap_or_else(|| ext_of(&text(o, "image")));
    let video = file.clone().filter(|_| matches!(ext.as_str(), "mp4" | "webm"));
    let sample = opt(o, "sample_url").filter(|s| Some(s) != file.as_ref() && video.is_none());
    let tags: Vec<Value> = unescape(&text(o, "tags")).split_whitespace().map(|t| Value::String(t.to_owned())).collect();
    Some(Post {
        id,
        site: site.code().into(),
        preview: opt(o, "preview_url"),
        sample,
        file,
        video,
        ext,
        w: whole(o, "width"),
        h: whole(o, "height"),
        rating: fold_rating(&text(o, "rating")),
        score: num(o, "score").unwrap_or(0),
        comments: num(o, "comment_count").unwrap_or(-1),
        tags: Map::from_iter([(FLAT.to_owned(), Value::Array(tags))]),
        parent: whole(o, "parent_id"),
        children: truthy(o, "has_children"),
        notes: truthy(o, "has_notes"),
        ..Post::default()
    })
}

fn hints(body: &str, read: impl Fn(&Value) -> Option<TagHint>) -> Vec<TagHint> {
    let list = serde_json::from_str::<Value>(body).map(|v| crate::parse::array_in(v, "tags")).unwrap_or_default();
    list.iter().filter_map(read).filter(|h| !h.name.is_empty()).collect()
}

/// e621 numbers its categories 0 general, 1 artist, 3 copyright, 4 character,
/// 5 species, 6 invalid, 7 meta, 8 lore. Danbooru's 5 is meta.
fn danbooru_cat(c: i64) -> i64 {
    match c {
        1 | 3 | 4 => c,
        5 => 7,
        _ => 0,
    }
}

/// The old API: 5 metadata, 6 deprecated.
fn gel_cat(c: i64) -> i64 {
    match c {
        1 | 3 | 4 | 6 => c,
        5 => 7,
        _ => 0,
    }
}

fn named_cat(name: &str) -> i64 {
    match name {
        "artist" => 1,
        "copyright" => 3,
        "character" => 4,
        "metadata" | "meta" => 7,
        "deprecated" => 6,
        _ => 0,
    }
}

/// "2024-05-01 13:22" (the old API's comments) as ISO 8601; anything else as it came.
fn iso(at: &str) -> String {
    let at = at.trim();
    let b = at.as_bytes();
    if b.len() >= 16 && b[4] == b'-' && b[10] == b' ' {
        let time = if b.len() >= 19 { at[11..19].to_owned() } else { format!("{}:00", &at[11..16]) };
        return format!("{}T{time}+00:00", &at[..10]);
    }
    at.to_owned()
}

/// HTML's entities, as the old API escapes tags and comment bodies.
fn unescape(s: &str) -> String {
    if !s.contains('&') {
        return s.to_owned();
    }
    let mut out = String::with_capacity(s.len());
    let mut rest = s;
    while let Some(i) = rest.find('&') {
        out.push_str(&rest[..i]);
        rest = &rest[i..];
        // Bytes, not chars: slicing the str at 12 could cut a character in two.
        let Some(end) = rest.as_bytes().iter().take(12).position(|&b| b == b';') else {
            out.push('&');
            rest = &rest[1..];
            continue;
        };
        let name = &rest[1..end];
        let ch = match name {
            "amp" => Some('&'),
            "lt" => Some('<'),
            "gt" => Some('>'),
            "quot" => Some('"'),
            "apos" => Some('\''),
            _ => name
                .strip_prefix("#x")
                .or_else(|| name.strip_prefix("#X"))
                .and_then(|h| u32::from_str_radix(h, 16).ok())
                .or_else(|| name.strip_prefix('#').and_then(|d| d.parse().ok()))
                .and_then(char::from_u32),
        };
        match ch {
            Some(c) => {
                out.push(c);
                rest = &rest[end + 1..];
            }
            None => {
                out.push('&');
                rest = &rest[1..];
            }
        }
    }
    out.push_str(rest);
    out
}

fn between<'a>(s: &'a str, from: &str, to: &str) -> Option<&'a str> {
    let start = s.find(from)? + from.len();
    let len = s[start..].find(to)?;
    Some(&s[start..start + len])
}

fn strip_tags(s: &str) -> String {
    let mut out = String::with_capacity(s.len());
    let mut inside = false;
    for c in s.chars() {
        match c {
            '<' => inside = true,
            '>' if inside => inside = false,
            c if !inside => out.push(c),
            _ => {}
        }
    }
    out
}

/// Comments as Gelbooru's post page shows them: a block per comment with
/// the author's avatar, name, time, number, text and points.
fn gel_comments_html(html: &str) -> Vec<Comment> {
    let mut out = Vec::new();
    for part in html.split("<div class=\"commentAvatar\">").skip(1) {
        let avatar = between(part, "url('", "')")
            .filter(|u| !u.contains("honkonymous"))
            .map(|u| if u.starts_with("http") { u.to_owned() } else { format!("https://gelbooru.com/{}", u.trim_start_matches('/')) });
        let Some(b) = part.find("<div class=\"commentBody").map(|i| &part[i..]) else { continue };
        let Some(id) = between(b, "&raquo; #", "<").and_then(|v| v.trim().parse().ok()) else { continue };
        let Some(start) = b.find("&raquo; #").and_then(|k| b[k..].find("<br /><br />").map(|j| k + j + "<br /><br />".len())) else { continue };
        let end = b[start..].find("<span style=\"font-size: .9em;\">").map_or(b.len(), |e| start + e);
        let text = b[start..end].replace("<br />", "\n").replace("<br>", "\n");
        out.push(Comment {
            id,
            author: between(b, "<b>", "</b>").map(|a| unescape(&strip_tags(a))).unwrap_or_else(|| "?".into()),
            user: between(b, "s=profile&amp;id=", "\"").and_then(|v| v.parse().ok()).unwrap_or(0),
            body: unescape(&strip_tags(&text)).trim().to_owned(),
            score: between(b, "<span id=\"sc", "</span>").and_then(|s| s.split('>').nth(1)).and_then(|v| v.trim().parse().ok()).unwrap_or(0),
            at: iso(between(b, "commented at ", " &raquo;").unwrap_or_default()),
            avatar,
        });
    }
    out
}

/// The attributes of every `<tag .../>` in an XML answer: all the old API's
/// comments and tags carry are attributes.
fn xml_items(body: &str, tag: &str) -> Vec<HashMap<String, String>> {
    let open = format!("<{tag} ");
    let mut out = Vec::new();
    let mut rest = body;
    while let Some(i) = rest.find(&open) {
        rest = &rest[i + open.len()..];
        let mut attrs = HashMap::new();
        loop {
            rest = rest.trim_start();
            if rest.is_empty() || rest.starts_with('>') || rest.starts_with("/>") {
                break;
            }
            let Some(eq) = rest.find('=') else { break };
            let name = rest[..eq].trim().to_owned();
            rest = rest[eq + 1..].trim_start();
            let Some(q) = rest.chars().next().filter(|c| *c == '"' || *c == '\'') else { break };
            rest = &rest[1..];
            let Some(end) = rest.find(q) else { break };
            attrs.insert(name, unescape(&rest[..end]));
            rest = &rest[end + 1..];
        }
        out.push(attrs);
    }
    out
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn konachan_uses_image_metadata_and_tag_categories() {
        let json = r#"{"posts":[{"id":42,"tags":"landscape painter original","file_url":"https://konachan.net/image/test.png","sample_url":"https://konachan.net/sample/test.jpg","width":3840,"height":2160,"file_size":5000,"rating":"s"},{"id":43,"rating":"unknown"}],"tags":{"painter":"artist","original":"copyright"}}"#;
        let page = konachan_posts(json).unwrap();
        assert_eq!(page.len(), 1);
        let post = &page[0];
        assert_eq!(post.site, "konachan");
        assert_eq!(post.ext, "png");
        assert_eq!(post.size, 5000);
        assert_eq!(post.tags["artist"][0], "painter");
        assert_eq!(post.tags["copyright"][0], "original");
        assert_eq!(post.tags["general"][0], "landscape");
        assert_eq!(
            translate(Site::Konachan, "painter ratio:16:9 rating:s order:hot", &["spoiler".into()], false),
            "painter ratio:16:9 rating:safe -spoiler order:score"
        );
        assert!(konachan_posts(r#"{"success":false}"#).is_err());
    }

    #[test]
    fn danbooru_favorites_send_api_auth_without_browser_login() {
        let api = Boorus::new(Arc::new(Client::new("webview", None)));
        assert!(api.danbooru_favorite_request(42, true).is_err());
        api.set_logins(&serde_json::json!({"danbooru":["name","key"]}));
        api.set_cookies(&serde_json::json!({"danbooru":"_session=private; cf_clearance=value==; user_id=4; __cf_bm=test"}));
        let add = api.danbooru_favorite_request(42, true).unwrap().build().unwrap();
        let remove = api.danbooru_favorite_request(42, false).unwrap().build().unwrap();
        for req in [&add, &remove] {
            assert!(req.headers().contains_key(header::AUTHORIZATION));
            assert_eq!(req.headers()[header::COOKIE], "cf_clearance=value==; __cf_bm=test");
            assert_eq!(req.headers()[header::USER_AGENT], "webview");
            assert!(req.url().query().is_none());
        }
        assert_eq!(add.method(), Method::POST);
        assert_eq!(add.url().path(), "/favorites.json");
        assert_eq!(add.body().unwrap().as_bytes().unwrap(), b"post_id=42");
        assert_eq!(remove.method(), Method::DELETE);
        assert_eq!(remove.url().path(), "/favorites/42.json");
        api.set_cookies(&serde_json::json!({"danbooru":"_session=private; cf_clearance="}));
        let req = api.danbooru_favorite_request(42, true).unwrap().build().unwrap();
        assert!(!req.headers().contains_key(header::COOKIE));
    }

    #[test]
    fn danbooru_favorites_check_the_response() {
        assert!(validate_favorite_reply(r#"{"id":42}"#, 42).is_ok());
        assert!(validate_favorite_reply("", 42).is_ok());
        for body in ["<html>Sign in</html>", r#"{"success":false}"#, r#"{"id":99}"#, "{}"] {
            assert!(validate_favorite_reply(body, 42).is_err());
        }
    }

    #[test]
    fn danbooru_session_retry_is_bounded_and_keeps_api_auth() {
        let api = Boorus::new(Arc::new(Client::new("webview", None)));
        let site = Site::Danbooru;
        let get = || api.get(site, "/posts.json", &[("page", "2".into())]);
        assert!(Boorus::without_web_session(site, get()).is_none());
        api.set_cookies(&serde_json::json!({"danbooru":"cf_clearance=old"}));
        api.set_logins(&serde_json::json!({"danbooru":["name","key"]}));
        let original = get().build().unwrap();
        let (retry, token) = Boorus::without_web_session(site, get()).unwrap();
        assert!(Boorus::without_web_session(site, retry.try_clone().unwrap()).is_none());
        let req = retry.build().unwrap();
        assert_eq!(req.url(), original.url());
        assert_eq!(req.headers()[header::AUTHORIZATION], original.headers()[header::AUTHORIZATION]);
        assert_eq!(req.headers()[header::USER_AGENT], APP_AGENT);
        assert!(!req.headers().contains_key(header::COOKIE));
        for method in [Method::POST, Method::DELETE] {
            assert!(Boorus::without_web_session(site, api.request(site, method, site.api(), None)).is_none());
        }
        assert!(Boorus::without_web_session(Site::Gelbooru, get()).is_none());
        *api.rejected_danbooru_session.writer() = Some(token);
        api.set_cookies(&serde_json::json!({"danbooru":"cf_clearance=old; __cf_bm=rotated"}));
        let like = api.danbooru_favorite_request(42, true).unwrap().build().unwrap();
        assert!(!like.headers().contains_key(header::COOKIE));
        assert!(like.headers().contains_key(header::AUTHORIZATION));
        api.set_cookies(&serde_json::json!({"danbooru":"cf_clearance=new"}));
        assert_eq!(get().build().unwrap().headers()[header::COOKIE], "cf_clearance=new");
    }

    #[test]
    fn queries_speak_each_sites_language() {
        let none: [String; 0] = [];
        let ex = ["gore".to_owned()];
        assert_eq!(translate(Site::E621, "fox order:hot", &ex, false), "fox order:hot -gore");
        assert_eq!(translate(Site::Danbooru, "cat order:hot rating:s", &ex, false), "cat rating:g,s order:rank");
        // Two tags already: the sort gives way, the ratings stay.
        assert_eq!(translate(Site::Danbooru, "cat dog order:hot -rating:e", &none, false), "cat dog -rating:e");
        assert_eq!(translate(Site::Danbooru, "cat dog order:hot", &none, true), "cat dog order:rank");
        assert_eq!(translate(Site::Gelbooru, "cat rating:s order:random", &ex, false), "cat -rating:questionable -rating:explicit -gore sort:random");
        // Nothing to narrow a whole-site sort by: a score bound does.
        assert_eq!(translate(Site::Gelbooru, "order:score rating:s", &none, false), "-rating:questionable -rating:explicit score:>100 sort:score");
        // "Popular" is narrowed by the recent id window instead (added in `posts`).
        assert_eq!(translate(Site::Gelbooru, "order:hot", &none, false), "sort:score");
        assert!(wants_hot("cat order:hot") && !wants_hot("order:hot id:>5") && !wants_hot("order:score"));
        assert_eq!(translate(Site::Gelbooru, "order:random", &none, false), "score:>5 sort:random");
        assert_eq!(translate(Site::Rule34, "-rating:e order:comment_bumped date:week", &none, false), "-rating:explicit");
        assert_eq!(translate(Site::Danbooru, "-type:webm -type:mp4 -type:gif date:week", &none, false), "age:<1w -filetype:gif,mp4,webm,zip");
        assert_eq!(translate(Site::Danbooru, "type:webm", &none, false), "filetype:mp4,webm,zip");
        assert_eq!(translate(Site::Gelbooru, "score:>10 order:hot", &none, false), "score:>10 sort:score");
        assert_eq!(translate(Site::Gelbooru, "type:webm type:gif", &none, false), "animated_gif video");
        // "Any of" in each site's words.
        assert_eq!(translate(Site::E621, "+femboy ~a ~b", &none, false), "+femboy ~a ~b");
        assert_eq!(translate(Site::Gelbooru, "cat ~a ~b ~c", &none, false), "cat {a ~ b ~ c}");
        assert_eq!(translate(Site::Rule34, "~a ~b rating:e", &none, false), "rating:explicit ( a ~ b )");
        assert_eq!(translate(Site::Rule34, "~a", &none, false), "a");
        assert_eq!(translate(Site::Danbooru, "x ~a ~b", &none, true), "x ~a ~b");
    }

    #[test]
    fn a_page_that_is_not_json_is_an_error() {
        assert!(listed(Site::Rule34, "", "post").unwrap().is_empty());
        assert_eq!(listed(Site::Gelbooru, r#"{"post":[{"id":1}]}"#, "post").unwrap().len(), 1);
        let e = listed(Site::Danbooru, "<html>Down for maintenance</html>", "posts").unwrap_err();
        assert!(e.to_string().starts_with("Danbooru"), "{e}");
    }

    #[test]
    fn unescape_survives_text_after_an_ampersand() {
        assert_eq!(unescape("Wow &amp; 😍😍"), "Wow & 😍😍");
        assert_eq!(unescape("a & привет мир"), "a & привет мир");
        assert_eq!(unescape("&#1087;&lt;3"), "п<3");
    }

    #[test]
    fn danbooru_ugoira_saves_its_webm_and_gifs_show_a_still() {
        let ugoira = serde_json::json!({ "id": 1, "file_ext": "zip", "file_url": "https://cdn/a.zip", "large_file_url": "https://cdn/a.webm" });
        let p = danbooru_post(&ugoira).unwrap();
        assert_eq!((p.ext.as_str(), p.file.as_deref()), ("webm", Some("https://cdn/a.webm")));
        let gif = serde_json::json!({ "id": 2, "file_ext": "gif", "file_url": "https://cdn/b.gif", "large_file_url": "https://cdn/b.gif",
            "media_asset": { "variants": [{ "type": "720x720", "url": "https://cdn/b.webp" }] } });
        assert_eq!(danbooru_post(&gif).unwrap().sample.as_deref(), Some("https://cdn/b.webp"));
    }

    #[test]
    fn reads_danbooru_posts() {
        let v: Value = serde_json::from_str(
            r#"{"id":5,"file_ext":"jpg","rating":"g","score":3,"fav_count":2,"image_width":10,"image_height":20,
            "file_url":"https://cdn/o.jpg","large_file_url":"https://cdn/l.jpg",
            "tag_string_artist":"bob","tag_string_general":"cat smile","tag_string_meta":"",
            "media_asset":{"variants":[{"type":"360x360","url":"https://cdn/p.jpg"}]}}"#,
        )
        .unwrap();
        let p = danbooru_post(&v).unwrap();
        assert_eq!(
            (p.site.as_str(), p.rating.as_str(), p.preview.as_deref(), p.sample.as_deref()),
            ("danbooru", "s", Some("https://cdn/p.jpg"), Some("https://cdn/l.jpg"))
        );
        assert_eq!(p.tags.keys().collect::<Vec<_>>(), ["artist", "general"]);
    }

    #[test]
    fn reads_the_old_api() {
        let v: Value = serde_json::from_str(
            r#"{"id":"9","file_url":"https://img/a.mp4","sample_url":"https://img/s.jpg","preview_url":"https://img/p.jpg",
            "width":"100","height":50,"rating":"explicit","score":"4","tags":"cat tom_&amp;_jerry"}"#,
        )
        .unwrap();
        let p = gel_post(Site::Rule34, &v).unwrap();
        assert_eq!((p.id, p.ext.as_str(), p.rating.as_str(), p.w), (9, "mp4", "e", 100));
        assert_eq!(p.video.as_deref(), Some("https://img/a.mp4"));
        assert_eq!(p.all_tags().collect::<Vec<_>>(), ["cat", "tom_&_jerry"]);

        let xml = r#"<?xml version="1.0"?><comments type="array"><comment created_at="2024-05-01 13:22" post_id="1" body="hi &quot;there&quot;" creator="ann" id="7" creator_id="3"/></comments>"#;
        let c = &xml_items(xml, "comment")[0];
        assert_eq!((c["body"].as_str(), c["creator"].as_str()), ("hi \"there\"", "ann"));
        assert_eq!(iso("2024-05-01 13:22"), "2024-05-01T13:22:00+00:00");

        let page = r##"<h2>User Comments:</h2><br /><div>
	<div class="commentAvatar">
		<div class="profileAvatar" style="background: #fff url('user_avatars/avatar_458503.jpg') no-repeat center; "></div>
	</div>
	<div class="commentBody ">
	<a href="index.php?page=account&amp;s=profile&amp;id=458503"><b>Pride_Queen</b></a> commented at 2020-09-01 23:05:46 &raquo; #2561522<br /><br />Line one<br />Komekko&#039;s<br /><br />
		<span style="font-size: .9em;">
			<span class="info"><a href="#"><img src="x.svg" /></a> <span id="sc2561522">208</span>  Points</span>
		</span></div></div>"##;
        let c = &gel_comments_html(page)[0];
        assert_eq!((c.id, c.user, c.score, c.author.as_str()), (2561522, 458503, 208, "Pride_Queen"));
        assert_eq!(c.body, "Line one\nKomekko's");
        assert_eq!(c.at, "2020-09-01T23:05:46+00:00");
        assert_eq!(c.avatar.as_deref(), Some("https://gelbooru.com/user_avatars/avatar_458503.jpg"));
    }
}
