//! The download queue: two files at a time, each growing in a ".part" file the
//! app names, resumed with a Range request after a pause. A big file comes in
//! a few pieces at once, each over its own connection: a CDN that holds one
//! connection to a few hundred KB/s gives each piece as much. The app polls
//! [`Downloads::status`] while something runs and, once a file is done, moves
//! it into the phone's gallery (that part is Android's).

use crate::sync::Unpoisoned;
use std::collections::HashMap;
use std::path::PathBuf;
use std::sync::{Arc, Mutex};
use std::time::Instant;

use serde::Serialize;
use tokio::io::{AsyncSeekExt, AsyncWriteExt};
use tokio::sync::Semaphore;
use tokio::task::AbortHandle;

use crate::e621::{Client, Error};

/// How many files download at once.
const PARALLEL: usize = 2;

/// Files from this size on come in [`PIECES`] pieces at once.
const SPLIT_FROM: u64 = 8 * 1024 * 1024;
const PIECES: u64 = 4;

/// How often (in bytes of a piece) the pieces' progress is written down.
const NOTE_EVERY: u64 = 1024 * 1024;

#[derive(Debug, Clone, Serialize)]
pub struct Status {
    pub id: u64,
    /// queued, running, paused, done or failed.
    pub state: &'static str,
    pub done: u64,
    pub total: u64,
    /// Bytes a second, over the last half second.
    pub speed: u64,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub error: Option<String>,
}

struct Job {
    status: Arc<Mutex<Status>>,
    task: Option<AbortHandle>,
}

pub struct Downloads {
    jobs: Mutex<HashMap<u64, Job>>,
    slots: Arc<Semaphore>,
}

impl Default for Downloads {
    fn default() -> Self {
        Self { jobs: Mutex::new(HashMap::new()), slots: Arc::new(Semaphore::new(PARALLEL)) }
    }
}

impl Downloads {
    /// Starts (or resumes) a file. Must be called inside the core's runtime.
    pub fn start(&self, client: Arc<Client>, id: u64, url: String, part: PathBuf) {
        let mut jobs = self.jobs.guard();
        if let Some(job) = jobs.get(&id)
            && matches!(job.status.guard().state, "queued" | "running" | "done")
        {
            return;
        }
        let status = Arc::new(Mutex::new(Status { id, state: "queued", done: 0, total: 0, speed: 0, error: None }));
        let slots = self.slots.clone();
        let st = status.clone();
        let task = tokio::spawn(async move {
            let Ok(_slot) = slots.acquire_owned().await else { return };
            st.guard().state = "running";
            let result = fetch(&client, &st, &url, &part).await;
            let mut s = st.guard();
            s.speed = 0;
            match result {
                Ok(()) => s.state = "done",
                Err(e) => {
                    s.state = "failed";
                    s.error = Some(match e {
                        Error::Api(m) | Error::Net(m) => m,
                        Error::Cloudflare(_) => e.to_string(),
                    });
                }
            }
        });
        jobs.insert(id, Job { status, task: Some(task.abort_handle()) });
    }

    /// Stops a file where it is; its ".part" stays for a resume.
    pub fn pause(&self, id: u64) {
        if let Some(job) = self.jobs.guard().get_mut(&id) {
            if let Some(t) = job.task.take() {
                t.abort();
            }
            let mut s = job.status.guard();
            if matches!(s.state, "queued" | "running") {
                s.state = "paused";
                s.speed = 0;
            }
        }
    }

    /// Forgets a file; with `delete`, its ".part" goes too.
    pub fn remove(&self, id: u64, part: Option<PathBuf>) {
        if let Some(job) = self.jobs.guard().remove(&id)
            && let Some(t) = job.task
        {
            t.abort();
        }
        if let Some(p) = part {
            let _ = std::fs::remove_file(plan_path(&p));
            let _ = std::fs::remove_file(p);
        }
    }

    pub fn status(&self) -> Vec<Status> {
        self.jobs.guard().values().map(|j| j.status.guard().clone()).collect()
    }
}

