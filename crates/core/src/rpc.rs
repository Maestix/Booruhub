//! One door into the core: a JSON request in, a JSON answer out.
//!
//! A request is `{"m": "<method>", ...arguments, "cookies": "<WebView's>",
//! "rid": <number>}`. The answer is `{"ok": <value>}` or `{"err": {"kind":
//! "...", "msg": "..."}}`, where kind is `cloudflare` (open the WebView), `api`,
//! `net`, `bad` (the request itself was wrong) or `cancelled` ([`Core::cancel`]
//! was called with its rid while it ran). The JNI side passes strings and nothing else,
//! so the door stays two functions wide however much the core grows.

use crate::sync::{Unpoisoned, UnpoisonedRw};
use std::collections::HashMap;
use std::path::{Path, PathBuf};
use std::sync::{Arc, Mutex, RwLock};

use tokio::sync::oneshot;

use serde_json::{Value, json};

use crate::blacklist::Rules;
use crate::boorus::{Boorus, Site};
use crate::download::Downloads;
use crate::e621::{Client, Error};
use crate::model::{Coll, Post, Saved};
use crate::now_ms;
use crate::store::Files;

/// How many colours collections cycle through (the app's `COLL_COLORS`).
const COLL_COLORS: u32 = 6;

/// A watched query checked this recently is left alone.
const FRESH_FOR_MS: i64 = 5 * 60_000;

pub struct Core {
    /// Every call blocks its JNI thread on this runtime; the network work
    /// itself is async, so it can be dropped when cancelled.
    rt: tokio::runtime::Runtime,
    /// Requests in flight by rid, so `cancel` can stop them.
    running: Mutex<HashMap<u64, oneshot::Sender<()>>>,
    /// Cancels that came before their call was registered (the app's IO
    /// thread had not reached the core yet): the call answers at once.
    early: Mutex<std::collections::HashSet<u64>>,
    e621: Arc<Client>,
    boorus: Boorus,
    downloads: Downloads,
    files: Files,
    rules: RwLock<Rules>,
    saved: Mutex<Vec<Saved>>,
    colls: Mutex<Vec<Coll>>,
}

enum Fail {
    E621(Error),
    Bad(String),
    Cancelled,
}

impl From<Error> for Fail {
    fn from(e: Error) -> Self {
        Fail::E621(e)
    }
}

type Answer = Result<Value, Fail>;

fn bad(what: &str) -> Fail {
    Fail::Bad(format!("в запросе нет «{what}»"))
}

/// `["user", "key"]` from the app; anything else is no login.
fn login_pair(v: &Value) -> Option<(String, String)> {
    let a = v.as_array()?;
    let (u, k) = (a.first()?.as_str()?, a.get(1)?.as_str()?);
    (!u.is_empty() && !k.is_empty()).then(|| (u.to_owned(), k.to_owned()))
}

/// The booru a call is for; e621 when the app does not say.
fn site_arg(r: &Value) -> Result<Site, Fail> {
    match r.get("site").and_then(Value::as_str) {
        None | Some("") => Ok(Site::E621),
        Some(code) => Site::parse(code).ok_or_else(|| Fail::Bad(format!("нет такого сайта: {code}"))),
    }
}

fn strings(r: &Value, k: &str) -> Vec<String> {
    serde_json::from_value(r.get(k).cloned().unwrap_or_default()).unwrap_or_default()
}

fn str_arg<'a>(r: &'a Value, k: &str) -> Result<&'a str, Fail> {
    r.get(k).and_then(Value::as_str).ok_or_else(|| bad(k))
}

fn int_arg(r: &Value, k: &str) -> Result<i64, Fail> {
    r.get(k).and_then(Value::as_i64).ok_or_else(|| bad(k))
}

fn post_arg(r: &Value, k: &str) -> Result<Option<Post>, Fail> {
    match r.get(k) {
        None | Some(Value::Null) => Ok(None),
        Some(v) => serde_json::from_value(v.clone()).map(Some).map_err(|e| Fail::Bad(e.to_string())),
    }
}

/// What a saved query had seen when a check started: its own, and by site.
type Seen = (u64, std::collections::BTreeMap<String, u64>);

/// The `site` a mixed feed's saved query carries.
const MIX: &str = "mix";

fn saving(e: std::io::Error) -> Fail {
    Fail::E621(Error::Api(format!("Не удалось сохранить на телефон: {e}")))
}

fn to_json<T: serde::Serialize>(v: &T) -> Value {
    serde_json::to_value(v).unwrap_or(Value::Null)
}

