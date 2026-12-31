mod server;
mod storage;

use qrcode::render::svg;
use qrcode::QrCode;
use serde::Serialize;
use std::path::PathBuf;
use tauri::{Emitter, Manager};

#[derive(Clone)]
pub struct Shared {
    pub token: String,
    pub ip: String,
    pub records_dir: PathBuf,
    pub runtime: std::sync::Arc<tokio::sync::Mutex<server::RuntimeData>>,
}

#[derive(Serialize)]
struct PairInfo {
    ip: String,
    port: u16,
    token: String,
    payload: String,
    qr_svg: String,
}

#[tauri::command]
async fn get_pair_info(state: tauri::State<'_, Shared>) -> Result<PairInfo, String> {
    let port = state.runtime.lock().await.server_port;
    let payload = format!("WEBsafe://pair?ip={}&port={}&token={}", state.ip, port, state.token);
    let qr = QrCode::new(payload.as_bytes()).map_err(|e| e.to_string())?;
    let qr_svg = qr.render::<svg::Color>().min_dimensions(240, 240).build();
    Ok(PairInfo {
        ip: state.ip.clone(),
        port,
        token: state.token.clone(),
        payload,
        qr_svg,
    })
}

#[tauri::command]
async fn get_snapshot(state: tauri::State<'_, Shared>) -> Result<server::AppSnapshot, String> {
    server::snapshot(&state).await
}

#[tauri::command]
async fn set_quality(quality: String, state: tauri::State<'_, Shared>) -> Result<(), String> {
    if !["480p", "720p", "1080p"].contains(&quality.as_str()) {
        return Err("Недопустимое качество".into());
    }
    let mut runtime = state.runtime.lock().await;
    runtime.quality = quality;
    Ok(())
}

#[tauri::command]
async fn set_recording(enabled: bool, state: tauri::State<'_, Shared>) -> Result<(), String> {
    let mut runtime = state.runtime.lock().await;
    if enabled && !runtime.paired {
        return Err("Сначала подключите телефон".into());
    }
    if enabled && !runtime.online {
        return Err("Телефон не в сети".into());
    }
    runtime.desired_recording = enabled;
    Ok(())
}

#[tauri::command]
async fn set_settings(segment_minutes: u32, retention_days: u32, max_gb: u32, state: tauri::State<'_, Shared>) -> Result<(), String> {
    if ![1, 3, 5, 10].contains(&segment_minutes) || retention_days > 3650 || max_gb == 0 || max_gb > 100000 {
        return Err("Проверьте значения настроек".into());
    }
    let mut runtime = state.runtime.lock().await;
    runtime.segment_minutes = segment_minutes;
    runtime.retention_days = retention_days;
    runtime.max_gb = max_gb;
    Ok(())
}

#[tauri::command]
async fn open_records(state: tauri::State<'_, Shared>) -> Result<(), String> {
    storage::open_path(&state.records_dir)
}

#[tauri::command]
async fn open_recording(file_name: String, state: tauri::State<'_, Shared>) -> Result<(), String> {
    let safe_name = std::path::Path::new(&file_name)
        .file_name()
        .and_then(|name| name.to_str())
        .ok_or_else(|| "Некорректное имя файла".to_string())?;
    let mut found = None;
    if let Ok(dates) = std::fs::read_dir(&state.records_dir) {
        for date in dates.flatten() {
            if let Ok(entries) = std::fs::read_dir(date.path()) {
                for entry in entries.flatten() {
                    if entry.file_name().to_string_lossy() == safe_name {
                        found = Some(entry.path());
                        break;
                    }
                }
            }
        }
    }
    let path = found.ok_or_else(|| "Файл не найден".to_string())?;
    storage::open_path(&path)
}

fn create_records_dir() -> PathBuf {
    let executable = std::env::current_exe().ok();
    let base = executable
        .as_ref()
        .and_then(|path| path.parent())
        .map(PathBuf::from)
        .unwrap_or_else(|| std::env::current_dir().unwrap_or_else(|_| PathBuf::from(".")));
    let path = base.join("records");
    let _ = std::fs::create_dir_all(&path);
    path
}

fn main() {
    let token = uuid::Uuid::new_v4().simple().to_string();
    let ip = local_ip_address::local_ip()
        .map(|address| address.to_string())
        .unwrap_or_else(|_| "127.0.0.1".to_string());
    let records_dir = create_records_dir();
    let shared = Shared {
        token,
        ip,
        records_dir,
        runtime: std::sync::Arc::new(tokio::sync::Mutex::new(server::RuntimeData::default())),
    };

    tauri::Builder::default()
        .manage(shared)
        .setup(|app| {
            let handle = app.handle().clone();
            let state = app.state::<Shared>().inner().clone();
            tauri::async_runtime::spawn(async move {
                if let Err(error) = server::start(state.clone()).await {
                    eprintln!("{error}");
                }
                let _ = handle.emit("websafe-ready", ());
                loop {
                    tokio::time::sleep(std::time::Duration::from_secs(30)).await;
                    let _ = storage::cleanup(&state).await;
                }
            });
            Ok(())
        })
        .invoke_handler(tauri::generate_handler![
            get_pair_info,
            get_snapshot,
            set_quality,
            set_recording,
            set_settings,
            open_records,
            open_recording
        ])
        .run(tauri::generate_context!())
        .expect("WEBsafe failed to start");
}
