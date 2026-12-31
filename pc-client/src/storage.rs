use crate::Shared;
use chrono::{Duration as ChronoDuration, Utc};
use std::path::{Path, PathBuf};

const GIGABYTE: u64 = 1024 * 1024 * 1024;
const SYSTEM_RESERVE: u64 = 2 * GIGABYTE;

pub fn free_space(path: &Path) -> u64 {
    fs2::available_space(path).unwrap_or(0)
}

fn archive_usage(path: &Path) -> u64 {
    let mut total = 0u64;
    if let Ok(days) = std::fs::read_dir(path) {
        for day in days.flatten() {
            if let Ok(entries) = std::fs::read_dir(day.path()) {
                for entry in entries.flatten() {
                    if let Ok(metadata) = entry.metadata() {
                        if metadata.is_file() {
                            total = total.saturating_add(metadata.len());
                        }
                    }
                }
            }
        }
    }
    total
}

pub fn maximum_archive_gb(path: &Path) -> Option<f64> {
    let free = fs2::available_space(path).ok()?;
    let possible_total = free.saturating_add(archive_usage(path)).saturating_sub(SYSTEM_RESERVE);
    Some((possible_total / (GIGABYTE / 10)) as f64 / 10.0)
}

pub async fn enforce_limit(state: &Shared) {
    if let Some(maximum) = maximum_archive_gb(&state.records_dir) {
        let mut runtime = state.runtime.lock().await;
        if !runtime.max_gb.is_finite() || runtime.max_gb > maximum {
            runtime.max_gb = maximum;
        }
    }
}

pub async fn ensure_capacity(state: &Shared, incoming: u64) -> bool {
    if fs2::available_space(&state.records_dir).is_err() {
        return false;
    }
    let _ = cleanup(state).await;
    let max_gb = {
        let runtime = state.runtime.lock().await;
        runtime.max_gb
    };
    let limit = (max_gb.max(0.0) * GIGABYTE as f64) as u64;
    let total = archive_usage(&state.records_dir);
    incoming <= limit.saturating_sub(total)
}

pub async fn cleanup(state: &Shared) -> Result<(), String> {
    enforce_limit(state).await;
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
    let limit = (max_gb.max(0.0) * GIGABYTE as f64) as u64;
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

pub fn recording_path(root: &Path, file_name: &str) -> Result<PathBuf, String> {
    let safe_name = Path::new(file_name)
        .file_name()
        .and_then(|name| name.to_str())
        .filter(|name| name.ends_with(".mp4"))
        .ok_or_else(|| "Некорректное имя файла".to_string())?;
    if let Ok(days) = std::fs::read_dir(root) {
        for day in days.flatten() {
            if let Ok(entries) = std::fs::read_dir(day.path()) {
                for entry in entries.flatten() {
                    if entry.file_name().to_string_lossy() == safe_name {
                        return Ok(entry.path());
                    }
                }
            }
        }
    }
    Err("Файл не найден".into())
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