async fn fetch(client: &Client, st: &Mutex<Status>, url: &str, part: &PathBuf) -> Result<(), Error> {
    if let Some(dir) = part.parent() {
        let _ = tokio::fs::create_dir_all(dir).await;
    }
    let host = reqwest::Url::parse(url).ok().and_then(|u| u.host_str().map(str::to_owned)).unwrap_or_default();
    let site = crate::boorus::name_for_host(&host).to_owned();
    let plan = plan_path(part);
    // A file that was coming in pieces goes on in them.
    let mut have = tokio::fs::metadata(part).await.map(|m| m.len()).unwrap_or(0);
    match tokio::fs::read(&plan).await {
        Ok(bytes) => {
            if let Ok(text) = std::str::from_utf8(&bytes)
                && let Some(pieces) = parse_plan(text, have)
            {
                return in_pieces(client, st, url, part, &site, pieces, None).await;
            }
            // A preallocated part has its final length even when most bytes
            // are missing. A torn plan cannot be resumed as a linear download.
            have = 0;
        }
        Err(e) if e.kind() == std::io::ErrorKind::NotFound => {}
        Err(e) => return Err(Error::Net(format!("файл: {e}"))),
    }
    let net = |e: reqwest::Error| Error::net(&site, e);
    // Asked as a range even from the start: a 206 says the server can send
    // pieces, which a big file then comes in.
    let mut req = client.file(url, have);
    if have == 0 {
        req = req.header(reqwest::header::RANGE, "bytes=0-");
    }
    let mut resp = req.send().await.map_err(net)?;
    if crate::e621::is_challenge(&resp) {
        // Only e621's files go with the WebView's pass; another site's CDN
        // asking for a check is something to wait out.
        return Err(if site == "e621" {
            Error::Cloudflare("e621")
        } else {
            Error::Api(format!("{site}: Cloudflare не отдаёт файл — попробуйте позже"))
        });
    }
    let code = resp.status().as_u16();
    // The ".part" holds the whole file already (the app was stopped as it
    // finished): nothing is left to send, which the server says with 416.
    if code == 416 && have > 0 && resp.headers().get(reqwest::header::CONTENT_RANGE).is_some_and(|v| v == format!("bytes */{have}").as_str()) {
        let mut s = st.guard();
        s.done = have;
        s.total = have;
        return Ok(());
    }
    if code == 429 {
        return Err(Error::Api("ошибка 429 · лимит запросов".into()));
    }
    if !resp.status().is_success() {
        return Err(Error::Api(format!("ошибка {code}")));
    }
    // 206: the server picked up where the ".part" ends; 200: it sends it all.
    let resumed = code == 206 && have > 0;
    let start = if resumed { have } else { 0 };
    let len = resp.content_length().unwrap_or(0);
    if code == 206 && have == 0 && len >= SPLIT_FROM {
        let step = len.div_ceil(PIECES);
        let pieces: Vec<Piece> =
            (0..PIECES).map(|i| Piece { start: i * step, end: ((i + 1) * step).min(len), pos: i * step }).filter(|p| p.start < p.end).collect();
        let file = tokio::fs::File::create(part).await.map_err(|e| Error::Net(format!("файл: {e}")))?;
        write_plan(&plan, &pieces).await?;
        file.set_len(len).await.map_err(|e| Error::Net(format!("файл: {e}")))?;
        drop(file);
        return in_pieces(client, st, url, part, &site, pieces, Some(resp)).await;
    }
    {
        let mut s = st.guard();
        s.done = start;
        s.total = start + resp.content_length().unwrap_or(0);
    }
    let mut out = tokio::fs::OpenOptions::new()
        .create(true)
        .write(true)
        .append(resumed)
        .truncate(!resumed)
        .open(part)
        .await
        .map_err(|e| Error::Net(format!("файл: {e}")))?;
    if !resumed {
        let _ = tokio::fs::remove_file(&plan).await;
    }
    let mut window = (Instant::now(), 0u64);
    while let Some(chunk) = resp.chunk().await.map_err(net)? {
        out.write_all(&chunk).await.map_err(|e| Error::Net(format!("запись: {e}")))?;
        let mut s = st.guard();
        s.done += chunk.len() as u64;
        window.1 += chunk.len() as u64;
        let dt = window.0.elapsed();
        if dt.as_millis() >= 500 {
            s.speed = (window.1 as f64 / dt.as_secs_f64()) as u64;
            window = (Instant::now(), 0);
        }
    }
    out.flush().await.map_err(|e| Error::Net(format!("запись: {e}")))?;
    let mut s = st.guard();
    if s.total < s.done {
        s.total = s.done;
    }
    Ok(())
}

/// One piece of a file: bytes `start..end`, of which those before `pos` are in.
#[derive(Debug, Clone, Copy, PartialEq)]
struct Piece {
    start: u64,
    end: u64,
    pos: u64,
}

/// Where a file coming in pieces notes how far each one got: "x.part.pieces".
fn plan_path(part: &std::path::Path) -> PathBuf {
    let mut p = part.as_os_str().to_owned();
    p.push(".pieces");
    PathBuf::from(p)
}

fn parse_plan(text: &str, length: u64) -> Option<Vec<Piece>> {
    let pieces: Option<Vec<Piece>> = text
        .lines()
        .filter(|l| !l.trim().is_empty())
        .map(|l| {
            let mut n = l.split_whitespace().map(|w| w.parse::<u64>().ok());
            let (start, end, pos) = (n.next()??, n.next()??, n.next()??);
            (start < end && start <= pos && pos <= end && n.next().is_none()).then_some(Piece { start, end, pos })
        })
        .collect();
    let pieces = pieces?;
    (pieces.first()?.start == 0 && pieces.last()?.end == length && pieces.windows(2).all(|p| p[0].end == p[1].start)).then_some(pieces)
}

