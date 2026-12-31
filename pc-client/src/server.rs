use crate::storage;
use crate::Shared;
use axum::body::Bytes;
use axum::extract::{DefaultBodyLimit, Query, State};
use axum::http::StatusCode;
use axum::routing::{get, post};
use axum::{Json, Router};
use chrono::Local;
use serde::{Deserialize, Serialize};
use sha2::{Digest, Sha256};
use std::net::{Ipv4Addr, SocketAddr};
use std::time::{Duration, SystemTime};
use tokio::net::TcpListener;

pub struct RuntimeData {
    pub paired: bool,
    pub online: bool,
    pub last_seen: Option<SystemTime>,
    pub device_name: String,
    pub battery: Option<u8>,
    pub temperature: Option<f32>,
    pub free_bytes: Option<u64>,
    pub phone_quality: String,
    pub phone_recording: bool,
    pub desired_recording: bool,
    pub quality: String,
    pub segment_minutes: u32,
    pub retention_days: u32,
    pub max_gb: f64,
    pub server_port: u16,
    pub preview_jpeg: Option<Vec<u8>>,
    pub preview_updated: Option<SystemTime>,
}

impl Default for RuntimeData {
    fn default() -> Self {
        Self {
            paired: false,
            online: false,
            last_seen: None,
            device_name: String::new(),
            battery: None,
            temperature: None,
            free_bytes: None,
            phone_quality: "480p".into(),
            phone_recording: false,
            desired_recording: false,
            quality: "480p".into(),
            segment_minutes: 5,
            retention_days: 30,
            max_gb: 100.0,
            server_port: 0,
            preview_jpeg: None,
            preview_updated: None,
        }
    }
}

#[derive(Serialize)]
pub struct AppSnapshot {
    pub paired: bool,
    pub online: bool,
    pub device_name: String,
    pub battery: Option<u8>,
    pub temperature: Option<f32>,
    pub free_bytes: Option<u64>,
    pub phone_quality: String,
    pub phone_recording: bool,
    pub desired_recording: bool,
    pub quality: String,
    pub segment_minutes: u32,
    pub retention_days: u32,
    pub max_gb: f64,
    pub disk_free_bytes: u64,
    pub max_archive_gb: Option<f64>,
    pub records: Vec<RecordEntry>,
    pub server_ready: bool,
    pub address: String,
    pub port: u16,
}

#[derive(Serialize)]
pub struct RecordEntry {
    pub name: String,
    pub date: String,
    pub bytes: u64,
}

#[derive(Deserialize)]
struct PairRequest {
    token: String,
    device_name: String,
}

#[derive(Deserialize)]
struct HeartbeatRequest {
    token: String,
    battery: u8,
    temperature: f32,
    free_bytes: u64,
    quality: String,
    recording: bool,
}

#[derive(Deserialize)]
struct RecordingRequest {
    token: String,
    recording: bool,
}

#[derive(Deserialize)]
struct QualityRequest {
    token: String,
    quality: String,
}

#[derive(Deserialize)]
struct UploadQuery {
    token: String,
    name: String,
    sha256: String,
    size: u64,
}

#[derive(Deserialize)]
struct PreviewQuery {
    token: String,
}

#[derive(Serialize)]
pub struct HeartbeatResponse {
    ready: bool,
    desired_recording: bool,
    quality: String,
    segment_minutes: u32,
}

async fn pair(State(state): State<Shared>, Json(payload): Json<PairRequest>) -> (StatusCode, Json<serde_json::Value>) {
    if payload.token != state.token {
        return (StatusCode::UNAUTHORIZED, Json(serde_json::json!({"error":"Неверный токен"})));
    }
    let mut runtime = state.runtime.lock().await;
    runtime.paired = true;
    runtime.online = true;
    runtime.device_name = payload.device_name.chars().take(64).collect();
    runtime.last_seen = Some(SystemTime::now());
    (StatusCode::OK, Json(serde_json::json!({"ready":true,"message":"WEBsafe подключён"})))
}