impl Core {
    /// `dir` is where saved queries and collections live; `agent` the
    /// WebView's User-Agent; `proxy` the phone's HTTP proxy, if any.
    pub fn new(dir: &Path, agent: &str, proxy: Option<&str>) -> Self {
        let files = Files::new(dir);
        let e621 = Arc::new(Client::new(agent, proxy));
        Self {
            rt: tokio::runtime::Builder::new_multi_thread()
                .worker_threads(2)
                .thread_name("booruhub-core")
                .enable_all()
                .build()
                .expect("a tokio runtime starts"),
            running: Mutex::new(HashMap::new()),
            early: Mutex::new(std::collections::HashSet::new()),
            boorus: Boorus::new(e621.clone()).keeping_in(dir),
            e621,
            downloads: Downloads::default(),
            saved: Mutex::new(files.load("saved")),
            colls: Mutex::new(files.load("collections")),
            files,
            rules: RwLock::new(Rules::default()),
        }
    }

    /// Stops the request with this rid, if it still runs: its call answers
    /// `cancelled` at once and the HTTP request is dropped mid-flight.
    pub fn cancel(&self, rid: u64) {
        let mut running = self.running.guard();
        if let Some(stop) = running.remove(&rid) {
            let _ = stop.send(());
        } else {
            let mut early = self.early.guard();
            // Rids of calls that never come would pile up: keep the latest few.
            if early.len() > 256 {
                early.clear();
            }
            early.insert(rid);
        }
    }

    pub fn call(&self, request: &str) -> String {
        let answer = match serde_json::from_str::<Value>(request) {
            Ok(r) => {
                if let Some(c) = r.get("cookies").and_then(Value::as_str) {
                    self.e621.set_cookies(c);
                }
                if let Some(c) = r.get("site_cookies") {
                    self.boorus.set_cookies(c);
                }
                // The app sends its login with every request, so the core
                // can never hold a stale one: null signs out.
                if let Some(login) = r.get("login") {
                    self.e621.set_auth(login_pair(login));
                }
                if let Some(logins) = r.get("logins") {
                    self.boorus.set_logins(logins);
                }
                let rid = r.get("rid").and_then(Value::as_u64);
                let stop = rid.map(|id| {
                    let (tx, rx) = oneshot::channel();
                    // Under the same lock as `cancel`, so a cancel lands either
                    // here or in `early`, never between the two.
                    let mut running = self.running.guard();
                    if self.early.guard().remove(&id) {
                        let _ = tx.send(());
                    } else {
                        running.insert(id, tx);
                    }
                    rx
                });
                let answer = self.rt.block_on(async {
                    let stopped = async {
                        match stop {
                            // Fires on cancel; a dropped sender only means it finished.
                            Some(rx) => {
                                if rx.await.is_err() {
                                    std::future::pending::<()>().await
                                }
                            }
                            None => std::future::pending::<()>().await,
                        }
                    };
                    tokio::select! {
                        a = self.dispatch(&r) => a,
                        _ = stopped => Err(Fail::Cancelled),
                    }
                });
                if let Some(id) = rid {
                    self.running.guard().remove(&id);
                }
                answer
            }
            Err(e) => Err(Fail::Bad(e.to_string())),
        };
        match answer {
            Ok(v) => json!({ "ok": v }),
            Err(Fail::E621(Error::Cloudflare(site))) => json!({ "err": { "kind": "cloudflare", "site": site, "msg": "Cloudflare просит проверку" } }),
            Err(Fail::E621(e)) => {
                let kind = if matches!(e, Error::Net(_)) { "net" } else { "api" };
                json!({ "err": { "kind": kind, "msg": e.to_string() } })
            }
            Err(Fail::Bad(msg)) => json!({ "err": { "kind": "bad", "msg": msg } }),
            Err(Fail::Cancelled) => json!({ "err": { "kind": "cancelled", "msg": "отменено" } }),
        }
        .to_string()
    }

