mod admin;
mod admin_ui;
mod auth;
mod error;
mod forum;
mod handlers;
mod log;
mod repo;
mod stickers;
mod ws;

use std::collections::HashMap;
use std::net::SocketAddr;
use std::path::{Path, PathBuf};
use std::sync::{Arc, Mutex};
use std::time::Duration;

use axum::extract::Request;
use axum::http::{header, HeaderValue, Method, StatusCode};
use axum::middleware::Next;
use axum::response::Response;
use axum::routing::{delete, get, patch, post, put};
use axum::Router;
use rusqlite::Connection;
use serde_json::Value;
use std::time::Instant;
use tokio::sync::broadcast;
use tower_http::cors::{Any, CorsLayer};

#[derive(Clone, Debug)]
pub struct Event {
    pub to: Vec<i64>,
    pub payload: String,
}

#[derive(Clone)]
pub struct AppState {
    pub db: Arc<Mutex<Connection>>,
    pub events_db: Arc<Mutex<Connection>>,
    pub tx: broadcast::Sender<Event>,
    pub secret: Arc<String>,
    pub upload_dir: Arc<PathBuf>,
    pub invite_code: Arc<String>,
    /// Number of live WebSocket connections per authenticated user.
    pub online: Arc<Mutex<HashMap<i64, usize>>>,
}

impl AppState {
    pub fn emit(&self, to: Vec<i64>, payload: Value) {
        let typ = payload.get("type").and_then(Value::as_str).unwrap_or("");
        // Ephemeral signals are only meaningful while a socket is connected.
        // Everything else goes through the per-user PTS log so it can be replayed.
        if matches!(typ, "presence" | "typing" | "hello" | "pong" | "error" | "session.revoked" | "device.revoked") {
            let _ = self.tx.send(Event { to, payload: payload.to_string() });
            return;
        }
        if let Err(e) = self.emit_durable(to.clone(), &payload) {
            log::error("SYNC", format!("persist update failed: {e}; broadcasting without pts"));
            let _ = self.tx.send(Event { to, payload: payload.to_string() });
        }
    }

    fn emit_durable(&self, to: Vec<i64>, payload: &Value) -> rusqlite::Result<()> {
        let recipients: std::collections::BTreeSet<i64> = to.into_iter().filter(|uid| *uid > 0).collect();
        if recipients.is_empty() {
            return Ok(());
        }
        let mut pending = Vec::with_capacity(recipients.len());
        {
            let mut conn = self.events_db.lock().unwrap();
            let tx = conn.transaction()?;
            let now = repo::now_ms();
            let base = payload.to_string();
            for uid in recipients {
                let current = repo::ensure_sync_state(&tx, uid)?;
                let pts = current + 1;
                tx.execute(
                    "UPDATE user_sync_state SET pts = ?1 WHERE user_id = ?2",
                    rusqlite::params![pts, uid],
                )?;
                tx.execute(
                    "INSERT INTO user_updates (user_id, pts, payload, created_at) VALUES (?1, ?2, ?3, ?4)",
                    rusqlite::params![uid, pts, base, now],
                )?;
                pending.push((uid, pts));
            }
            tx.commit()?;
        }
        // Only publish after the durable rows are committed.
        for (uid, pts) in pending {
            if let Some(obj) = payload.as_object() {
                let mut stamped = obj.clone();
                stamped.insert("pts".into(), Value::from(pts));
                let _ = self.tx.send(Event { to: vec![uid], payload: Value::Object(stamped).to_string() });
            }
        }
        Ok(())
    }
}

