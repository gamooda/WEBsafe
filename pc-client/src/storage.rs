use crate::Shared;
use chrono::{Duration as ChronoDuration, Utc};
use std::path::{Path, PathBuf};

pub async fn cleanup(state: &Shared) -> Result<(), String> {
    let (days, max_gb) = {
        let runtime = state.runtime.lock().await;
        (runtime.retention_days, runtime.max_gb)
    };
    let root = state.records_dir.clone();
    if !root.exists() {
        return Ok(());
    }
    let cutoff = Utc::now() - ChronoDuration::days(days as i64);
    let mut files: Vec<(PathBuf, u64, std::time::SystemTime)> = Vec::new();
    let mut total = 0u64;
    if let Ok(dates) = std::fs::read_dir(&root) {
        for date in dates.flatten() {
            if let Ok(entries) = std::fs::read_dir(date.path()) {
                for entry in entries.flatten() {
                    if let Ok(metadata) = entry.metadata() {
                        if metadata.is_file() {
                            let modified = metadata.modified().unwrap_or(std::time::SystemTime::UNIX_EPOCH);
                            total = total.saturating_add(metadata.len());
                            files.push((entry.path(), metadata.len(), modified));
                        }
                    }
                }
            }
        }
    }
    let limit = (max_gb as u64).saturating_mul(1024 * 1024 * 1024);
    files.sort_by_key(|item| item.2);
    for (path, size, modified) in files {
        let old = days > 0 && chrono::DateTime::<Utc>::from(modified) < cutoff;
        if old || total > limit {
            let _ = std::fs::remove_file(path);
            total = total.saturating_sub(size);
        }
    }
    if let Ok(dates) = std::fs::read_dir(&root) {
        for date in dates.flatten() {
            if date.path().is_dir() {
                let empty = std::fs::read_dir(date.path())
                    .map(|mut entries| entries.next().is_none())
                    .unwrap_or(false);
                if empty {
                    let _ = std::fs::remove_dir(date.path());
                }
            }
        }
    }
    Ok(())
}

pub fn open_path(path: &Path) -> Result<(), String> {
    #[cfg(target_os = "windows")]
    {
        std::process::Command::new("explorer.exe")
            .arg(path)
            .spawn()
            .map_err(|error| error.to_string())?;
        Ok(())
    }
    #[cfg(not(target_os = "windows"))]
    {
        let _ = path;
        Err("Доступно только в Windows".into())
    }
}