    async fn dispatch(&self, r: &Value) -> Answer {
        match str_arg(r, "m")? {
            // --- e621 ---------------------------------------------------------
            "auth" => {
                let pair = match (r.get("user").and_then(Value::as_str), r.get("key").and_then(Value::as_str)) {
                    (Some(u), Some(k)) if !u.is_empty() && !k.is_empty() => Some((u.to_owned(), k.to_owned())),
                    _ => None,
                };
                self.e621.set_auth(pair);
                Ok(Value::Null)
            }
            "check" => {
                self.boorus.check(site_arg(r)?, str_arg(r, "user")?, str_arg(r, "key")?).await?;
                Ok(Value::Null)
            }
            "posts" | "posts_mix" => {
                let page = r.get("page").and_then(Value::as_u64).unwrap_or(1) as u32;
                let limit = r.get("limit").and_then(Value::as_u64).unwrap_or(60) as u32;
                let tags = str_arg(r, "tags")?;
                let exclude = strings(r, "exclude");
                if str_arg(r, "m")? == "posts_mix" {
                    // Each site at its own page ("pages": {"e621": 3, ...}); "page" for the rest.
                    let pages = r.get("pages").and_then(Value::as_object);
                    let sites: Vec<(Site, u32)> = strings(r, "sites")
                        .iter()
                        .filter_map(|c| Some((Site::parse(c)?, pages.and_then(|p| p.get(c)).and_then(Value::as_u64).map_or(page, |p| p as u32))))
                        .collect();
                    let (posts, answered) = self.boorus.mix(&sites, tags, &exclude, limit).await?;
                    let answered: serde_json::Map<String, Value> = answered.into_iter().map(|(s, n)| (s.code().to_owned(), json!(n))).collect();
                    return Ok(json!({ "posts": self.marked(posts), "answered": answered }));
                }
                Ok(self.marked(self.boorus.posts(site_arg(r)?, tags, &exclude, page, limit).await?))
            }
            // Which of these Danbooru posts the signed-in person liked.
            "faved" => {
                let ids: Vec<u64> = r.get("ids").and_then(Value::as_array).map(|a| a.iter().filter_map(Value::as_u64).collect()).unwrap_or_default();
                Ok(to_json(&self.boorus.danbooru_faved(&ids).await?))
            }
            "warm" => {
                let sites: Vec<Site> = strings(r, "sites").iter().filter_map(|c| Site::parse(c)).collect();
                self.boorus.warm(&sites).await;
                Ok(Value::Null)
            }
            "favorite" => {
                let on = r.get("on").and_then(Value::as_bool).unwrap_or(true);
                self.boorus.favorite(site_arg(r)?, int_arg(r, "id")? as u64, on).await?;
                Ok(Value::Null)
            }
            "vote" => {
                if site_arg(r)? != Site::E621 {
                    return Err(Error::Api("Голосовать можно только на e621".into()).into());
                }
                let undo = r.get("undo").and_then(Value::as_bool).unwrap_or(false);
                let v = self.e621.vote(int_arg(r, "id")? as u64, int_arg(r, "dir")?, undo).await?;
                Ok(json!({ "score": v.score, "up": v.up, "down": v.down, "vote": v.vote }))
            }
            "comments" => Ok(to_json(&self.boorus.comments(site_arg(r)?, int_arg(r, "post")? as u64).await?)),
            "avatars" => {
                let users: Vec<u64> = serde_json::from_value(r.get("users").cloned().unwrap_or_default()).map_err(|_| bad("users"))?;
                let mut found = self.e621.avatars(&users).await?;
                self.mark(found.values_mut());
                // JSON keys are strings: the app reads the ids back from them.
                Ok(Value::Object(found.into_iter().map(|(u, p)| (u.to_string(), to_json(&p))).collect()))
            }
            "autocomplete" => Ok(to_json(&self.boorus.autocomplete(site_arg(r)?, str_arg(r, "prefix")?).await?)),
            "categories" => {
                let names: Vec<String> = serde_json::from_value(r.get("names").cloned().unwrap_or_default()).map_err(|_| bad("names"))?;
                Ok(to_json(&self.boorus.categories(site_arg(r)?, &names).await?))
            }
            "account_blacklist" => Ok(to_json(&self.e621.account_blacklist(str_arg(r, "user")?).await?)),

            // --- around a post ----------------------------------------------------
            "family" => {
                let parent = r.get("parent").and_then(Value::as_u64).unwrap_or(0);
                let posts = self.boorus.family(site_arg(r)?, int_arg(r, "post")? as u64, parent).await?;
                Ok(self.marked(posts))
            }
            "pools" => {
                let ids: Vec<u64> = serde_json::from_value(r.get("ids").cloned().unwrap_or_default()).unwrap_or_default();
                Ok(to_json(&self.boorus.pools(site_arg(r)?, int_arg(r, "post")? as u64, &ids).await?))
            }
            "by_ids" => {
                let ids: Vec<u64> = serde_json::from_value(r.get("ids").cloned().unwrap_or_default()).map_err(|_| bad("ids"))?;
                let posts = self.boorus.by_ids(site_arg(r)?, &ids).await?;
                Ok(self.marked(posts))
            }
            "notes" => Ok(to_json(&self.boorus.notes(site_arg(r)?, int_arg(r, "post")? as u64).await?)),
            "wiki" => Ok(to_json(&self.boorus.wiki(site_arg(r)?, str_arg(r, "tag")?).await?)),
            "popular" => {
                let page = r.get("page").and_then(Value::as_u64).unwrap_or(1) as u32;
                let posts = self.boorus.popular(site_arg(r)?, r.get("scale").and_then(Value::as_str).unwrap_or("day"), page).await?;
                Ok(self.marked(posts))
            }
            "sets" => Ok(to_json(&self.e621.sets(str_arg(r, "user")?).await?)),
            "set_post" => {
                let on = r.get("on").and_then(Value::as_bool).unwrap_or(true);
                self.e621.set_post(int_arg(r, "set")? as u64, int_arg(r, "post")? as u64, on).await?;
                Ok(Value::Null)
            }

            // --- downloads ------------------------------------------------------
            "dl_start" => {
                let part = PathBuf::from(str_arg(r, "part")?);
                self.downloads.start(self.e621.clone(), int_arg(r, "id")? as u64, str_arg(r, "url")?.to_owned(), part);
                Ok(Value::Null)
            }
            "dl_pause" => {
                self.downloads.pause(int_arg(r, "id")? as u64);
                Ok(Value::Null)
            }
            "dl_remove" => {
                let part = r.get("part").and_then(Value::as_str).map(PathBuf::from);
                self.downloads.remove(int_arg(r, "id")? as u64, part);
                Ok(Value::Null)
            }
            "dl_status" => Ok(to_json(&self.downloads.status())),

            // --- the blacklist --------------------------------------------------
            "blacklist" => {
                let lines: Vec<String> = serde_json::from_value(r.get("lines").cloned().unwrap_or_default()).map_err(|_| bad("lines"))?;
                *self.rules.writer() = Rules::parse(&lines);
                Ok(Value::Null)
            }
            // Every post the app has on screen, marked again in one call.
            "blocked" => {
                let posts: Vec<Post> = serde_json::from_value(r.get("posts").cloned().unwrap_or_default()).map_err(|_| bad("posts"))?;
                let rules = self.rules.reader();
                Ok(posts.iter().map(|p| Value::Bool(rules.blocks(p))).collect())
            }

            // --- saved queries --------------------------------------------------
            "saved_list" => Ok(self.saved_json()),
            "saved_import" => {
                if !self.files.exists("saved") {
                    let list: Vec<Saved> = serde_json::from_value(r.get("list").cloned().unwrap_or_default()).unwrap_or_default();
                    self.write_saved(|s| *s = list)?;
                }
                Ok(self.saved_json())
            }
            "saved_replace" => {
                let list: Vec<Saved> = serde_json::from_value(r.get("list").cloned().unwrap_or_default()).map_err(|_| bad("list"))?;
                self.write_saved(|s| *s = list)?;
                Ok(self.saved_json())
            }
            "saved_add" => {
                let mixed = r.get("site").and_then(Value::as_str) == Some(MIX);
                let sites: Vec<String> = if mixed { strings(r, "sites").into_iter().filter(|c| Site::parse(c).is_some()).collect() } else { Vec::new() };
                let q = Saved {
                    id: now_ms(),
                    name: str_arg(r, "name")?.to_owned(),
                    query: str_arg(r, "query")?.to_owned(),
                    site: if mixed { MIX.to_owned() } else { site_arg(r)?.code().to_owned() },
                    sites,
                    seen_by: Default::default(),
                    watch: true,
                    seen: 0,
                    fresh: 0,
                    checked: 0,
                };
                self.write_saved(|s| s.insert(0, q))?;
                Ok(self.saved_json())
            }
            "saved_remove" => {
                let id = int_arg(r, "id")?;
                self.write_saved(|s| s.retain(|q| q.id != id))?;
                Ok(self.saved_json())
            }
            "saved_watch" => {
                let id = int_arg(r, "id")?;
                let on = r.get("on").and_then(Value::as_bool).unwrap_or(true);
                self.write_saved(|s| s.iter_mut().filter(|q| q.id == id).for_each(|q| q.watch = on))?;
                Ok(self.saved_json())
            }
            "saved_check" => {
                let only = r.get("only").and_then(Value::as_i64);
                self.check_saved(only, r.get("rating").and_then(Value::as_str).unwrap_or("")).await;
                Ok(self.saved_json())
            }
            "saved_open" => {
                let id = int_arg(r, "id")?;
                let rating = r.get("rating").and_then(Value::as_str).unwrap_or("");
                let q = self.saved.guard().iter().find(|q| q.id == id).cloned().ok_or_else(|| bad("id"))?;
                let mut newest = Vec::new();
                for site in Self::targets(&q) {
                    newest.push((site, self.newest(site, &q, rating).await?));
                }
                if newest.iter().any(|(_, n)| *n > 0) {
                    self.write_saved(|s| {
                        s.iter_mut().filter(|q| q.id == id).for_each(|q| {
                            for &(site, n) in &newest {
                                if n > 0 {
                                    Self::set_seen(q, site, n);
                                }
                            }
                            q.fresh = 0;
                            q.checked = now_ms();
                        })
                    })?;
                }
                Ok(self.saved_json())
            }

            // --- collections ----------------------------------------------------
            "colls_list" => Ok(self.colls_json()),
            "colls_import" => {
                if !self.files.exists("collections") {
                    let list: Vec<Coll> = serde_json::from_value(r.get("list").cloned().unwrap_or_default()).unwrap_or_default();
                    self.write_colls(|c| *c = list)?;
                }
                Ok(self.colls_json())
            }
            "colls_replace" => {
                let list: Vec<Coll> = serde_json::from_value(r.get("list").cloned().unwrap_or_default()).map_err(|_| bad("list"))?;
                self.write_colls(|c| *c = list)?;
                Ok(self.colls_json())
            }
            "coll_add" => {
                let first = post_arg(r, "post")?;
                let name = str_arg(r, "name")?.to_owned();
                let requested = r.get("parent").and_then(Value::as_i64);
                self.write_colls(|c| {
                    let parent = requested.filter(|id| c.iter().any(|x| x.id == *id));
                    let color = c.len() as u32 % COLL_COLORS;
                    let mut id = now_ms();
                    while c.iter().any(|x| x.id == id) {
                        id += 1;
                    }
                    c.push(Coll { id, parent, pool: None, name, pinned: false, color, updated: now_ms(), posts: first.into_iter().collect() });
                })?;
                Ok(self.colls_json())
            }
            "coll_from_pool" => {
                let pool = str_arg(r, "pool")?;
                let name = str_arg(r, "name")?.trim();
                let mut posts: Vec<Post> = serde_json::from_value(r.get("posts").cloned().unwrap_or_default()).map_err(|_| bad("posts"))?;
                if name.is_empty() || pool.is_empty() || posts.is_empty() {
                    return Err(bad("pool"));
                }
                let mut stored = self.colls.guard();
                if stored.iter().any(|c| c.pool.as_deref() == Some(pool)) {
                    return Ok(to_json(&*stored));
                }
                let mut seen = std::collections::HashSet::new();
                posts.retain(|p| seen.insert((p.site.clone(), p.id)));
                for p in &mut posts {
                    p.blocked = false;
                }
                let mut id = now_ms();
                while stored.iter().any(|x| x.id == id) {
                    id += 1;
                }
                let color = stored.len() as u32 % COLL_COLORS;
                let collection = Coll { id, name: name.to_owned(), pinned: false, parent: None, pool: Some(pool.to_owned()), color, updated: now_ms(), posts };
                stored.push(collection);
                if let Err(e) = self.files.save("collections", &*stored) {
                    stored.pop();
                    return Err(saving(e));
                }
                Ok(to_json(&*stored))
            }
            "coll_edit" => {
                let id = int_arg(r, "id")?;
                let name = r.get("name").and_then(Value::as_str).map(str::trim);
                let pinned = r.get("pinned").and_then(Value::as_bool);
                let parent = r.get("parent").and_then(Value::as_i64);
                if name == Some("") || (name.is_none() && pinned.is_none() && parent.is_none()) {
                    return Err(bad("name"));
                }
                let mut c = self.colls.guard();
                if let Some(mut next) = parent {
                    for _ in 0..=c.len() {
                        if next == 0 {
                            break;
                        }
                        if next == id {
                            return Err(bad("parent"));
                        }
                        next = c.iter().find(|x| x.id == next).ok_or_else(|| bad("parent"))?.parent.unwrap_or(0);
                    }
                    if next != 0 {
                        return Err(bad("parent"));
                    }
                }
                let x = c.iter_mut().find(|x| x.id == id).ok_or_else(|| bad("id"))?;
                if let Some(parent) = parent {
                    x.parent = (parent != 0).then_some(parent);
                }
                if let Some(name) = name {
                    x.name = name.to_owned();
                }
                if let Some(pinned) = pinned {
                    x.pinned = pinned;
                }
                self.files.save("collections", &*c).map_err(saving)?;
                drop(c);
                Ok(self.colls_json())
            }
            "coll_remove" => {
                let id = int_arg(r, "id")?;
                self.write_colls(|c| {
                    let parent = c.iter().find(|x| x.id == id).and_then(|x| x.parent);
                    c.retain(|x| x.id != id);
                    for child in c.iter_mut().filter(|x| x.parent == Some(id)) {
                        child.parent = parent;
                    }
                })?;
                Ok(self.colls_json())
            }
            "coll_toggle" => {
                let id = int_arg(r, "id")?;
                let mut p = post_arg(r, "post")?.ok_or_else(|| bad("post"))?;
                p.blocked = false;
                self.write_colls(|c| {
                    if let Some(x) = c.iter_mut().find(|x| x.id == id) {
                        let same = |q: &Post| q.id == p.id && q.site == p.site;
                        if x.posts.iter().any(same) {
                            x.posts.retain(|q| !same(q));
                        } else {
                            x.posts.insert(0, p);
                        }
                        x.updated = now_ms();
                    }
                })?;
                Ok(self.colls_json())
            }
            "coll_put" => {
                let id = int_arg(r, "id")?;
                let on = r.get("on").and_then(Value::as_bool).unwrap_or(true);
                let posts: Vec<Post> = serde_json::from_value(r.get("posts").cloned().unwrap_or_default()).map_err(|_| bad("posts"))?;
                self.write_colls(|c| {
                    if let Some(x) = c.iter_mut().find(|x| x.id == id) {
                        for mut p in posts.into_iter().rev() {
                            let same = |q: &Post| q.id == p.id && q.site == p.site;
                            let inside = x.posts.iter().any(same);
                            if on && !inside {
                                p.blocked = false;
                                x.posts.insert(0, p);
                            } else if !on && inside {
                                x.posts.retain(|q| !same(q));
                            }
                        }
                        x.updated = now_ms();
                    }
                })?;
                Ok(self.colls_json())
            }
            // Stands in for a slow network call in the tests.
            #[cfg(test)]
            "sleep" => {
                tokio::time::sleep(std::time::Duration::from_millis(int_arg(r, "ms")? as u64)).await;
                Ok(Value::Null)
            }
            other => Err(Fail::Bad(format!("нет такого метода: {other}"))),
        }
    }