async fn heartbeat(State(state): State<Shared>, Json(payload): Json<HeartbeatRequest>) -> (StatusCode, Json<HeartbeatResponse>) {
    let mut runtime = state.runtime.lock().await;
    if payload.token != state.token || !runtime.paired {
        return (StatusCode::UNAUTHORIZED, Json(HeartbeatResponse {
            ready: false,
            desired_recording: false,
            quality: "480p".into(),
            segment_minutes: 5,
        }));
    }
    runtime.online = true;
    runtime.last_seen = Some(SystemTime::now());
    runtime.battery = Some(payload.battery.min(100));
    runtime.temperature = Some(payload.temperature);
    runtime.free_bytes = Some(payload.free_bytes);
    runtime.phone_quality = payload.quality;
    runtime.phone_recording = payload.recording;
    (StatusCode::OK, Json(HeartbeatResponse {
        ready: true,
        desired_recording: runtime.desired_recording,
        quality: runtime.quality.clone(),
        segment_minutes: runtime.segment_minutes,
    }))
}

async fn set_recording(State(state): State<Shared>, Json(payload): Json<RecordingRequest>) -> (StatusCode, Json<serde_json::Value>) {
    let mut runtime = state.runtime.lock().await;
    if payload.token != state.token || !runtime.paired || !runtime.online {
        return (StatusCode::UNAUTHORIZED, Json(serde_json::json!({"error":"Нет авторизованного соединения"})));
    }
    runtime.desired_recording = payload.recording;
    (StatusCode::OK, Json(serde_json::json!({"saved":true})))
}

async fn set_quality(State(state): State<Shared>, Json(payload): Json<QualityRequest>) -> (StatusCode, Json<serde_json::Value>) {
    if payload.token != state.token || !runtime_is_online(&state).await || !["480p", "720p", "1080p"].contains(&payload.quality.as_str()) {
        return (StatusCode::UNAUTHORIZED, Json(serde_json::json!({"error":"Нет авторизованного соединения или недопустимое качество"})));
    }
    let mut runtime = state.runtime.lock().await;
    runtime.quality = payload.quality;
    (StatusCode::OK, Json(serde_json::json!({"saved":true})))
}

async fn runtime_is_online(state: &Shared) -> bool {
    let runtime = state.runtime.lock().await;
    runtime.paired && runtime.last_seen
        .map(|seen| seen.elapsed().unwrap_or(Duration::from_secs(60)) <= Duration::from_secs(10))
        .unwrap_or(false)
}

async fn preview(State(state): State<Shared>, Query(query): Query<PreviewQuery>, body: Bytes) -> StatusCode {
    if query.token != state.token || body.len() < 4 || body.len() > 512 * 1024 {
        return StatusCode::UNAUTHORIZED;
    }
    if body[0] != 0xff || body[1] != 0xd8 {
        return StatusCode::BAD_REQUEST;
    }
    let mut runtime = state.runtime.lock().await;
    if !runtime.paired || !runtime.online {
        return StatusCode::UNAUTHORIZED;
    }
    runtime.preview_jpeg = Some(body.to_vec());
    runtime.preview_updated = Some(SystemTime::now());
    StatusCode::OK
}

async fn upload(State(state): State<Shared>, Query(query): Query<UploadQuery>, body: Bytes) -> (StatusCode, Json<serde_json::Value>) {
    if query.token != state.token {
        return (StatusCode::UNAUTHORIZED, Json(serde_json::json!({"error":"Неверный токен"})));
    }
    if body.len() as u64 != query.size || body.is_empty() {
        return (StatusCode::BAD_REQUEST, Json(serde_json::json!({"error":"Размер файла не совпадает"})));
    }
    let digest = hex::encode(Sha256::digest(&body));
    if !digest.eq_ignore_ascii_case(&query.sha256) {
        return (StatusCode::BAD_REQUEST, Json(serde_json::json!({"error":"Контрольная сумма не совпадает"})));
    }
    if !storage::ensure_capacity(&state, body.len() as u64).await {
        return (StatusCode::INSUFFICIENT_STORAGE, Json(serde_json::json!({"error":"Недостаточно места на диске с учётом системного резерва"})));
    }
    let safe_name = std::path::Path::new(&query.name)
        .file_name()
        .and_then(|name| name.to_str())
        .filter(|name| name.ends_with(".mp4"))
        .unwrap_or("segment.mp4");
    let day = Local::now().format("%Y-%m-%d").to_string();
    let directory = state.records_dir.join(day);
    if let Err(error) = tokio::fs::create_dir_all(&directory).await {
        return (StatusCode::INTERNAL_SERVER_ERROR, Json(serde_json::json!({"error":error.to_string()})));
    }
    let final_path = directory.join(safe_name);
    let temporary = directory.join(format!("{safe_name}.part"));
    if let Err(error) = tokio::fs::write(&temporary, &body).await {
        return (StatusCode::INTERNAL_SERVER_ERROR, Json(serde_json::json!({"error":error.to_string()})));
    }
    if let Err(error) = tokio::fs::rename(&temporary, &final_path).await {
        let _ = tokio::fs::remove_file(&temporary).await;
        return (StatusCode::INTERNAL_SERVER_ERROR, Json(serde_json::json!({"error":error.to_string()})));
    }
    let _ = storage::cleanup(&state).await;
    (StatusCode::OK, Json(serde_json::json!({"saved":true,"name":safe_name,"sha256":digest})))
}