async fn log_http(req: Request, next: Next) -> Response {
    let method = req.method().clone();
    let path = req.uri().path().to_string();
    let client = req
        .headers()
        .get("x-forwarded-for")
        .or_else(|| req.headers().get("x-real-ip"))
        .and_then(|v| v.to_str().ok())
        .map(|s| s.split(',').next().unwrap_or("").trim().to_string())
        .filter(|s| !s.is_empty());
    let started = Instant::now();
    let response = next.run(req).await;
    let status = response.status();
    // An attachment download is usually issued as many 32 KiB range requests.
    // A missing/deleted old upload would otherwise produce dozens of identical
    // 404 lines for one thumbnail; download_media emits its own rate-limited log.
    if method == Method::GET && status == StatusCode::NOT_FOUND && path.starts_with("/api/v1/media/") {
        return response;
    }
    let elapsed_us = started.elapsed().as_micros();
    let elapsed_text = if elapsed_us < 1_000 {
        format!("{:.2}ms", elapsed_us as f64 / 1000.0)
    } else if elapsed_us < 1_000_000 {
        format!("{:.1}ms", elapsed_us as f64 / 1000.0)
    } else {
        format!("{:.2}s", elapsed_us as f64 / 1_000_000.0)
    };
    let level = if status.is_server_error() {
        log::Level::Error
    } else if status.is_client_error() {
        log::Level::Warn
    } else {
        log::Level::Info
    };
    let ip = client.map(|v| format!(" client={v}")).unwrap_or_default();
    log::write(level, "HTTP", format!("{} {} -> {}{} ({})", method, path, status.as_u16(), ip, elapsed_text));
    response
}

async fn security_headers(req: Request, next: Next) -> Response {
    let path = req.uri().path().to_string();
    let mut response = next.run(req).await;
    let headers = response.headers_mut();
    headers.insert(header::X_CONTENT_TYPE_OPTIONS, HeaderValue::from_static("nosniff"));
    headers.insert(header::REFERRER_POLICY, HeaderValue::from_static("no-referrer"));
    headers.insert(header::X_FRAME_OPTIONS, HeaderValue::from_static("SAMEORIGIN"));
    headers.insert(
        axum::http::HeaderName::from_static("permissions-policy"),
        HeaderValue::from_static("camera=(), microphone=(), geolocation=()"),
    );
    if path.starts_with("/admin") {
        headers.insert(
            header::CONTENT_SECURITY_POLICY,
            HeaderValue::from_static(
                "default-src 'self'; img-src 'self' data: blob:; media-src 'self' blob:; style-src 'self' 'unsafe-inline'; script-src 'self'; connect-src 'self'; frame-ancestors 'self'",
            ),
        );
        headers.insert(header::CACHE_CONTROL, HeaderValue::from_static("no-store"));
    }
    if std::env::var("MYGRAM_TLS").map(|v| v == "1").unwrap_or(false) {
        headers.insert(
            header::STRICT_TRANSPORT_SECURITY,
            HeaderValue::from_static("max-age=15552000"),
        );
    }
    response
}