    /// Puts the blacklist's mark on each post.
    fn mark<'a>(&self, posts: impl IntoIterator<Item = &'a mut Post>) {
        let rules = self.rules.reader();
        for p in posts {
            p.blocked = rules.blocks(p);
        }
    }

    /// Posts as the app gets them: the blacklist's mark on each.
    fn marked(&self, mut posts: Vec<Post>) -> Value {
        self.mark(&mut posts);
        to_json(&posts)
    }

    // --- saved queries ------------------------------------------------------------

    fn saved_json(&self) -> Value {
        to_json(&*self.saved.guard())
    }

    /// Changes the list and writes it down; a list that could not be written
    /// is an error the app shows, not a change that quietly vanishes later.
    fn write_saved(&self, change: impl FnOnce(&mut Vec<Saved>)) -> Result<(), Fail> {
        let mut s = self.saved.guard();
        change(&mut s);
        self.files.save("saved", &*s).map_err(saving)
    }

    /// The query a watch asks: the saved one with the rating filter, newest
    /// first. A sort typed into it (`order:score`) is left out, or the "newest"
    /// post would be the best one and new posts would go uncounted.
    fn base(q: &Saved, rating: &str) -> String {
        q.query.split_whitespace().filter(|t| !t.to_ascii_lowercase().starts_with("order:")).chain(rating.split_whitespace()).collect::<Vec<_>>().join(" ")
    }

    /// The sites a query runs on: its own, or a mixed one's list.
    fn targets(q: &Saved) -> Vec<Site> {
        if q.site == MIX {
            let list: Vec<Site> = q.sites.iter().filter_map(|c| Site::parse(c)).collect();
            if !list.is_empty() {
                return list;
            }
        }
        vec![Site::parse(&q.site).unwrap_or(Site::E621)]
    }

    /// The newest post seen on `site`.
    fn seen(q: &Saved, site: Site) -> u64 {
        if q.site == MIX { q.seen_by.get(site.code()).copied().unwrap_or(0) } else { q.seen }
    }

    fn set_seen(q: &mut Saved, site: Site, id: u64) {
        if q.site == MIX {
            q.seen_by.insert(site.code().to_owned(), id);
        } else {
            q.seen = id;
        }
    }

    async fn newest(&self, site: Site, q: &Saved, rating: &str) -> Result<u64, Error> {
        let posts = self.boorus.posts(site, &Self::base(q, rating), &[], 1, 1).await?;
        Ok(posts.first().map_or(0, |p| p.id))
    }

    async fn check_one(&self, q: &Saved, rating: &str) -> Option<Saved> {
        let mut next = q.clone();
        // Never checked: today's newest post is where counting starts. A query
        // checked before with nothing found stays at 0, and its first posts count.
        let first = q.checked == 0;
        next.fresh = 0;
        // A mixed query's site that does not answer keeps its count where it
        // was; only when none answers is the check a failure.
        let mut answered = false;
        for site in Self::targets(q) {
            let seen = Self::seen(q, site);
            if first && seen == 0 {
                let Ok(newest) = self.newest(site, q, rating).await else { continue };
                Self::set_seen(&mut next, site, newest);
                answered = true;
                continue;
            }
            let got = match site {
                Site::E621 => self.e621.posts(&format!("{} id:>{seen}", Self::base(q, rating)), 1, 100).await,
                // Danbooru counts id:> against its two tags: count the newest page here instead.
                site => self.boorus.posts(site, &Self::base(q, rating), &[], 1, 100).await,
            };
            let Ok(posts) = got else { continue };
            answered = true;
            // What the blacklist hides is nothing new to see.
            let rules = self.rules.reader();
            next.fresh += posts.iter().filter(|p| p.id > seen && !rules.blocks(p)).count() as u32;
        }
        if !answered {
            return None;
        }
        next.checked = now_ms();
        Some(next)
    }

    /// Counts each watched query's posts newer than the last one seen (up to
    /// 100). Queries checked in the last few minutes are left alone unless
    /// asked for by id, and two run at a time: e621 asks clients to keep near
    /// two requests a second.
    async fn check_saved(&self, only: Option<i64>, rating: &str) {
        let now = now_ms();
        let due: Vec<Saved> = self.saved.guard().iter().filter(|q| q.watch && only.map_or(now - q.checked > FRESH_FOR_MS, |id| q.id == id)).cloned().collect();
        for pair in due.chunks(2) {
            let checks = pair.iter().map(|q| async move { self.check_one(q, rating).await.map(|next| (next, (q.seen, q.seen_by.clone()))) });
            let results: Vec<(Saved, Seen)> = futures_util::future::join_all(checks).await.into_iter().flatten().collect();
            let _ = self.write_saved(|s| {
                for (next, was) in results {
                    // Opened (saved_open) while the check ran: what it marked stays.
                    if let Some(q) = s.iter_mut().find(|q| q.id == next.id && q.seen == was.0 && q.seen_by == was.1) {
                        // Keep what the person changed meanwhile; take the counts.
                        q.seen = next.seen;
                        q.seen_by = next.seen_by;
                        q.fresh = next.fresh;
                        q.checked = next.checked;
                    }
                }
            });
        }
    }

    // --- collections --------------------------------------------------------------

    fn colls_json(&self) -> Value {
        to_json(&*self.colls.guard())
    }

    fn write_colls(&self, change: impl FnOnce(&mut Vec<Coll>)) -> Result<(), Fail> {
        let mut c = self.colls.guard();
        change(&mut c);
        self.files.save("collections", &*c).map_err(saving)
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    fn core() -> (Core, std::path::PathBuf) {
        // Tests run in parallel: each gets a folder of its own.
        static NEXT: std::sync::atomic::AtomicU32 = std::sync::atomic::AtomicU32::new(0);
        let n = NEXT.fetch_add(1, std::sync::atomic::Ordering::Relaxed);
        let dir = std::env::temp_dir().join(format!("booruhub-rpc-{}-{n}", std::process::id()));
        (Core::new(&dir, "test", None), dir)
    }

    fn ok(answer: String) -> Value {
        let v: Value = serde_json::from_str(&answer).unwrap();
        v.get("ok").cloned().unwrap_or_else(|| panic!("not ok: {answer}"))
    }

    #[test]
    fn a_watch_asks_newest_first() {
        let q = |query: &str| serde_json::from_value::<Saved>(json!({ "id": 1, "name": "q", "query": query })).unwrap();
        assert_eq!(Core::base(&q("fox order:score  solo"), "-rating:e"), "fox solo -rating:e");
        assert_eq!(Core::base(&q(""), ""), "");
    }

    #[test]
    fn nested_collections() {
        let (c, dir) = core();
        let add = || ok(c.call(r#"{"m":"coll_add","name":"Test"}"#));
        let a = add()[0]["id"].clone();
        let b = add()[1]["id"].clone();
        let nested = ok(c.call(&json!({"m":"coll_add","name":"child","parent":b}).to_string()));
        assert_eq!(nested[2]["parent"], b);
        let d = nested[2]["id"].clone();
        let set = |id: &Value, parent: &Value| c.call(&json!({"m":"coll_edit","id":id,"parent":parent}).to_string());
        ok(set(&b, &a));
        for invalid in [&d, &a, &json!(-1)] {
            assert_eq!(serde_json::from_str::<Value>(&set(&a, invalid)).unwrap()["err"]["kind"], "bad");
        }
        let list = ok(c.call(&json!({"m":"coll_remove","id":b}).to_string()));
        assert_eq!(list[1]["parent"], a);
        assert!(ok(set(&d, &json!(0)))[1]["parent"].is_null());
        let _ = std::fs::remove_dir_all(dir);
    }

    #[test]
    fn pool_collection_keeps_order_and_reuses_saved_copy() {
        let (c, dir) = core();
        let request = json!({"m":"coll_from_pool", "pool":"e621:42", "name":"Comic", "posts":[{"id":9},{"id":4},{"id":9},{"id":8}]}).to_string();
        let first = ok(c.call(&request));
        assert_eq!(first[0]["pool"], "e621:42");
        let ids: Vec<_> = first[0]["posts"].as_array().unwrap().iter().map(|p| p["id"].as_u64().unwrap()).collect();
        assert_eq!(ids, [9, 4, 8]);
        let again = Core::new(&dir, "test", None);
        assert_eq!(ok(again.call(&request)), first);
        let _ = std::fs::remove_dir_all(dir);
    }

    #[test]
    fn collections_live_on_disk() {
        let (c, dir) = core();
        let post = json!({ "id": 7, "rating": "s", "tags": { "general": ["fox"] } });
        let list = ok(c.call(&json!({ "m": "coll_add", "name": "Foxes", "post": post }).to_string()));
        let id = list[0]["id"].as_i64().unwrap();
        assert_eq!(list[0]["posts"][0]["id"], 7);
        let edited = ok(c.call(&json!({"m":"coll_edit","id":id,"name":" Forest ","pinned":true}).to_string()));
        assert_eq!(edited[0]["posts"], list[0]["posts"]);
        let list = ok(c.call(&json!({ "m": "coll_toggle", "id": id, "post": post }).to_string()));
        assert_eq!(list[0]["posts"].as_array().unwrap().len(), 0);

        // A second core over the same folder sees the same collection.
        let again = Core::new(&dir, "test", None);
        let loaded = ok(again.call(r#"{"m":"colls_list"}"#));
        assert_eq!(loaded[0]["name"], "Forest");
        assert_eq!(loaded[0]["pinned"], true);
        assert!(!serde_json::from_value::<Coll>(json!({"id":1,"name":"old"})).unwrap().pinned);
        let _ = std::fs::remove_dir_all(dir);
    }

    #[test]
    fn import_happens_once() {
        let (c, dir) = core();
        let one = json!([{ "id": 1, "name": "a", "query": "fox" }]);
        assert_eq!(ok(c.call(&json!({ "m": "saved_import", "list": one }).to_string()))[0]["query"], "fox");
        let two = json!([{ "id": 2, "name": "b", "query": "wolf" }]);
        assert_eq!(ok(c.call(&json!({ "m": "saved_import", "list": two }).to_string()))[0]["query"], "fox");
        let _ = std::fs::remove_dir_all(dir);
    }

    #[test]
    fn a_cancelled_call_answers_at_once() {
        let (c, dir) = core();
        let started = std::time::Instant::now();
        let answer = std::thread::scope(|s| {
            let call = s.spawn(|| c.call(r#"{"m":"sleep","ms":10000,"rid":42}"#));
            std::thread::sleep(std::time::Duration::from_millis(100));
            c.cancel(42);
            call.join().unwrap()
        });
        let v: Value = serde_json::from_str(&answer).unwrap();
        assert_eq!(v["err"]["kind"], "cancelled");
        assert!(started.elapsed() < std::time::Duration::from_secs(2));
        // A cancel that comes before its call still stops it.
        c.cancel(77);
        let v: Value = serde_json::from_str(&c.call(r#"{"m":"sleep","ms":10000,"rid":77}"#)).unwrap();
        assert_eq!(v["err"]["kind"], "cancelled");
        // A call without a rid, or one not cancelled, is unaffected.
        assert!(ok(c.call(r#"{"m":"sleep","ms":10,"rid":43}"#)).is_null());
        let _ = std::fs::remove_dir_all(dir);
    }

    #[test]
    fn errors_say_what_went_wrong() {
        let (c, dir) = core();
        let v: Value = serde_json::from_str(&c.call(r#"{"m":"nope"}"#)).unwrap();
        assert_eq!(v["err"]["kind"], "bad");
        let _ = std::fs::remove_dir_all(dir);
    }
}
