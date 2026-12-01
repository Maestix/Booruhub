//! Saved queries and collections, kept as JSON files in the app's folder.
//! Writes go to a temporary file first and replace the old one in one rename,
//! so a crash mid-write never leaves half a file.

use std::fs;
use std::io::Write;
use std::path::{Path, PathBuf};

use serde::Serialize;
use serde::de::DeserializeOwned;

pub struct Files {
    dir: PathBuf,
}

impl Files {
    pub fn new(dir: &Path) -> Self {
        let _ = fs::create_dir_all(dir);
        Self { dir: dir.to_owned() }
    }

    fn path(&self, name: &str) -> PathBuf {
        self.dir.join(format!("{name}.json"))
    }

    pub fn exists(&self, name: &str) -> bool {
        self.path(name).exists()
    }

    pub fn load<T: DeserializeOwned + Default>(&self, name: &str) -> T {
        fs::read(self.path(name)).ok().and_then(|b| serde_json::from_slice(&b).ok()).unwrap_or_default()
    }

    /// Written to a temporary file, flushed to the disk, then renamed over
    /// the old one: a phone that dies mid-write keeps the old list whole.
    pub fn save<T: Serialize>(&self, name: &str, value: &T) -> std::io::Result<()> {
        let bytes = serde_json::to_vec(value).map_err(std::io::Error::other)?;
        let tmp = self.dir.join(format!("{name}.json.tmp"));
        {
            let mut f = fs::File::create(&tmp)?;
            f.write_all(&bytes)?;
            f.sync_all()?;
        }
        fs::rename(&tmp, self.path(name))?;
        // The rename itself lives in the folder: flush that too, where it can be opened.
        if let Ok(d) = fs::File::open(&self.dir) {
            let _ = d.sync_all();
        }
        Ok(())
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn saves_and_loads() {
        let dir = std::env::temp_dir().join(format!("booruhub-store-{}", std::process::id()));
        let f = Files::new(&dir);
        assert!(!f.exists("x"));
        f.save("x", &vec![1, 2, 3]).unwrap();
        assert_eq!(f.load::<Vec<i32>>("x"), vec![1, 2, 3]);
        let _ = fs::remove_dir_all(dir);
    }
}
