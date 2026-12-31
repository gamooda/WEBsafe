mod server;
mod storage;

use base64::engine::general_purpose::STANDARD;
use base64::Engine;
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
async fn get_preview(state: tauri::State<'_, Shared>) -> Result<Option<String>, String> {
    let runtime = state.runtime.lock().await;
    let Some(jpeg) = runtime.preview_jpeg.as_ref() else {
        return Ok(None);
    };
    let fresh = runtime.preview_updated
        .map(|time| time.elapsed().unwrap_or(std::time::Duration::from_secs(60)) <= std::time::Duration::from_secs(3))
        .unwrap_or(false);
    if !fresh {
        return Ok(None);
    }
    Ok(Some(STANDARD.encode(jpeg)))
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
async fn set_settings(segment_minutes: u32, retention_days: u32, max_gb: f64, state: tauri::State<'_, Shared>) -> Result<f64, String> {
    if ![1, 3, 5, 10].contains(&segment_minutes) || retention_days > 3650 || !max_gb.is_finite() || max_gb < 0.0 {
        return Err("Проверьте значения настроек".into());
    }
    let maximum = storage::maximum_archive_gb(&state.records_dir)
        .ok_or_else(|| "Не удалось определить свободное место на диске".to_string())?;
    let limited = max_gb.min(maximum);
    {
        let mut runtime = state.runtime.lock().await;
        runtime.segment_minutes = segment_minutes;
        runtime.retention_days = retention_days;
        runtime.max_gb = limited;
    }
    let _ = storage::cleanup(&state).await;
    Ok(limited)
}

#[tauri::command]
async fn open_records(state: tauri::State<'_, Shared>) -> Result<(), String> {
    storage::open_path(&state.records_dir)
}

#[tauri::command]
async fn open_recording(file_name: String, state: tauri::State<'_, Shared>) -> Result<(), String> {
    let path = storage::recording_path(&state.records_dir, &file_name)?;
    storage::open_path(&path)
}

#[tauri::command]
async fn delete_recording(file_name: String, state: tauri::State<'_, Shared>) -> Result<(), String> {
    let path = storage::recording_path(&state.records_dir, &file_name)?;
    std::fs::remove_file(&path).map_err(|error| error.to_string())?;
    Ok(())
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
                if server::start(state.clone()).await.is_ok() {
                    let _ = handle.emit("websafe-ready", ());
                }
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
            get_preview,
            set_quality,
            set_recording,
            set_settings,
            open_records,
            open_recording,
            delete_recording
        ])
        .run(tauri::generate_context!())
        .expect("WEBsafe failed to start");
}