#[tokio::main]
async fn main() {
    std::panic::set_hook(Box::new(|info| {
        log::error("PANIC", format!("{info}"));
    }));
    log::info("SERVER", "Mygram backend starting");
    let db_path = std::env::var("DATABASE_PATH").unwrap_or_else(|_| "data/nekogram-private.db".into());
    let upload_dir = std::env::var("UPLOAD_DIR").unwrap_or_else(|_| "data/uploads".into());
    let bind_addr = std::env::var("BIND_ADDR").unwrap_or_else(|_| "0.0.0.0:8080".into());
    let invite_code = std::env::var("INVITE_CODE").unwrap_or_default();
    let tls_cert = std::env::var("TLS_CERT").unwrap_or_else(|_| "data/tls/server.pem".into());
    let tls_key = std::env::var("TLS_KEY").unwrap_or_else(|_| "data/tls/server.key".into());
    let tls_enabled = match std::env::var("MYGRAM_TLS") {
        Ok(v) => v != "0",
        Err(_) => Path::new(&tls_cert).exists() && Path::new(&tls_key).exists(),
    };
    std::env::set_var("MYGRAM_TLS", if tls_enabled { "1" } else { "0" });
    log::info(
        "SERVER",
        format!(
            "config db={} upload_dir={} bind={} invite_code={} tls={}",
            db_path,
            upload_dir,
            bind_addr,
            if invite_code.is_empty() { "off" } else { "on" },
            if tls_enabled { "on" } else { "off" }
        ),
    );

    if let Some(parent) = std::path::Path::new(&db_path).parent() {
        let _ = std::fs::create_dir_all(parent);
    }
    let usable_secret = |s: String| {
        let t = s.trim().to_string();
        if t.is_empty() || t == "change-me-dev-secret" { None } else { Some(t) }
    };
    let configured_secret = std::env::var("JWT_SECRET").ok().and_then(usable_secret);
    let secret = match configured_secret {
        Some(s) => s,
        None => {
            let secret_path = std::path::Path::new(&db_path)
                .parent()
                .unwrap_or_else(|| std::path::Path::new("."))
                .join("jwt_secret");
            let existing = std::fs::read_to_string(&secret_path).ok().and_then(usable_secret);
            match existing {
                Some(s) => s,
                None => {
                    let mut bytes = [0u8; 32];
                    rand::RngCore::fill_bytes(&mut rand::thread_rng(), &mut bytes);
                    let s = hex::encode(bytes);
                    std::fs::write(&secret_path, &s).expect("write generated jwt secret");
                    #[cfg(unix)]
                    {
                        use std::os::unix::fs::PermissionsExt;
                        let _ = std::fs::set_permissions(&secret_path, std::fs::Permissions::from_mode(0o600));
                    }
                    log::info("AUTH", format!("generated a new random JWT secret at {}", secret_path.display()));
                    s
                }
            }
        }
    };
    std::fs::create_dir_all(&upload_dir).expect("create upload dir");

    let conn = Connection::open(&db_path).expect("open sqlite db");
    repo::init_db(&conn).expect("init db schema");
    stickers::init_schema(&conn).expect("init sticker schema");
    let events_db = Connection::open(&db_path).expect("open sqlite events db");
    let _ = events_db.busy_timeout(Duration::from_secs(5));
    log::info("DB", format!("SQLite ready: {} (schema ok)", db_path));

    let (tx, _) = broadcast::channel::<Event>(2048);
    let state = AppState {
        db: Arc::new(Mutex::new(conn)),
        events_db: Arc::new(Mutex::new(events_db)),
        tx,
        secret: Arc::new(secret),
        upload_dir: Arc::new(PathBuf::from(upload_dir)),
        invite_code: Arc::new(invite_code),
        online: Arc::new(Mutex::new(HashMap::new())),
    };

    let worker_state = state.clone();
    tokio::spawn(async move {
        let mut ticker = tokio::time::interval(Duration::from_millis(500));
        ticker.set_missed_tick_behavior(tokio::time::MissedTickBehavior::Skip);
        loop {
            ticker.tick().await;
            handlers::deliver_due_scheduled(&worker_state);
        }
    });

    let api = Router::new()
        .route("/health", get(handlers::health))
        .route("/auth/register", post(handlers::register))
        .route("/auth/login", post(handlers::login))
        .route("/auth/change-password", post(handlers::change_password))
        .route("/e2ee/vault", get(handlers::get_e2ee_vault).put(handlers::put_e2ee_vault))
        .route("/devices", get(handlers::list_devices).post(handlers::register_device))
        .route("/devices/{device_id}", delete(handlers::revoke_device))
        .route("/keys", put(handlers::put_public_key))
        .route("/users/me", get(handlers::get_me).patch(handlers::update_me))
        .route("/users/search", get(handlers::search_users))
        .route("/users/{id}", get(handlers::get_user))
        .route("/users/{id}/block", post(handlers::block_user).delete(handlers::unblock_user))
        .route("/users/{id}/blocked", get(handlers::get_block_state))
        .route("/blocks", get(handlers::list_blocked))
        .route("/privacy", get(handlers::get_privacy_rules))
        .route("/reports", post(handlers::send_report))
        .route("/privacy/{key}", put(handlers::put_privacy_rules))
        .route("/sync/state", get(handlers::sync_state))
        .route("/sync/difference", get(handlers::sync_difference))
        .route("/chats", get(handlers::list_chats).post(handlers::create_chat))
        .route("/channels/join", post(handlers::join_channel))
        .route("/channels/search", get(handlers::search_channels))
        .route("/invites/{hash}", get(handlers::check_chat_invite))
        .route("/invites/{hash}/import", post(handlers::import_chat_invite))
        .route("/chats/{id}", get(handlers::get_chat).patch(handlers::update_chat).delete(handlers::delete_chat))
        .route(
            "/chats/{id}/invites",
            get(handlers::list_chat_invites)
                .post(handlers::create_chat_invite)
                .patch(handlers::edit_chat_invite)
                .delete(handlers::delete_chat_invite),
        )
        .route("/chats/{id}/invites/delete-revoked", post(handlers::delete_revoked_chat_invites))
        .route("/chats/{id}/members", post(handlers::add_members))
        .route("/chats/{id}/members/{uid}", delete(handlers::remove_member))
        .route("/chats/{id}/admins/{uid}", post(handlers::set_admin))
        .route("/chats/{id}/banned/{uid}", put(handlers::set_banned))
        .route("/chats/{id}/join-requests/{uid}", post(handlers::decide_join_request))
        .route("/chats/{id}/settings", patch(handlers::update_chat_settings))
        .route("/chats/{id}/admin-log", get(handlers::chat_admin_log))
        .route("/chats/{id}/transfer-owner", post(handlers::transfer_owner))
        .route("/chats/{id}/read", post(handlers::mark_read))
        .route("/chats/{id}/typing", post(handlers::typing))
        .route("/chats/{id}/onlines", get(handlers::chat_onlines))
        .route("/chats/{id}/views", post(handlers::message_views))
        .route(
            "/chats/{id}/messages/{mid}/readers",
            get(handlers::message_readers),
        )
        .route("/chats/{id}/ttl", post(handlers::set_chat_ttl))
        .route("/dialog-filters", get(handlers::list_dialog_filters))
        .route("/dialog-filters/order", put(handlers::reorder_dialog_filters))
        .route(
            "/dialog-filters/{id}",
            put(handlers::save_dialog_filter).delete(handlers::delete_dialog_filter),
        )
        .route("/sticker-sets", get(stickers::list_sticker_sets).post(stickers::create_sticker_set))
        .route("/sticker-sets/{id}", get(stickers::get_sticker_set).patch(stickers::rename_sticker_set))
        .route("/sticker-sets/{id}/items", post(stickers::add_sticker_item))
        .route(
            "/sticker-sets/{id}/items/{media_id}",
            axum::routing::patch(stickers::patch_sticker_item).delete(stickers::remove_sticker_item),
        )
        .route(
            "/sticker-sets/{id}/install",
            post(stickers::install_sticker_set).delete(stickers::uninstall_sticker_set),
        )
        .route("/cloud", get(handlers::cloud_keys))
        .route("/cloud/{key}", get(handlers::cloud_get).put(handlers::cloud_put).delete(handlers::cloud_delete))
        .route(
            "/chats/{id}/messages",
            get(handlers::list_messages).post(handlers::send_message),
        )
        .route("/chats/{id}/replies", get(forum::list_replies))
        .route("/chats/{id}/forum/topics", get(forum::list_topics).post(forum::create_topic))
        .route("/chats/{id}/forum/topics/by-id", get(forum::topics_by_id))
        .route("/chats/{id}/forum/topics/pin", post(forum::set_pinned))
        .route("/chats/{id}/forum/topics/reorder", post(forum::reorder_topics))
        .route(
            "/chats/{id}/forum/topics/{tid}",
            patch(forum::edit_topic).delete(forum::delete_topic),
        )
        .route("/chats/{id}/scheduled", get(handlers::list_scheduled))
        .route("/chats/{id}/scheduled/send", post(handlers::send_scheduled_now))
        .route("/chats/{id}/history", delete(handlers::clear_history))
        .route("/chats/{id}/forward", post(handlers::forward_message))
        .route(
            "/messages/{id}",
            get(handlers::get_message)
                .patch(handlers::edit_message)
                .delete(handlers::delete_message),
        )
        .route("/messages/{id}/hide", post(handlers::hide_message))
        .route("/messages/{id}/versions", get(handlers::message_versions))
        .route("/messages/{id}/reaction", put(handlers::set_reaction))
        .route("/messages/{id}/pin", put(handlers::set_pin))
        .route("/media", post(handlers::upload_media).layer(axum::extract::DefaultBodyLimit::max(2048 * 1024 * 1024)))
        .route("/gifs/search", get(handlers::search_gifs))
        .route("/media/{id}", get(handlers::download_media))
        .route(
            "/saved-media/{kind}",
            get(handlers::list_saved_media).delete(handlers::clear_saved_media),
        )
        .route(
            "/saved-media/{kind}/{id}",
            put(handlers::save_saved_media).post(handlers::save_saved_media).delete(handlers::unsave_saved_media),
        )
        .route("/admin/audit/config", get(admin::get_audit_config).put(admin::update_audit_config))
        .route("/admin/audit/chats", get(admin::audit_chats))
        .route("/admin/audit/chats/{id}/messages", get(admin::audit_chat_messages))
        .route("/admin/audit/logs", get(admin::audit_logs))
        .route("/admin/reports", get(admin::admin_reports))
        .route("/admin/users", get(admin::admin_users))
        .route("/admin/users/{id}", patch(admin::patch_admin_user))
        .route("/admin/stats", get(admin::admin_stats))
        .route("/admin/overview", get(admin::admin_overview))
        .route("/admin/chats", get(admin::admin_chats))
        .route(
            "/admin/chats/{id}",
            get(admin::admin_chat_detail).patch(admin::patch_admin_chat).delete(admin::delete_admin_chat),
        )
        .route("/admin/chats/{id}/messages", get(admin::audit_chat_messages))
        .route("/admin/chats/{id}/members", post(admin::add_chat_member))
        .route(
            "/admin/chats/{id}/members/{uid}",
            delete(admin::remove_chat_member).patch(admin::patch_chat_member),
        )
        .route("/admin/messages/{id}", delete(admin::admin_delete_message))
        .route("/admin/messages/{id}/restore", post(admin::admin_restore_message))
        .route("/admin/media", get(admin::admin_media_list))
        .route("/admin/media/{id}", delete(admin::admin_delete_media))
        .route("/ws", get(ws::ws_handler))
        .with_state(state.clone());

    let app = Router::new()
        .nest("/api/v1", api)
        .route("/u/{username}", get(handlers::user_page).with_state(state))
        .route("/admin", get(admin_ui::index))
        .route("/admin/", get(admin_ui::index))
        .route("/admin/app.js", get(admin_ui::app_js))
        .route("/admin/style.css", get(admin_ui::style_css))
        .route("/admin/ca.pem", get(admin_ui::ca_pem))
        .layer(
            CorsLayer::new()
                .allow_origin(Any)
                .allow_methods(Any)
                .allow_headers(Any),
        )
        .layer(axum::middleware::from_fn(security_headers))
        .layer(axum::middleware::from_fn(log_http));

    let addr: SocketAddr = bind_addr.parse().unwrap_or_else(|_| {
        log::error("SERVER", format!("invalid BIND_ADDR: {bind_addr}"));
        std::process::exit(1);
    });

    if tls_enabled {
        match axum_server::tls_rustls::RustlsConfig::from_pem_file(&tls_cert, &tls_key).await {
            Ok(config) => {
                log::info("SERVER", format!("Mygram server listening on https://{bind_addr} (api: /api/v1, admin: /admin)"));
                if let Err(e) = axum_server::bind_rustls(addr, config).serve(app.into_make_service()).await {
                    log::error("SERVER", format!("TLS server stopped with error: {e}"));
                    std::process::exit(1);
                }
            }
            Err(e) => {
                log::error("SERVER", format!("load TLS cert/key failed ({} / {}): {e}", tls_cert, tls_key));
                std::process::exit(1);
            }
        }
    } else {
        let listener = match tokio::net::TcpListener::bind(&bind_addr).await {
            Ok(listener) => listener,
            Err(e) => {
                log::error("SERVER", format!("bind {bind_addr} failed: {e}"));
                std::process::exit(1);
            }
        };
        log::info("SERVER", format!("Mygram server listening on http://{bind_addr} (api: /api/v1, admin: /admin)"));
        if let Err(e) = axum::serve(listener, app).await {
            log::error("SERVER", format!("server stopped with error: {e}"));
            std::process::exit(1);
        }
    }
    log::info("SERVER", "server stopped");
}