async fn status() -> &'static str {
    "WEBsafe"
}

pub async fn start(state: Shared) -> Result<(), String> {
    let socket = std::net::TcpListener::bind(SocketAddr::from((Ipv4Addr::UNSPECIFIED, 0)))
        .map_err(|error| error.to_string())?;
    let port = socket.local_addr().map_err(|error| error.to_string())?.port();
    socket.set_nonblocking(true).map_err(|error| error.to_string())?;
    let listener = TcpListener::from_std(socket).map_err(|error| error.to_string())?;
    let router = Router::new()
        .route("/", get(status))
        .route("/api/pair", post(pair))
        .route("/api/heartbeat", post(heartbeat))
        .route("/api/recording", post(set_recording))
        .route("/api/quality", post(set_quality))
        .route("/api/preview", post(preview))
        .route("/api/upload", post(upload))
        .layer(DefaultBodyLimit::max(1024 * 1024 * 1024))
        .with_state(state.clone());
    {
        let mut runtime = state.runtime.lock().await;
        runtime.server_port = port;
        runtime.online = false;
    }
    storage::enforce_limit(&state).await;
    let state_for_monitor = state.clone();
    tokio::spawn(async move {
        let _ = axum::serve(listener, router).await;
    });
    tokio::spawn(async move {
        loop {
            tokio::time::sleep(Duration::from_secs(3)).await;
            let mut runtime = state_for_monitor.runtime.lock().await;
            let online = runtime.last_seen
                .map(|seen| seen.elapsed().unwrap_or(Duration::from_secs(60)) <= Duration::from_secs(10))
                .unwrap_or(false);
            runtime.online = online;
            if !online {
                runtime.phone_recording = false;
            }
        }
    });
    Ok(())
}

pub async fn snapshot(state: &Shared) -> Result<AppSnapshot, String> {
    let disk_free_bytes = storage::free_space(&state.records_dir);
    let mut runtime = state.runtime.lock().await;
    let max_archive_gb = storage::maximum_archive_gb(&state.records_dir);
    if let Some(maximum) = max_archive_gb {
        if runtime.max_gb > maximum {
            runtime.max_gb = maximum;
        }
    }
    let online = runtime.last_seen
        .map(|seen| seen.elapsed().unwrap_or(Duration::from_secs(60)) <= Duration::from_secs(10))
        .unwrap_or(false);
    runtime.online = online;
    let mut records = Vec::new();
    if let Ok(days) = std::fs::read_dir(&state.records_dir) {
        for day in days.flatten() {
            let date = day.file_name().to_string_lossy().to_string();
            if let Ok(entries) = std::fs::read_dir(day.path()) {
                for entry in entries.flatten() {
                    if let Ok(metadata) = entry.metadata() {
                        if metadata.is_file() {
                            records.push(RecordEntry {
                                name: entry.file_name().to_string_lossy().to_string(),
                                date: date.clone(),
                                bytes: metadata.len(),
                            });
                        }
                    }
                }
            }
        }
    }
    records.sort_by(|a, b| b.date.cmp(&a.date).then_with(|| b.name.cmp(&a.name)));
    records.truncate(30);
    let port = runtime.server_port;
    Ok(AppSnapshot {
        paired: runtime.paired,
        online,
        device_name: runtime.device_name.clone(),
        battery: runtime.battery,
        temperature: runtime.temperature,
        free_bytes: runtime.free_bytes,
        phone_quality: runtime.phone_quality.clone(),
        phone_recording: runtime.phone_recording,
        desired_recording: runtime.desired_recording,
        quality: runtime.quality.clone(),
        segment_minutes: runtime.segment_minutes,
        retention_days: runtime.retention_days,
        max_gb: runtime.max_gb,
        disk_free_bytes,
        max_archive_gb,
        records,
        server_ready: port > 0 && state.ip != "127.0.0.1",
        address: state.ip.clone(),
        port,
    })
}