fn plan_text(pieces: &[Piece]) -> String {
    pieces.iter().map(|p| format!("{} {} {}\n", p.start, p.end, p.pos)).collect()
}

async fn write_plan(plan: &std::path::Path, pieces: &[Piece]) -> Result<(), Error> {
    let temp = plan.with_extension("pieces.tmp");
    tokio::fs::write(&temp, plan_text(pieces)).await.map_err(|e| Error::Net(format!("запись: {e}")))?;
    tokio::fs::rename(temp, plan).await.map_err(|e| Error::Net(format!("запись: {e}")))
}

/// Brings the pieces still short in, all at once, each written at its place
/// in the ".part" (made full size beforehand). `first` is a response already
/// sending the file from its start: the first piece reads from it.
async fn in_pieces(
    client: &Client,
    st: &Mutex<Status>,
    url: &str,
    part: &PathBuf,
    site: &str,
    pieces: Vec<Piece>,
    first: Option<reqwest::Response>,
) -> Result<(), Error> {
    {
        let mut s = st.guard();
        s.done = pieces.iter().map(|p| p.pos - p.start).sum();
        s.total = pieces.iter().map(|p| p.end).max().unwrap_or(0);
    }
    let plan = plan_path(part);
    let shared = tokio::sync::Mutex::new(pieces.clone());
    let window = Mutex::new((Instant::now(), 0u64));
    let mut first = first;
    let mut work = Vec::new();
    for (i, piece) in pieces.into_iter().enumerate() {
        if piece.pos >= piece.end {
            continue;
        }
        let given = if piece.pos == 0 { first.take() } else { None };
        let (shared, window, plan) = (&shared, &window, &plan);
        work.push(async move {
            let net = |e: reqwest::Error| Error::net(site, e);
            let mut resp = match given {
                Some(r) => r,
                None => {
                    // `file` adds no Range from 0: this piece's bounded one is the only one.
                    let r = client.file(url, 0).header(reqwest::header::RANGE, format!("bytes={}-{}", piece.pos, piece.end - 1)).send().await.map_err(net)?;
                    if r.status().as_u16() != 206 {
                        return Err(Error::Api(format!("{site}: сервер не отдаёт файл по частям (ошибка {})", r.status().as_u16())));
                    }
                    r
                }
            };
            let mut out = tokio::fs::OpenOptions::new().write(true).open(part).await.map_err(|e| Error::Net(format!("файл: {e}")))?;
            out.seek(std::io::SeekFrom::Start(piece.pos)).await.map_err(|e| Error::Net(format!("файл: {e}")))?;
            let mut pos = piece.pos;
            let mut noted = pos;
            while pos < piece.end {
                let Some(chunk) = resp.chunk().await.map_err(net)? else { break };
                // The first piece rides a response sending the whole file: only its share is kept.
                let take = chunk.len().min((piece.end - pos) as usize);
                out.write_all(&chunk[..take]).await.map_err(|e| Error::Net(format!("запись: {e}")))?;
                pos += take as u64;
                {
                    let mut s = st.guard();
                    s.done += take as u64;
                    let mut w = window.guard();
                    w.1 += take as u64;
                    let dt = w.0.elapsed();
                    if dt.as_millis() >= 500 {
                        s.speed = (w.1 as f64 / dt.as_secs_f64()) as u64;
                        *w = (Instant::now(), 0);
                    }
                }
                if pos - noted >= NOTE_EVERY || pos >= piece.end {
                    out.flush().await.map_err(|e| Error::Net(format!("запись: {e}")))?;
                    noted = pos;
                    let mut all = shared.lock().await;
                    all[i].pos = pos;
                    write_plan(plan, &all).await?;
                }
            }
            if pos < piece.end {
                return Err(Error::Net(format!("{site}: соединение оборвалось")));
            }
            Ok(())
        });
    }
    futures_util::future::try_join_all(work).await?;
    let _ = tokio::fs::remove_file(&plan).await;
    Ok(())
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn plan_round_trips() {
        let pieces = vec![Piece { start: 0, end: 10, pos: 4 }, Piece { start: 10, end: 20, pos: 20 }];
        assert_eq!(parse_plan(&plan_text(&pieces), 20), Some(pieces));
        // A torn or nonsensical note is no plan: the file starts over.
        for text in ["0 10\n", "5 10 2\n", "", "0 10 10\n", "0 10 10\n11 20 20", "0 10 10\n9 20 10", "0 20 21", "0 20 10 2"] {
            assert_eq!(parse_plan(text, 20), None);
        }
        assert_eq!(plan_path(std::path::Path::new("/d/a.mp4.part")), PathBuf::from("/d/a.mp4.part.pieces"));
    }
}
