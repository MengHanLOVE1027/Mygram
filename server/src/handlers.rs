use argon2::password_hash::rand_core::OsRng;
use argon2::password_hash::{PasswordHash, PasswordHasher, PasswordVerifier, SaltString};
use argon2::Argon2;
use axum::body::Bytes;
use axum::extract::{Path, Query, State};
use axum::http::{header, HeaderMap, HeaderValue, StatusCode};
use axum::response::{Html, IntoResponse, Response};
use axum::Json;
use rand::RngCore;
use rusqlite::{params, Connection, OptionalExtension};
use serde::Deserialize;
use serde_json::{json, Value};
use std::collections::{HashMap, HashSet};
use std::sync::{Mutex, OnceLock};
use std::time::{Duration, Instant};

use crate::auth::{auth_from_headers, issue_device_token, issue_token, AuthUser};
use crate::error::{ApiError, ApiResult};
use crate::repo::{
    chat_json, chat_settings, clean_rights, default_admin_rights, default_chat_settings,
    effective_admin_rights, effective_banned_rights, fetch_user, fetch_self_user, has_admin_right, media_json,
    member_ids, member_role, message_json, now_ms, parse_rights, save_chat_settings, user_json,
    write_audit_log, write_chat_admin_event, ADMIN_RIGHT_KEYS, BANNED_RIGHT_KEYS,
};
use crate::AppState;

pub async fn health() -> Json<Value> {
    Json(json!({ "ok": true, "service": "mygram-server", "time": now_ms() }))
}

#[derive(Deserialize)]
pub struct SyncDifferenceQuery {
    pub pts: Option<i64>,
    pub limit: Option<i64>,
}

/// Current per-account PTS. A fresh account starts at SYNC_BASE_PTS rather than
/// zero so the client can tell "never synced" apart from "up to date".
pub async fn sync_state(State(state): State<AppState>, headers: HeaderMap) -> ApiResult<Json<Value>> {
    let auth = auth_from_headers(&headers, &state.db.lock().unwrap(), &state.secret)?;
    let conn = state.events_db.lock().unwrap();
    let pts = crate::repo::ensure_sync_state(&conn, auth.id).map_err(|e| ApiError::internal(format!("sync state: {e}")))?;
    Ok(Json(json!({ "pts": pts, "date": now_ms() / 1000 })))
}

/// Durably ordered update log for one account. `pts` is the last cursor the
/// client has applied; `nextPts` is the cursor to use for the next page when
/// `hasMore` is true.
pub async fn sync_difference(
    State(state): State<AppState>,
    headers: HeaderMap,
    Query(q): Query<SyncDifferenceQuery>,
) -> ApiResult<Json<Value>> {
    let auth = auth_from_headers(&headers, &state.db.lock().unwrap(), &state.secret)?;
    let requested = q.pts.unwrap_or(0).max(0);
    let limit = q.limit.unwrap_or(200).clamp(1, 500);
    let conn = state.events_db.lock().unwrap();
    let current = crate::repo::ensure_sync_state(&conn, auth.id).map_err(|e| ApiError::internal(format!("sync state: {e}")))?;
    let mut stmt = conn
        .prepare("SELECT pts, payload FROM user_updates WHERE user_id = ?1 AND pts > ?2 ORDER BY pts ASC LIMIT ?3")
        .map_err(|e| ApiError::internal(format!("sync query: {e}")))?;
    let rows = stmt
        .query_map(params![auth.id, requested, limit + 1], |r| Ok((r.get::<_, i64>(0)?, r.get::<_, String>(1)?)))
        .map_err(|e| ApiError::internal(format!("sync query: {e}")))?;
    let mut raw = Vec::new();
    for row in rows {
        raw.push(row.map_err(|e| ApiError::internal(format!("sync row: {e}")))?);
    }
    let has_more = raw.len() as i64 > limit;
    raw.truncate(limit as usize);
    let mut events = Vec::with_capacity(raw.len());
    for (pts, payload) in &raw {
        let mut value: Value = serde_json::from_str(payload).unwrap_or_else(|_| json!({ "type": "unknown", "data": {} }));
        if let Some(obj) = value.as_object_mut() {
            obj.insert("pts".into(), json!(pts));
        }
        events.push(value);
    }
    let next_pts = raw.last().map(|(pts, _)| *pts).unwrap_or(requested);
    Ok(Json(json!({
        "pts": current,
        "nextPts": next_pts,
        "date": now_ms() / 1000,
        "hasMore": has_more,
        "events": events,
    })))
}

fn normalize_username_value(raw: &str) -> Result<String, ApiError> {
    let username = raw.trim().trim_start_matches('@').to_ascii_lowercase();
    if username.len() < 3 || username.len() > 32 || !username.chars().all(|c| c.is_ascii_alphanumeric() || c == '_') {
        return Err(ApiError::bad_request("username must be 3-32 chars: a-z, 0-9, _"));
    }
    Ok(username)
}

/// A ban/restriction only prevents viewing when it actually removes the view
/// right. Read-only or send-only restrictions keep the user in the chat.
fn is_view_banned(conn: &Connection, chat_id: i64, user_id: i64) -> rusqlite::Result<bool> {
    let now = now_ms();
    let stored: Option<(String, i64)> = conn
        .query_row(
            "SELECT rights, until FROM chat_bans WHERE chat_id = ?1 AND user_id = ?2",
            params![chat_id, user_id],
            |r| Ok((r.get(0)?, r.get(1)?)),
        )
        .optional()?;
    if let Some((raw, until)) = stored {
        if until == 0 || until > now {
            let rights = clean_rights(Some(&parse_rights(&raw)), BANNED_RIGHT_KEYS);
            if rights.get("viewMessages").and_then(|v| v.as_bool()).unwrap_or(false) {
                return Ok(true);
            }
        }
    }
    let rights = effective_banned_rights(conn, chat_id, user_id)?;
    Ok(rights.get("viewMessages").and_then(|v| v.as_bool()).unwrap_or(false))
}

/// Members with the view-messages restriction must not receive chat data.
pub(crate) fn ensure_member_can_view(conn: &Connection, chat_id: i64, user_id: i64) -> ApiResult<String> {
    let role = member_role(conn, chat_id, user_id)?
        .ok_or_else(|| ApiError::forbidden("not a member"))?;
    if role != "owner" && role != "admin" && is_view_banned(conn, chat_id, user_id)? {
        return Err(ApiError::forbidden("you cannot view this chat"));
    }
    Ok(role)
}

/// Public usernames only resolve while the chat has kept its public link active.
fn has_public_username(conn: &Connection, chat_id: i64, username: Option<&str>) -> rusqlite::Result<bool> {
    if username.unwrap_or("").is_empty() {
        return Ok(false);
    }
    Ok(chat_settings(conn, chat_id)?.get("usernameActive").and_then(|v| v.as_bool()).unwrap_or(true))
}

fn normalize_email_value(raw: &str) -> Result<Option<String>, ApiError> {
    let trimmed = raw.trim();
    if trimmed.is_empty() {
        return Ok(None);
    }
    if !trimmed.contains('@') || trimmed.len() > 254 || trimmed.chars().any(|c| c.is_whitespace()) {
        return Err(ApiError::bad_request("invalid email address"));
    }
    Ok(Some(trimmed.to_ascii_lowercase()))
}

fn normalize_phone_value(raw: &str) -> Result<Option<String>, ApiError> {
    let trimmed = raw.trim();
    if trimmed.is_empty() {
        return Ok(None);
    }
    let mut digits = String::new();
    for (i, ch) in trimmed.chars().enumerate() {
        if ch.is_ascii_digit() {
            digits.push(ch);
        } else if i == 0 && (ch == '+' || ch == '＋') {
            continue;
        } else if matches!(ch, ' ' | '-' | '(' | ')' | '.' | '\t') {
            continue;
        } else {
            return Err(ApiError::bad_request("invalid phone number"));
        }
    }
    if digits.len() < 5 || digits.len() > 20 {
        return Err(ApiError::bad_request("invalid phone number"));
    }
    Ok(Some(digits))
}

fn birthday_days(month: i64, year: i64) -> i64 {
    match month {
        1 | 3 | 5 | 7 | 8 | 10 | 12 => 31,
        4 | 6 | 9 | 11 => 30,
        2 => {
            let leap = year > 0 && ((year % 4 == 0 && year % 100 != 0) || year % 400 == 0);
            if leap { 29 } else { 28 }
        }
        _ => 0,
    }
}

fn normalize_birthday_value(raw: &str) -> Result<Option<String>, ApiError> {
    let trimmed = raw.trim();
    if trimmed.is_empty() {
        return Ok(None);
    }
    let parts: Vec<&str> = trimmed.split('-').collect();
    let (year, month, day): (i64, i64, i64) = if parts.len() == 3 {
        let y = parts[0].parse::<i64>().map_err(|_| ApiError::bad_request("invalid birthday"))?;
        let m = parts[1].parse::<i64>().map_err(|_| ApiError::bad_request("invalid birthday"))?;
        let d = parts[2].parse::<i64>().map_err(|_| ApiError::bad_request("invalid birthday"))?;
        if y != 0 && !(1900..=2100).contains(&y) {
            return Err(ApiError::bad_request("invalid birthday year"));
        }
        (y, m, d)
    } else if parts.len() == 2 {
        let m = parts[0].parse::<i64>().map_err(|_| ApiError::bad_request("invalid birthday"))?;
        let d = parts[1].parse::<i64>().map_err(|_| ApiError::bad_request("invalid birthday"))?;
        (0, m, d)
    } else {
        return Err(ApiError::bad_request("invalid birthday"));
    };
    let max_day = birthday_days(month, year);
    if max_day == 0 || day < 1 || day > max_day {
        return Err(ApiError::bad_request("invalid birthday"));
    }
    let formatted = if year > 0 {
        format!("{:04}-{:02}-{:02}", year, month, day)
    } else {
        format!("{:02}-{:02}", month, day)
    };
    Ok(Some(formatted))
}

#[derive(Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct RegisterReq {
    pub username: String,
    pub password: String,
    pub display_name: Option<String>,
    pub email: Option<String>,
    pub phone: Option<String>,
    pub invite_code: Option<String>,
}

pub async fn register(
    State(state): State<AppState>,
    Json(req): Json<RegisterReq>,
) -> ApiResult<(StatusCode, Json<Value>)> {
    let username = normalize_username_value(&req.username)?;
    if req.password.len() < 6 {
        return Err(ApiError::bad_request("password must be at least 6 characters"));
    }
    if !state.invite_code.is_empty() {
        let code = req.invite_code.as_deref().unwrap_or("").trim();
        if code != state.invite_code.as_str() {
            return Err(ApiError::forbidden("invalid invite code"));
        }
    }
    let email = match req.email.as_deref() {
        Some(v) => normalize_email_value(v)?,
        None => None,
    };
    let phone = match req.phone.as_deref() {
        Some(v) => normalize_phone_value(v)?,
        None => None,
    };
    let salt = SaltString::generate(&mut OsRng);
    let hash = Argon2::default()
        .hash_password(req.password.as_bytes(), &salt)
        .map_err(|_| ApiError::internal("password hashing failed"))?
        .to_string();
    let display_name = req
        .display_name
        .as_deref()
        .map(str::trim)
        .filter(|s| !s.is_empty())
        .unwrap_or(&username)
        .to_string();
    let now = now_ms();
    let conn = state.db.lock().unwrap();
    let taken: Option<i64> = conn
        .query_row("SELECT id FROM users WHERE username = ?1 COLLATE NOCASE", params![username], |r| r.get(0))
        .optional()?;
    if taken.is_some() {
        return Err(ApiError::conflict("username already taken"));
    }
    if let Some(ref value) = email {
        let dup: Option<i64> = conn
            .query_row("SELECT id FROM users WHERE lower(email) = ?1", params![value], |r| r.get(0))
            .optional()?;
        if dup.is_some() {
            return Err(ApiError::conflict("email already registered"));
        }
    }
    if let Some(ref value) = phone {
        let dup: Option<i64> = conn
            .query_row("SELECT id FROM users WHERE phone = ?1", params![value], |r| r.get(0))
            .optional()?;
        if dup.is_some() {
            return Err(ApiError::conflict("phone already registered"));
        }
    }
    let count: i64 = conn.query_row("SELECT COUNT(*) FROM users", [], |r| r.get(0))?;
    let is_first = count == 0;
    conn.execute(
        "INSERT INTO users (username, email, phone, birthday, display_name, password_hash, is_admin, is_super_admin, created_at, last_seen_at) \
         VALUES (?1, ?2, ?3, NULL, ?4, ?5, ?6, ?7, ?8, ?8)",
        params![username, email, phone, display_name, hash, is_first as i64, is_first as i64, now],
    )?;
    let uid = conn.last_insert_rowid();
    let user = fetch_self_user(&conn, uid)?.ok_or_else(|| ApiError::internal("user disappeared"))?;
    crate::log::info("AUTH", format!("register ok uid={} username={}", uid, username));
    write_audit_log(&conn, Some(uid), "user.register", &username);
    let token = issue_token(&state.secret, uid, 0);
    Ok((StatusCode::CREATED, Json(json!({ "user": user, "token": token }))))
}

#[derive(Deserialize)]
pub struct LoginReq {
    #[serde(default)]
    pub identifier: Option<String>,
    #[serde(default)]
    pub username: Option<String>,
    pub password: String,
}

pub async fn login(State(state): State<AppState>, Json(req): Json<LoginReq>) -> ApiResult<Json<Value>> {
    let raw = req.identifier.or(req.username).unwrap_or_default();
    let identifier = raw.trim().to_ascii_lowercase();
    if identifier.is_empty() {
        return Err(ApiError::unauthorized("invalid username, email or phone"));
    }
    let phone_match = normalize_phone_value(&identifier).ok().flatten().unwrap_or_default();
    let conn = state.db.lock().unwrap();
    let row: Option<(i64, String, i64, i64)> = conn
        .query_row(
            "SELECT id, password_hash, is_banned, auth_version FROM users \
             WHERE lower(username) = ?1 OR lower(email) = ?1 OR (phone IS NOT NULL AND ?2 <> '' AND (phone = ?2 OR (length(?2) >= 6 AND phone LIKE '%' || ?2))) \
             ORDER BY CASE WHEN lower(username) = ?1 THEN 0 WHEN lower(email) = ?1 THEN 1 ELSE 2 END LIMIT 1",
            params![identifier, phone_match],
            |r| Ok((r.get(0)?, r.get(1)?, r.get(2)?, r.get(3)?)),
        )
        .optional()?;
    let Some((uid, hash, is_banned, auth_version)) = row else {
        crate::log::warn("AUTH", format!("login failed: user not found identifier={}", identifier));
        return Err(ApiError::unauthorized("invalid username, email or phone or password"));
    };
    let parsed = PasswordHash::new(&hash).map_err(|_| ApiError::internal("bad stored hash"))?;
    if Argon2::default().verify_password(req.password.as_bytes(), &parsed).is_err() {
        crate::log::warn("AUTH", format!("login failed: wrong password uid={}", uid));
        return Err(ApiError::unauthorized("invalid username, email or phone or password"));
    }
    if is_banned != 0 {
        crate::log::warn("AUTH", format!("login blocked: banned uid={}", uid));
        return Err(ApiError::forbidden("account has been disabled by administrator"));
    }
    conn.execute("UPDATE users SET last_seen_at = ?1, last_login_at = ?1 WHERE id = ?2", params![now_ms(), uid])?;
    let user = fetch_self_user(&conn, uid)?.ok_or_else(|| ApiError::internal("user disappeared"))?;
    crate::log::info("AUTH", format!("login ok uid={} username={}", uid, user.get("username").and_then(|v| v.as_str()).unwrap_or("-")));
    let token = issue_token(&state.secret, uid, auth_version);
    Ok(Json(json!({ "user": user, "token": token })))
}

#[derive(Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct ChangePasswordReq {
    pub old_password: String,
    pub new_password: String,
    #[serde(default)]
    pub vault: Option<String>,
}

const LEGACY_E2EE_KEYS_SQL: &str =
    "DELETE FROM cloud_storage WHERE user_id = ?1 AND key IN ('mygram.e2ee.identity.v1', 'mygram.e2ee.identity.auto.v1')";

/// The vault is end-to-end encrypted on the client. The server only checks its envelope
/// shape and size; it never receives the password or the plaintext identity key.
fn validate_vault_blob(blob: &str) -> ApiResult<()> {
    if blob.is_empty() || blob.len() > 256 * 1024 {
        return Err(ApiError::bad_request("invalid vault data"));
    }
    let node: Value = serde_json::from_str(blob).map_err(|_| ApiError::bad_request("invalid vault data"))?;
    let valid = node.get("v").and_then(Value::as_i64) == Some(1)
        && node.get("kdf").and_then(Value::as_str) == Some("pbkdf2-hmac-sha256")
        && node.get("iter").and_then(Value::as_i64).map(|n| (10_000..=2_000_000).contains(&n)).unwrap_or(false)
        && node.get("salt").and_then(Value::as_str).map(|s| (8..=256).contains(&s.len()) && s.chars().all(|c| c.is_ascii_alphanumeric() || c == '-' || c == '_')).unwrap_or(false)
        && node.get("iv").and_then(Value::as_str).map(|s| s.len() == 16 && s.chars().all(|c| c.is_ascii_alphanumeric() || c == '-' || c == '_')).unwrap_or(false)
        && node.get("ct").and_then(Value::as_str).map(|s| (40..=200_000).contains(&s.len()) && s.chars().all(|c| c.is_ascii_alphanumeric() || c == '-' || c == '_')).unwrap_or(false);
    if !valid {
        return Err(ApiError::bad_request("invalid vault data"));
    }
    Ok(())
}

pub async fn get_e2ee_vault(State(state): State<AppState>, headers: HeaderMap) -> ApiResult<Json<Value>> {
    let conn = state.db.lock().unwrap();
    let auth = auth_from_headers(&headers, &conn, &state.secret)?;
    let row: Option<(String, i64, i64)> = conn
        .query_row("SELECT blob, revision, updated_at FROM e2ee_vault WHERE user_id = ?1", params![auth.id], |r| {
            Ok((r.get(0)?, r.get(1)?, r.get(2)?))
        })
        .optional()?;
    Ok(Json(match row {
        Some((blob, revision, updated_at)) => json!({ "vault": blob, "revision": revision, "updatedAt": updated_at }),
        None => json!({ "vault": Value::Null, "revision": 0, "updatedAt": 0 }),
    }))
}

/// Creates the vault only when none exists. It must never overwrite another device's vault.
pub async fn put_e2ee_vault(State(state): State<AppState>, headers: HeaderMap, Json(req): Json<CloudValueReq>) -> ApiResult<Json<Value>> {
    let conn = state.db.lock().unwrap();
    let auth = auth_from_headers(&headers, &conn, &state.secret)?;
    validate_vault_blob(&req.value)?;
    let now = now_ms();
    let inserted = conn.execute(
        "INSERT OR IGNORE INTO e2ee_vault (user_id, blob, revision, updated_at) VALUES (?1, ?2, 1, ?3)",
        params![auth.id, req.value, now],
    )?;
    if inserted == 0 {
        return Err(ApiError::conflict("vault already exists"));
    }
    Ok(Json(json!({ "ok": true, "revision": 1, "updatedAt": now })))
}

pub async fn change_password(
    State(state): State<AppState>,
    headers: HeaderMap,
    Json(req): Json<ChangePasswordReq>,
) -> ApiResult<Json<Value>> {
    if req.new_password.len() < 6 {
        return Err(ApiError::bad_request("password must be at least 6 characters"));
    }
    if req.old_password == req.new_password {
        return Err(ApiError::bad_request("new password must be different from the current password"));
    }
    if let Some(ref vault) = req.vault {
        validate_vault_blob(vault)?;
    }
    let mut conn = state.db.lock().unwrap();
    let auth = auth_from_headers(&headers, &conn, &state.secret)?;
    let old_hash: Option<String> = conn.query_row("SELECT password_hash FROM users WHERE id = ?1", params![auth.id], |r| r.get(0)).optional()?;
    let old_hash = old_hash.ok_or_else(|| ApiError::not_found("user not found"))?;
    let parsed = PasswordHash::new(&old_hash).map_err(|_| ApiError::internal("bad stored hash"))?;
    if Argon2::default().verify_password(req.old_password.as_bytes(), &parsed).is_err() {
        return Err(ApiError::unauthorized("current password is incorrect"));
    }
    let salt = SaltString::generate(&mut OsRng);
    let new_hash = Argon2::default()
        .hash_password(req.new_password.as_bytes(), &salt)
        .map_err(|_| ApiError::internal("password hashing failed"))?
        .to_string();
    let now = now_ms();
    let tx = conn.transaction()?;
    tx.execute("UPDATE users SET password_hash = ?1, auth_version = auth_version + 1 WHERE id = ?2", params![new_hash, auth.id])?;
    if let Some(ref vault) = req.vault {
        // Legacy clients still send their password-encrypted identity backup.
        // New clients use per-device keys and omit this field entirely.
        tx.execute(
            "INSERT INTO e2ee_vault (user_id, blob, revision, updated_at) VALUES (?1, ?2, 1, ?3) ON CONFLICT(user_id) DO UPDATE SET blob = excluded.blob, revision = e2ee_vault.revision + 1, updated_at = excluded.updated_at",
            params![auth.id, vault, now],
        )?;
    }
    tx.execute(LEGACY_E2EE_KEYS_SQL, params![auth.id])?;
    let version: i64 = tx.query_row("SELECT auth_version FROM users WHERE id = ?1", params![auth.id], |r| r.get(0))?;
    let user = fetch_self_user(&tx, auth.id)?.ok_or_else(|| ApiError::not_found("user not found"))?;
    write_audit_log(&tx, Some(auth.id), "user.password_change", &auth.username);
    tx.commit()?;
    drop(conn);
    // Old sockets receive this event, then websocket close code 4001; they must not auto-reconnect with the old token.
    state.emit(vec![auth.id], json!({ "type": "session.revoked", "data": { "reason": "password_changed" } }));
    crate::log::info("AUTH", format!("password changed uid={}", auth.id));
    let token = match auth.device_id.as_deref() {
        Some(device_id) => issue_device_token(&state.secret, auth.id, version, device_id),
        None => issue_token(&state.secret, auth.id, version),
    };
    Ok(Json(json!({ "user": user, "token": token })))
}

#[derive(Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct PutKeyReq {
    pub public_key: String,
}

fn validate_public_key_value(raw: &str) -> ApiResult<String> {
    let pk = raw.trim();
    if pk.is_empty() || pk.len() > 512 || !pk.starts_with("ec1:") {
        return Err(ApiError::bad_request("invalid public key"));
    }
    if !pk[4..].chars().all(|c| c.is_ascii_alphanumeric() || c == '+' || c == '/' || c == '=' || c == '-' || c == '_') {
        return Err(ApiError::bad_request("invalid public key encoding"));
    }
    Ok(pk.to_string())
}

/// Upload the client's device-bound E2EE public key (ECDH P-256, X.509 DER base64).
pub async fn put_public_key(
    State(state): State<AppState>,
    headers: HeaderMap,
    Json(req): Json<PutKeyReq>,
) -> ApiResult<Json<Value>> {
    let conn = state.db.lock().unwrap();
    let auth = auth_from_headers(&headers, &conn, &state.secret)?;
    let pk = validate_public_key_value(&req.public_key)?;
    conn.execute("UPDATE users SET public_key = ?1 WHERE id = ?2", params![pk.as_str(), auth.id])?;
    Ok(Json(json!({ "ok": true, "publicKey": pk })))
}

#[derive(Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct RegisterDeviceReq {
    pub device_id: String,
    #[serde(default)]
    pub name: Option<String>,
    #[serde(default)]
    pub platform: Option<String>,
    pub public_key: String,
}

fn validate_device_id(raw: &str) -> ApiResult<String> {
    let id = raw.trim();
    if id.is_empty() || id.len() > 128 || !id.chars().all(|c| c.is_ascii_alphanumeric() || c == '-' || c == '_') {
        return Err(ApiError::bad_request("invalid device id"));
    }
    Ok(id.to_string())
}

fn device_json(row: &rusqlite::Row<'_>, current: Option<&str>) -> rusqlite::Result<Value> {
    let device_id: String = row.get("device_id")?;
    let is_current = current == Some(device_id.as_str());
    Ok(json!({
        "deviceId": device_id,
        "name": row.get::<_, String>("name")?,
        "platform": row.get::<_, String>("platform")?,
        "publicKey": row.get::<_, String>("public_key")?,
        "createdAt": row.get::<_, i64>("created_at")?,
        "lastSeenAt": row.get::<_, i64>("last_seen_at")?,
        "current": is_current,
    }))
}

/// Bind the current login token to a freshly generated per-device key. The
/// registration is idempotent for the same device and key, so reconnect/startup
/// can safely call it again to refresh the device-bound token.
pub async fn register_device(
    State(state): State<AppState>,
    headers: HeaderMap,
    Json(req): Json<RegisterDeviceReq>,
) -> ApiResult<Json<Value>> {
    let device_id = validate_device_id(&req.device_id)?;
    let public_key = validate_public_key_value(&req.public_key)?;
    let name: String = req.name.unwrap_or_default().trim().chars().take(80).collect();
    let platform: String = req.platform.unwrap_or_default().trim().chars().take(32).collect();
    let mut conn = state.db.lock().unwrap();
    let auth = auth_from_headers(&headers, &conn, &state.secret)?;
    let now = now_ms();
    let tx = conn.transaction()?;
    let existing: Option<(String, i64, i64)> = tx
        .query_row(
            "SELECT public_key, revoked_at, created_at FROM e2ee_devices WHERE user_id = ?1 AND device_id = ?2",
            params![auth.id, device_id],
            |r| Ok((r.get(0)?, r.get(1)?, r.get(2)?)),
        )
        .optional()?;
    let created_at;
    if let Some((old_key, revoked_at, old_created_at)) = existing {
        if revoked_at != 0 {
            return Err(ApiError::device_revoked("this device has been removed; please sign in again"));
        }
        if old_key != public_key {
            return Err(ApiError::conflict("device id is already registered with a different key"));
        }
        created_at = old_created_at;
        tx.execute(
            "UPDATE e2ee_devices SET name = ?1, platform = ?2, last_seen_at = ?3 WHERE user_id = ?4 AND device_id = ?5",
            params![name, platform, now, auth.id, device_id],
        )?;
    } else {
        created_at = now;
        tx.execute(
            "INSERT INTO e2ee_devices (user_id, device_id, name, platform, public_key, created_at, last_seen_at, revoked_at) VALUES (?1, ?2, ?3, ?4, ?5, ?6, ?6, 0)",
            params![auth.id, device_id, name, platform, public_key, now],
        )?;
    }
    // Legacy clients only know this single account-level key. Point it at the
    // newest active device; new clients encrypt to every active key instead.
    tx.execute("UPDATE users SET public_key = ?1 WHERE id = ?2", params![public_key, auth.id])?;
    let version: i64 = tx.query_row("SELECT auth_version FROM users WHERE id = ?1", params![auth.id], |r| r.get(0))?;
    tx.commit()?;
    drop(conn);
    let current = auth.device_id.as_deref();
    let device = {
        let conn = state.db.lock().unwrap();
        conn.query_row(
            "SELECT device_id, name, platform, public_key, created_at, last_seen_at FROM e2ee_devices WHERE user_id = ?1 AND device_id = ?2",
            params![auth.id, device_id],
            |r| device_json(r, current),
        )?
    };
    let token = issue_device_token(&state.secret, auth.id, version, &device_id);
    crate::log::info("AUTH", format!("device registered uid={} device_id={} created_at={}", auth.id, device_id, created_at));
    Ok(Json(json!({ "token": token, "device": device })))
}

pub async fn list_devices(State(state): State<AppState>, headers: HeaderMap) -> ApiResult<Json<Value>> {
    let conn = state.db.lock().unwrap();
    let auth = auth_from_headers(&headers, &conn, &state.secret)?;
    let current = auth.device_id.as_deref();
    let mut stmt = conn.prepare(
        "SELECT device_id, name, platform, public_key, created_at, last_seen_at FROM e2ee_devices WHERE user_id = ?1 AND revoked_at = 0 ORDER BY last_seen_at DESC, created_at DESC",
    )?;
    let rows = stmt.query_map(params![auth.id], |r| device_json(r, current))?;
    let devices: Vec<Value> = rows.filter_map(|r| r.ok()).collect();
    Ok(Json(json!({ "devices": devices })))
}

pub async fn revoke_device(
    State(state): State<AppState>,
    headers: HeaderMap,
    Path(device_id): Path<String>,
) -> ApiResult<Json<Value>> {
    let device_id = validate_device_id(&device_id)?;
    let mut conn = state.db.lock().unwrap();
    let auth = auth_from_headers(&headers, &conn, &state.secret)?;
    if auth.device_id.as_deref() == Some(device_id.as_str()) {
        return Err(ApiError::bad_request("cannot remove the device you are using"));
    }
    let now = now_ms();
    let tx = conn.transaction()?;
    let target: Option<(String, i64)> = tx
        .query_row(
            "SELECT public_key, revoked_at FROM e2ee_devices WHERE user_id = ?1 AND device_id = ?2",
            params![auth.id, device_id],
            |r| Ok((r.get(0)?, r.get(1)?)),
        )
        .optional()?;
    let Some((old_key, revoked_at)) = target else {
        return Err(ApiError::not_found("device not found"));
    };
    if revoked_at != 0 {
        return Ok(Json(json!({ "ok": true })));
    }
    tx.execute(
        "UPDATE e2ee_devices SET revoked_at = ?1 WHERE user_id = ?2 AND device_id = ?3",
        params![now, auth.id, device_id],
    )?;
    let current_public_key: String = tx.query_row("SELECT public_key FROM users WHERE id = ?1", params![auth.id], |r| r.get(0))?;
    if current_public_key == old_key {
        let replacement: Option<String> = tx
            .query_row(
                "SELECT public_key FROM e2ee_devices WHERE user_id = ?1 AND revoked_at = 0 ORDER BY last_seen_at DESC LIMIT 1",
                params![auth.id],
                |r| r.get(0),
            )
            .optional()?;
        tx.execute("UPDATE users SET public_key = ?1 WHERE id = ?2", params![replacement.unwrap_or_default(), auth.id])?;
    }
    write_audit_log(&tx, Some(auth.id), "device.revoke", &device_id);
    tx.commit()?;
    drop(conn);
    // Only the matching socket is closed by ws.rs; other devices of this
    // account keep receiving updates normally.
    state.emit(vec![auth.id], json!({ "type": "device.revoked", "data": { "deviceId": device_id } }));
    crate::log::info("AUTH", format!("device revoked uid={} device_id={}", auth.id, device_id));
    Ok(Json(json!({ "ok": true })))
}

pub async fn get_me(State(state): State<AppState>, headers: HeaderMap) -> ApiResult<Json<Value>> {
    let conn = state.db.lock().unwrap();
    let auth = auth_from_headers(&headers, &conn, &state.secret)?;
    let user = fetch_self_user(&conn, auth.id)?.ok_or_else(|| ApiError::not_found("user not found"))?;
    Ok(Json(user))
}

#[derive(Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct UpdateMeReq {
    pub display_name: Option<String>,
    pub bio: Option<String>,
    pub avatar_media_id: Option<i64>,
    pub username: Option<String>,
    pub email: Option<String>,
    pub phone: Option<String>,
    pub birthday: Option<String>,
}

pub async fn update_me(
    State(state): State<AppState>,
    headers: HeaderMap,
    Json(req): Json<UpdateMeReq>,
) -> ApiResult<Json<Value>> {
    let mut conn = state.db.lock().unwrap();
    let auth = auth_from_headers(&headers, &conn, &state.secret)?;
    let tx = conn.transaction()?;
    if let Some(raw) = req.username.as_deref() {
        let username = normalize_username_value(raw)?;
        let taken: Option<i64> = tx
            .query_row(
                "SELECT id FROM users WHERE username = ?1 COLLATE NOCASE AND id <> ?2",
                params![username, auth.id],
                |r| r.get(0),
            )
            .optional()?;
        if taken.is_some() {
            return Err(ApiError::conflict("username already taken"));
        }
        tx.execute("UPDATE users SET username = ?1 WHERE id = ?2", params![username, auth.id])?;
    }
    if let Some(name) = req.display_name.as_deref() {
        let name = name.trim();
        if name.len() > 64 {
            return Err(ApiError::bad_request("displayName too long"));
        }
        let current_username: String = tx
            .query_row("SELECT username FROM users WHERE id = ?1", params![auth.id], |r| r.get(0))
            .unwrap_or_else(|_| auth.username.clone());
        let final_name = if name.is_empty() { current_username } else { name.to_string() };
        tx.execute("UPDATE users SET display_name = ?1 WHERE id = ?2", params![final_name, auth.id])?;
    }
    if let Some(bio) = req.bio.as_deref() {
        if bio.len() > 255 {
            return Err(ApiError::bad_request("bio too long"));
        }
        tx.execute("UPDATE users SET bio = ?1 WHERE id = ?2", params![bio.trim(), auth.id])?;
    }
    if let Some(media_id) = req.avatar_media_id {
        if media_id <= 0 {
            tx.execute("UPDATE users SET avatar_media_id = NULL WHERE id = ?1", params![auth.id])?;
        } else {
            let owner: Option<i64> = tx
                .query_row("SELECT owner_id FROM media WHERE id = ?1", params![media_id], |r| r.get(0))
                .optional()?;
            match owner {
                None => return Err(ApiError::not_found("media not found")),
                Some(owner) if owner != auth.id => return Err(ApiError::forbidden("media belongs to another user")),
                _ => {}
            }
            tx.execute("UPDATE users SET avatar_media_id = ?1 WHERE id = ?2", params![media_id, auth.id])?;
        }
    }
    if let Some(raw) = req.email.as_deref() {
        let email = normalize_email_value(raw)?;
        if let Some(ref value) = email {
            let dup: Option<i64> = tx
                .query_row(
                    "SELECT id FROM users WHERE lower(email) = ?1 AND id <> ?2",
                    params![value, auth.id],
                    |r| r.get(0),
                )
                .optional()?;
            if dup.is_some() {
                return Err(ApiError::conflict("email already registered"));
            }
            tx.execute("UPDATE users SET email = ?1 WHERE id = ?2", params![value, auth.id])?;
        } else {
            tx.execute("UPDATE users SET email = NULL WHERE id = ?1", params![auth.id])?;
        }
    }
    if let Some(raw) = req.phone.as_deref() {
        let phone = normalize_phone_value(raw)?;
        if let Some(ref value) = phone {
            let dup: Option<i64> = tx
                .query_row(
                    "SELECT id FROM users WHERE phone = ?1 AND id <> ?2",
                    params![value, auth.id],
                    |r| r.get(0),
                )
                .optional()?;
            if dup.is_some() {
                return Err(ApiError::conflict("phone already registered"));
            }
            tx.execute("UPDATE users SET phone = ?1 WHERE id = ?2", params![value, auth.id])?;
        } else {
            tx.execute("UPDATE users SET phone = NULL WHERE id = ?1", params![auth.id])?;
        }
    }
    if let Some(raw) = req.birthday.as_deref() {
        let birthday = normalize_birthday_value(raw)?;
        if let Some(ref value) = birthday {
            tx.execute("UPDATE users SET birthday = ?1 WHERE id = ?2", params![value, auth.id])?;
        } else {
            tx.execute("UPDATE users SET birthday = NULL WHERE id = ?1", params![auth.id])?;
        }
    }
    tx.commit()?;
    let user = fetch_self_user(&conn, auth.id)?.ok_or_else(|| ApiError::not_found("user not found"))?;
    Ok(Json(user))
}

#[derive(Deserialize)]
pub struct SearchQuery {
    #[serde(default)]
    pub q: String,
}

pub async fn search_users(
    State(state): State<AppState>,
    headers: HeaderMap,
    Query(query): Query<SearchQuery>,
) -> ApiResult<Json<Value>> {
    let conn = state.db.lock().unwrap();
    let _auth = auth_from_headers(&headers, &conn, &state.secret)?;
    let q = query.q.trim();
    if q.is_empty() {
        return Ok(Json(json!({ "users": [] })));
    }
    let escaped = q.replace('\\', "\\\\").replace('%', "\\%").replace('_', "\\_");
    let pattern = format!("%{escaped}%");
    let mut stmt = conn.prepare(
        "SELECT * FROM users WHERE username LIKE ?1 ESCAPE '\\' OR display_name LIKE ?1 ESCAPE '\\' ORDER BY username LIMIT 30",
    )?;
    let users: Vec<Value> = stmt
        .query_map(params![pattern], |r| user_json(r))?
        .filter_map(|x| x.ok())
        .collect();
    Ok(Json(json!({ "users": users })))
}

pub async fn get_user(
    State(state): State<AppState>,
    headers: HeaderMap,
    Path(id): Path<i64>,
) -> ApiResult<Json<Value>> {
    let conn = state.db.lock().unwrap();
    let _auth = auth_from_headers(&headers, &conn, &state.secret)?;
    let user = fetch_user(&conn, id)?.ok_or_else(|| ApiError::not_found("user not found"))?;
    Ok(Json(user))
}

fn assert_dm_not_blocked(conn: &Connection, chat_id: i64, actor_id: i64) -> ApiResult<()> {
    let kind: String = conn.query_row("SELECT kind FROM chats WHERE id = ?1", params![chat_id], |r| r.get(0))?;
    if kind != "dm" {
        return Ok(());
    }
    let peer_id: Option<i64> = conn
        .query_row("SELECT user_id FROM chat_members WHERE chat_id = ?1 AND user_id != ?2 LIMIT 1", params![chat_id, actor_id], |r| r.get(0))
        .optional()?;
    let Some(peer_id) = peer_id else { return Ok(()); };
    let blocked: bool = conn.query_row(
        "SELECT EXISTS(SELECT 1 FROM user_blocks WHERE (blocker_id = ?1 AND blocked_id = ?2) OR (blocker_id = ?2 AND blocked_id = ?1))",
        params![actor_id, peer_id],
        |r| r.get(0),
    )?;
    if blocked {
        return Err(ApiError::forbidden("you cannot message this user because of a block"));
    }
    Ok(())
}

pub async fn list_blocked(State(state): State<AppState>, headers: HeaderMap) -> ApiResult<Json<Value>> {
    let conn = state.db.lock().unwrap();
    let auth = auth_from_headers(&headers, &conn, &state.secret)?;
    let mut stmt = conn.prepare(
        "SELECT u.*, b.created_at AS block_created_at FROM user_blocks b JOIN users u ON u.id = b.blocked_id \
         WHERE b.blocker_id = ?1 ORDER BY b.created_at DESC, b.blocked_id",
    )?;
    let rows: Vec<(Value, i64)> = stmt
        .query_map(params![auth.id], |r| Ok((user_json(r)?, r.get::<_, i64>("block_created_at")?)))?
        .filter_map(Result::ok)
        .collect();
    let blocked: Vec<Value> = rows.iter().map(|(u, at)| json!({"userId": u["id"], "date": at / 1000})).collect();
    let users: Vec<Value> = rows.into_iter().map(|(u, _)| u).collect();
    Ok(Json(json!({ "users": users, "blocked": blocked })))
}

pub async fn block_user(
    State(state): State<AppState>,
    headers: HeaderMap,
    Path(id): Path<i64>,
) -> ApiResult<Json<Value>> {
    let conn = state.db.lock().unwrap();
    let auth = auth_from_headers(&headers, &conn, &state.secret)?;
    if id == auth.id {
        return Err(ApiError::bad_request("you cannot block yourself"));
    }
    let exists: bool = conn.query_row("SELECT EXISTS(SELECT 1 FROM users WHERE id = ?1)", params![id], |r| r.get(0))?;
    if !exists {
        return Err(ApiError::not_found("user not found"));
    }
    conn.execute(
        "INSERT OR IGNORE INTO user_blocks (blocker_id, blocked_id, created_at) VALUES (?1, ?2, ?3)",
        params![auth.id, id, now_ms()],
    )?;
    Ok(Json(json!({ "ok": true, "blocked": true })))
}

pub async fn unblock_user(
    State(state): State<AppState>,
    headers: HeaderMap,
    Path(id): Path<i64>,
) -> ApiResult<Json<Value>> {
    let conn = state.db.lock().unwrap();
    let auth = auth_from_headers(&headers, &conn, &state.secret)?;
    conn.execute("DELETE FROM user_blocks WHERE blocker_id = ?1 AND blocked_id = ?2", params![auth.id, id])?;
    Ok(Json(json!({ "ok": true, "blocked": false })))
}

pub async fn get_block_state(
    State(state): State<AppState>,
    headers: HeaderMap,
    Path(id): Path<i64>,
) -> ApiResult<Json<Value>> {
    let conn = state.db.lock().unwrap();
    let auth = auth_from_headers(&headers, &conn, &state.secret)?;
    let blocked: bool = conn.query_row(
        "SELECT EXISTS(SELECT 1 FROM user_blocks WHERE blocker_id = ?1 AND blocked_id = ?2)",
        params![auth.id, id],
        |r| r.get(0),
    )?;
    Ok(Json(json!({ "blocked": blocked })))
}

pub async fn list_chats(State(state): State<AppState>, headers: HeaderMap) -> ApiResult<Json<Value>> {
    let conn = state.db.lock().unwrap();
    let auth = auth_from_headers(&headers, &conn, &state.secret)?;
    let mut stmt = conn.prepare(
        "SELECT c.id FROM chats c JOIN chat_members cm ON cm.chat_id = c.id \
         WHERE cm.user_id = ?1 ORDER BY c.updated_at DESC, c.id DESC",
    )?;
    let ids: Vec<i64> = stmt
        .query_map(params![auth.id], |r| r.get(0))?
        .filter_map(|x| x.ok())
        .collect();
    let mut chats = Vec::new();
    for cid in ids {
        if let Some(c) = chat_json(&conn, cid, auth.id)? {
            chats.push(c);
        }
    }
    Ok(Json(json!({ "chats": chats })))
}

pub async fn get_chat(
    State(state): State<AppState>,
    headers: HeaderMap,
    Path(id): Path<i64>,
) -> ApiResult<Json<Value>> {
    let conn = state.db.lock().unwrap();
    let auth = auth_from_headers(&headers, &conn, &state.secret)?;
    let meta: Option<(String, Option<String>)> = conn
        .query_row("SELECT kind, username FROM chats WHERE id = ?1", params![id], |r| Ok((r.get(0)?, r.get(1)?)))
        .optional()?;
    let Some((kind, username)) = meta else { return Err(ApiError::not_found("chat not found")); };
    let role = member_role(&conn, id, auth.id)?;
    if role.is_none() && !(kind == "channel" && has_public_username(&conn, id, username.as_deref())?) {
        return Err(ApiError::forbidden("not a member of this chat"));
    }
    if role.is_some() && kind != "dm" {
        // Older chats predate invite links. Materialize their primary link the
        // first time a member opens the chat so ChatFull can expose it.
        ensure_permanent_invite(&conn, id)?;
    }
    let can_manage_invites = role.is_some() && has_admin_right(&conn, id, auth.id, "inviteUsers")?;
    let can_view_join_requests = role.is_some()
        && (has_admin_right(&conn, id, auth.id, "inviteUsers")?
            || has_admin_right(&conn, id, auth.id, "banUsers")?);
    let mut chat = chat_json(&conn, id, auth.id)?.ok_or_else(|| ApiError::not_found("chat not found"))?;
    if role.is_none() {
        chat = crate::repo::redact_public_chat(chat);
    }
    let mut members: Vec<Value> = Vec::new();
    let mut bans: Vec<Value> = Vec::new();
    let hide_members = chat["participantsHidden"].as_bool().unwrap_or(false)
        && !matches!(role.as_deref(), Some("owner") | Some("admin"));
    if role.is_some() && !hide_members {
        let rows: Vec<(Value, String, i64, i64, String, String, i64, String)> = {
            let mut stmt = conn.prepare(
                "SELECT u.*, cm.role AS member_role, cm.joined_at AS member_joined_at, cm.last_read_id AS member_last_read_id, cm.admin_rights AS member_admin_rights, cm.banned_rights AS member_banned_rights, cm.ban_until AS member_ban_until, cm.rank AS member_rank FROM chat_members cm JOIN users u ON u.id = cm.user_id WHERE cm.chat_id = ?1 ORDER BY cm.joined_at",
            )?;
            let mapped = stmt.query_map(params![id], |r| {
                Ok((
                    user_json(r)?,
                    r.get::<_, String>("member_role")?,
                    r.get::<_, i64>("member_joined_at")?,
                    r.get::<_, i64>("member_last_read_id")?,
                    r.get::<_, String>("member_admin_rights")?,
                    r.get::<_, String>("member_banned_rights")?,
                    r.get::<_, i64>("member_ban_until")?,
                    r.get::<_, String>("member_rank")?,
                ))
            })?;
            mapped.filter_map(|x| x.ok()).collect()
        };
        for (user, mrole, joined_at, last_read_id, admin_raw, banned_raw, ban_until, rank) in rows {
            let uid = user["id"].as_i64().unwrap_or(0);
            let rights = if mrole == "owner" {
                effective_admin_rights(&conn, id, uid)?
            } else if mrole == "admin" {
                clean_rights(Some(&parse_rights(&admin_raw)), ADMIN_RIGHT_KEYS)
            } else {
                json!({})
            };
            let banned_rights = clean_rights(Some(&parse_rights(&banned_raw)), BANNED_RIGHT_KEYS);
            members.push(json!({
                "user": user,
                "role": mrole,
                "joinedAt": joined_at,
                "lastReadId": last_read_id,
                "rights": rights,
                "bannedRights": if ban_until == 0 || ban_until > now_ms() { banned_rights } else { json!({}) },
                "banUntil": if ban_until > now_ms() { ban_until } else { 0 },
                "rank": rank
            }));
        }
        if has_admin_right(&conn, id, auth.id, "banUsers")? {
            let mut stmt = conn.prepare(
                "SELECT u.*, b.rights, b.until, b.banned_by, b.banned_at FROM chat_bans b JOIN users u ON u.id = b.user_id WHERE b.chat_id = ?1 ORDER BY b.banned_at DESC",
            )?;
            let rows = stmt.query_map(params![id], |r| {
                Ok(json!({
                    "user": user_json(r)?,
                    "rights": clean_rights(Some(&parse_rights(&r.get::<_, String>("rights")?)), BANNED_RIGHT_KEYS),
                    "until": r.get::<_, i64>("until")?,
                    "bannedBy": r.get::<_, i64>("banned_by")?,
                    "bannedAt": r.get::<_, i64>("banned_at")?
                }))
            })?;
            bans = rows.filter_map(|x| x.ok()).collect();
        }
    }
    let mut join_requests = Vec::new();
    if can_view_join_requests {
        let mut stmt = conn.prepare(
            "SELECT u.*, j.created_at AS request_created_at, j.link AS request_link FROM chat_join_requests j JOIN users u ON u.id = j.user_id WHERE j.chat_id = ?1 ORDER BY j.created_at, j.user_id",
        )?;
        let rows = stmt.query_map(params![id], |r| {
            Ok(json!({
                "user": user_json(r)?,
                "createdAt": r.get::<_, i64>("request_created_at")?,
                "link": r.get::<_, String>("request_link").unwrap_or_default()
            }))
        })?;
        join_requests = rows.filter_map(|x| x.ok()).collect();
    }
    let mut invites = Vec::new();
    let mut invite_importers = Vec::new();
    if role.is_some() {
        let mut stmt = conn.prepare("SELECT * FROM chat_invites WHERE chat_id = ?1 ORDER BY date DESC, link")?;
        let rows = stmt.query_map(params![id], InviteRow::from_row)?;
        for invite in rows.flatten() {
            if !can_manage_invites && (invite.revoked || invite_is_expired(&conn, &invite)?) {
                continue;
            }
            invites.push(invite_json(&conn, &invite)?);
        }
        if can_manage_invites {
            let mut stmt = conn.prepare(
                "SELECT u.*, i.link AS invite_link, i.date AS invite_date, i.approved_by AS invite_approved_by FROM chat_invite_importers i JOIN users u ON u.id = i.user_id WHERE i.chat_id = ?1 ORDER BY i.date DESC, i.user_id",
            )?;
            let rows = stmt.query_map(params![id], |r| {
                Ok(json!({
                    "user": user_json(r)?,
                    "link": r.get::<_, String>("invite_link")?,
                    "date": r.get::<_, i64>("invite_date")?,
                    "approvedBy": r.get::<_, i64>("invite_approved_by")?
                }))
            })?;
            invite_importers = rows.filter_map(|x| x.ok()).collect();
        }
    }
    // Encryption keys are kept in a flat list so ordinary members can encrypt
    // to every active device without learning which hidden member owns which
    // key or device. This includes all active devices of the viewer as well.
    let mut keyring: Vec<String> = Vec::new();
    if role.is_some() {
        let mut seen: HashSet<String> = HashSet::new();
        let mut stmt = conn.prepare(
            "SELECT d.public_key FROM e2ee_devices d JOIN chat_members cm ON cm.user_id = d.user_id WHERE cm.chat_id = ?1 AND d.revoked_at = 0 AND d.public_key <> '' ORDER BY d.public_key",
        )?;
        let rows = stmt.query_map(params![id], |r| r.get::<_, String>(0))?;
        for key in rows.flatten() {
            if seen.insert(key.clone()) {
                keyring.push(key);
            }
        }
        // Members still on an older client have no per-device rows yet. Their
        // legacy account public key is still their live encryption key, so
        // keep including it until they upgrade and register a device.
        let mut legacy_stmt = conn.prepare(
            "SELECT DISTINCT u.public_key FROM users u JOIN chat_members cm ON cm.user_id = u.id WHERE cm.chat_id = ?1 AND u.public_key <> '' ORDER BY u.public_key",
        )?;
        let legacy_rows = legacy_stmt.query_map(params![id], |r| r.get::<_, String>(0))?;
        for key in legacy_rows.flatten() {
            if seen.insert(key.clone()) {
                keyring.push(key);
            }
        }
    }
    Ok(Json(json!({ "chat": chat, "members": members, "bans": bans, "joinRequests": join_requests, "invites": invites, "inviteImporters": invite_importers, "keyring": keyring })))
}

#[derive(Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct CreateChatReq {
    pub kind: String,
    pub title: Option<String>,
    pub username: Option<String>,
    pub about: Option<String>,
    pub user_id: Option<i64>,
    #[serde(default)]
    pub member_ids: Vec<i64>,
    pub forum: Option<bool>,
}

pub async fn create_chat(
    State(state): State<AppState>,
    headers: HeaderMap,
    Json(req): Json<CreateChatReq>,
) -> ApiResult<(StatusCode, Json<Value>)> {
    let conn = state.db.lock().unwrap();
    let auth = auth_from_headers(&headers, &conn, &state.secret)?;
    let kind = req.kind.trim().to_ascii_lowercase();
    let now = now_ms();
    if kind == "dm" {
        let peer = req.user_id.ok_or_else(|| ApiError::bad_request("userId is required for dm"))?;
        if fetch_user(&conn, peer)?.is_none() {
            return Err(ApiError::not_found("peer user not found"));
        }
        let existing: Option<i64> = if peer == auth.id {
            conn.query_row(
                "SELECT c.id FROM chats c \
                 JOIN chat_members a ON a.chat_id = c.id AND a.user_id = ?1 \
                 WHERE c.kind = 'dm' AND (SELECT COUNT(*) FROM chat_members m WHERE m.chat_id = c.id) = 1 LIMIT 1",
                params![auth.id],
                |r| r.get(0),
            )
            .optional()?
        } else {
            conn.query_row(
                "SELECT c.id FROM chats c \
                 JOIN chat_members a ON a.chat_id = c.id AND a.user_id = ?1 \
                 JOIN chat_members b ON b.chat_id = c.id AND b.user_id = ?2 \
                 WHERE c.kind = 'dm' LIMIT 1",
                params![auth.id, peer],
                |r| r.get(0),
            )
            .optional()?
        };
        if let Some(cid) = existing {
            let chat = chat_json(&conn, cid, auth.id)?.ok_or_else(|| ApiError::internal("dm disappeared"))?;
            return Ok((StatusCode::OK, Json(json!({ "chat": chat }))));
        }
        conn.execute(
            "INSERT INTO chats (kind, owner_id, created_at, updated_at) VALUES ('dm', ?1, ?2, ?2)",
            params![auth.id, now],
        )?;
        let cid = conn.last_insert_rowid();
        if peer == auth.id {
            conn.execute(
                "INSERT INTO chat_members (chat_id, user_id, role, joined_at) VALUES (?1, ?2, 'member', ?3)",
                params![cid, auth.id, now],
            )?;
        } else {
            conn.execute(
                "INSERT INTO chat_members (chat_id, user_id, role, joined_at) VALUES (?1, ?2, 'member', ?3), (?1, ?4, 'member', ?3)",
                params![cid, auth.id, now, peer],
            )?;
        }
        let chat = chat_json(&conn, cid, auth.id)?.ok_or_else(|| ApiError::internal("dm disappeared"))?;
        let recipients = if peer == auth.id { vec![auth.id] } else { vec![auth.id, peer] };
        state.emit(recipients, json!({ "type": "chat.new", "data": { "chat": chat } }));
        return Ok((StatusCode::CREATED, Json(json!({ "chat": chat }))));
    }

    if kind != "group" && kind != "channel" {
        return Err(ApiError::bad_request("kind must be dm, group or channel"));
    }
    let title = req.title.as_deref().map(str::trim).unwrap_or("").to_string();
    if title.is_empty() || title.chars().count() > 128 {
        return Err(ApiError::bad_request("title is required (1-128 chars)"));
    }
    let about = req.about.as_deref().unwrap_or("").trim().chars().take(255).collect::<String>();
    let username = if kind == "channel" {
        match req.username.as_deref().map(|s| s.trim().to_ascii_lowercase()).filter(|s| !s.is_empty()) {
            Some(u) => {
                if u.len() < 3 || u.len() > 32 || !u.chars().all(|c| c.is_ascii_alphanumeric() || c == '_') {
                    return Err(ApiError::bad_request("channel username must be 3-32 chars: a-z, 0-9, _"));
                }
                Some(u)
            }
            None => None,
        }
    } else {
        None
    };

    conn.execute(
        "INSERT INTO chats (kind, title, username, about, owner_id, created_at, updated_at, settings) VALUES (?1, ?2, ?3, ?4, ?5, ?6, ?6, ?7)",
        params![kind, title, username, about, auth.id, now, {
            let mut s = default_chat_settings();
            s["forum"] = json!(kind == "group" && req.forum.unwrap_or(false));
            s.to_string()
        }],
    )
    .map_err(|e| {
        if e.to_string().contains("UNIQUE") {
            ApiError::conflict("channel username already taken")
        } else {
            ApiError::from(e)
        }
    })?;
    let cid = conn.last_insert_rowid();
    conn.execute(
        "INSERT INTO chat_members (chat_id, user_id, role, joined_at) VALUES (?1, ?2, 'owner', ?3)",
        params![cid, auth.id, now],
    )?;
    ensure_permanent_invite(&conn, cid)?;
    let mut added = vec![auth.id];
    if kind == "group" {
        for uid in req.member_ids.iter().copied() {
            if uid == auth.id || added.contains(&uid) {
                continue;
            }
            if fetch_user(&conn, uid)?.is_none() {
                continue;
            }
            conn.execute(
                "INSERT OR IGNORE INTO chat_members (chat_id, user_id, role, joined_at) VALUES (?1, ?2, 'member', ?3)",
                params![cid, uid, now],
            )?;
            added.push(uid);
        }
    }
    write_audit_log(&conn, Some(auth.id), "chat.create", &format!("{kind}:{cid}:{title}"));
    for uid in &added {
        if let Some(chat) = chat_json(&conn, cid, *uid)? {
            state.emit(vec![*uid], json!({ "type": "chat.new", "data": { "chat": chat } }));
        }
    }
    let chat = chat_json(&conn, cid, auth.id)?.ok_or_else(|| ApiError::internal("chat disappeared"))?;
    Ok((StatusCode::CREATED, Json(json!({ "chat": chat }))))
}

#[derive(Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct AddMembersReq {
    pub user_ids: Vec<i64>,
}

pub async fn add_members(
    State(state): State<AppState>,
    headers: HeaderMap,
    Path(id): Path<i64>,
    Json(req): Json<AddMembersReq>,
) -> ApiResult<Json<Value>> {
    let conn = state.db.lock().unwrap();
    let auth = auth_from_headers(&headers, &conn, &state.secret)?;
    if !has_admin_right(&conn, id, auth.id, "inviteUsers")? {
        return Err(ApiError::forbidden("you do not have permission to add members"));
    }
    let now = now_ms();
    let mut added = Vec::new();
    for uid in req.user_ids {
        if fetch_user(&conn, uid)?.is_none() {
            continue;
        }
        if is_view_banned(&conn, id, uid)? {
            continue;
        }
        let changed = conn.execute(
            "INSERT OR IGNORE INTO chat_members (chat_id, user_id, role, joined_at) VALUES (?1, ?2, 'member', ?3)",
            params![id, uid, now],
        )?;
        if changed > 0 {
            write_chat_admin_event(&conn, id, auth.id, "participantJoin", json!({ "userId": uid }));
            added.push(uid);
        }
    }
    let all = member_ids(&conn, id)?;
    state.emit(all.clone(), json!({ "type": "member.update", "data": { "chatId": id, "added": added, "removed": [] } }));
    let mut out = Vec::new();
    for uid in &added {
        if let Some(c) = chat_json(&conn, id, *uid)? {
            state.emit(vec![*uid], json!({ "type": "chat.new", "data": { "chat": c } }));
            out.push(uid);
        }
    }
    Ok(Json(json!({ "ok": true, "added": out, "memberCount": all.len() })))
}

pub async fn remove_member(
    State(state): State<AppState>,
    headers: HeaderMap,
    Path((id, uid)): Path<(i64, i64)>,
) -> ApiResult<Json<Value>> {
    let conn = state.db.lock().unwrap();
    let auth = auth_from_headers(&headers, &conn, &state.secret)?;
    let my_role = member_role(&conn, id, auth.id)?.ok_or_else(|| ApiError::forbidden("not a member"))?;
    let target_role = member_role(&conn, id, uid)?.ok_or_else(|| ApiError::not_found("member not found"))?;
    if uid == auth.id {
        if my_role == "owner" {
            return Err(ApiError::bad_request("owner cannot leave before transferring ownership"));
        }
    } else {
        if !has_admin_right(&conn, id, auth.id, "banUsers")? {
            return Err(ApiError::forbidden("you do not have permission to remove members"));
        }
        if target_role == "owner" {
            return Err(ApiError::forbidden("the chat owner cannot be removed"));
        }
        if target_role == "admin" && my_role != "owner" {
            return Err(ApiError::forbidden("only the owner can remove an administrator"));
        }
    }
    let old_members = member_ids(&conn, id)?;
    conn.execute("DELETE FROM chat_members WHERE chat_id = ?1 AND user_id = ?2", params![id, uid])?;
    write_chat_admin_event(&conn, id, auth.id, "participantLeave", json!({ "userId": uid }));
    let remaining = member_ids(&conn, id)?;
    state.emit(remaining.clone(), json!({ "type": "member.update", "data": { "chatId": id, "removed": [uid] } }));
    state.emit(vec![uid], json!({ "type": "chat.deleted", "data": { "chatId": id } }));
    let _ = old_members;
    Ok(Json(json!({ "ok": true, "memberCount": remaining.len() })))
}

#[derive(Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct JoinChannelReq {
    pub username: String,
}

pub async fn join_channel(
    State(state): State<AppState>,
    headers: HeaderMap,
    Json(req): Json<JoinChannelReq>,
) -> ApiResult<Json<Value>> {
    let conn = state.db.lock().unwrap();
    let auth = auth_from_headers(&headers, &conn, &state.secret)?;
    let username = req.username.trim().trim_start_matches('@').to_ascii_lowercase();
    let target: Option<(i64, Option<String>)> = conn
        .query_row(
            "SELECT id, username FROM chats WHERE kind = 'channel' AND username = ?1",
            params![username],
            |r| Ok((r.get(0)?, r.get(1)?)),
        )
        .optional()?;
    let Some((cid, stored_username)) = target else { return Err(ApiError::not_found("channel not found")); };
    if !has_public_username(&conn, cid, stored_username.as_deref())? {
        return Err(ApiError::not_found("channel not found"));
    }
    let now = now_ms();
    if is_view_banned(&conn, cid, auth.id)? {
        return Err(ApiError::forbidden("you are banned from this channel"));
    }
    if member_role(&conn, cid, auth.id)?.is_none() {
        let settings = chat_settings(&conn, cid)?;
        if settings["joinByRequest"].as_bool().unwrap_or(false) {
            conn.execute(
                "INSERT OR IGNORE INTO chat_join_requests (chat_id, user_id, created_at) VALUES (?1, ?2, ?3)",
                params![cid, auth.id, now],
            )?;
            let admins: Vec<i64> = member_ids(&conn, cid)?
                .into_iter()
                .filter(|uid| {
                    has_admin_right(&conn, cid, *uid, "inviteUsers").unwrap_or(false)
                        || has_admin_right(&conn, cid, *uid, "banUsers").unwrap_or(false)
                })
                .collect();
            state.emit(
                admins,
                json!({ "type": "joinRequest.update", "data": { "chatId": cid, "userId": auth.id } }),
            );
            return Ok(Json(json!({ "ok": true, "pending": true, "chatId": cid, "chat": null })));
        }
    }
    let joined = conn.execute(
        "INSERT OR IGNORE INTO chat_members (chat_id, user_id, role, joined_at) VALUES (?1, ?2, 'member', ?3)",
        params![cid, auth.id, now],
    )?;
    if joined > 0 {
        write_chat_admin_event(&conn, cid, auth.id, "participantJoin", json!({ "userId": auth.id }));
    }
    let all = member_ids(&conn, cid)?;
    let chat = chat_json(&conn, cid, auth.id)?;
    if let Some(ref c) = chat {
        state.emit(vec![auth.id], json!({ "type": "chat.new", "data": { "chat": c } }));
        state.emit(all, json!({ "type": "member.update", "data": { "chatId": cid } }));
    }
    Ok(Json(json!({ "ok": true, "chatId": cid, "chat": chat })))
}

#[derive(Deserialize)]
pub struct JoinRequestAction {
    #[serde(default)]
    pub approve: bool,
}

/// Approve or dismiss a pending join request. Approving adds the user with the
/// normal member role; dismissing only removes the request.
pub async fn decide_join_request(
    State(state): State<AppState>,
    headers: HeaderMap,
    Path((id, uid)): Path<(i64, i64)>,
    Json(req): Json<JoinRequestAction>,
) -> ApiResult<Json<Value>> {
    let conn = state.db.lock().unwrap();
    let auth = auth_from_headers(&headers, &conn, &state.secret)?;
    let role = member_role(&conn, id, auth.id)?.ok_or_else(|| ApiError::forbidden("not a member"))?;
    if role != "owner"
        && !has_admin_right(&conn, id, auth.id, "inviteUsers")?
        && !has_admin_right(&conn, id, auth.id, "banUsers")?
    {
        return Err(ApiError::forbidden("you do not have permission to manage join requests"));
    }
    let pending: Option<(i64, String)> = conn
        .query_row(
            "SELECT created_at, link FROM chat_join_requests WHERE chat_id = ?1 AND user_id = ?2",
            params![id, uid],
            |r| Ok((r.get(0)?, r.get(1)?)),
        )
        .optional()?;
    let Some((_, pending_link)) = pending else {
        return Err(ApiError::not_found("join request not found"));
    };
    if req.approve && is_view_banned(&conn, id, uid)? {
        return Err(ApiError::forbidden("this user is banned from the chat"));
    }
    let now = now_ms();
    conn.execute("DELETE FROM chat_join_requests WHERE chat_id = ?1 AND user_id = ?2", params![id, uid])?;
    let mut chat = Value::Null;
    if req.approve {
        let joined = conn.execute(
            "INSERT OR IGNORE INTO chat_members (chat_id, user_id, role, joined_at) VALUES (?1, ?2, 'member', ?3)",
            params![id, uid, now],
        )?;
        if joined > 0 {
            write_chat_admin_event(&conn, id, auth.id, "participantJoin", json!({ "userId": uid }));
        }
        if !pending_link.is_empty() {
            conn.execute(
                "INSERT INTO chat_invite_importers (chat_id, link, user_id, date, approved_by) VALUES (?1, ?2, ?3, ?4, ?5) \
                 ON CONFLICT(chat_id, link, user_id) DO UPDATE SET date = excluded.date, approved_by = excluded.approved_by",
                params![id, pending_link, uid, now, auth.id],
            )?;
        }
        let members = member_ids(&conn, id)?;
        if let Some(c) = chat_json(&conn, id, uid)? {
            chat = c.clone();
            state.emit(vec![uid], json!({ "type": "chat.new", "data": { "chat": c } }));
        }
        state.emit(members, json!({ "type": "member.update", "data": { "chatId": id } }));
        write_audit_log(&conn, Some(auth.id), "chat.joinRequest.approve", &format!("{id}:{uid}"));
    } else {
        write_audit_log(&conn, Some(auth.id), "chat.joinRequest.dismiss", &format!("{id}:{uid}"));
    }
    let admins: Vec<i64> = member_ids(&conn, id)?
        .into_iter()
        .filter(|member| {
            has_admin_right(&conn, id, *member, "inviteUsers").unwrap_or(false)
                || has_admin_right(&conn, id, *member, "banUsers").unwrap_or(false)
        })
        .collect();
    state.emit(
        admins,
        json!({ "type": "joinRequest.update", "data": { "chatId": id, "userId": uid } }),
    );
    Ok(Json(json!({ "ok": true, "approved": req.approve, "chatId": id, "userId": uid, "chat": chat })))
}

#[derive(Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct UpdateChatReq {
    pub title: Option<String>,
    pub about: Option<String>,
    pub username: Option<String>,
}

pub async fn update_chat(
    State(state): State<AppState>,
    headers: HeaderMap,
    Path(id): Path<i64>,
    Json(req): Json<UpdateChatReq>,
) -> ApiResult<Json<Value>> {
    let conn = state.db.lock().unwrap();
    let auth = auth_from_headers(&headers, &conn, &state.secret)?;
    let (kind, old_title, old_about, old_username): (String, String, String, Option<String>) = conn
        .query_row(
            "SELECT kind, title, about, username FROM chats WHERE id = ?1",
            params![id],
            |r| Ok((r.get(0)?, r.get(1)?, r.get(2)?, r.get(3)?)),
        )
        .optional()?
        .ok_or_else(|| ApiError::not_found("chat not found"))?;
    if kind == "dm" {
        return Err(ApiError::bad_request("dm cannot be edited"));
    }
    if !has_admin_right(&conn, id, auth.id, "changeInfo")? {
        return Err(ApiError::forbidden("you do not have permission to edit chat info"));
    }
    let prev_title = old_title.clone();
    let prev_about = old_about.clone();
    let prev_username = old_username.clone();
    let title = match req.title {
        Some(t) => {
            let t = t.trim().to_string();
            if t.is_empty() || t.chars().count() > 128 {
                return Err(ApiError::bad_request("title must be 1-128 chars"));
            }
            t
        }
        None => old_title,
    };
    let about = match req.about {
        Some(a) => a.trim().chars().take(255).collect::<String>(),
        None => old_about,
    };
    let username = match req.username {
        Some(u) => {
            if kind != "channel" {
                return Err(ApiError::bad_request("only channels have usernames"));
            }
            let trimmed = u.trim().trim_start_matches('@').to_ascii_lowercase();
            if trimmed.is_empty() {
                None
            } else {
                Some(normalize_username_value(&trimmed)?)
            }
        }
        None => old_username,
    };
    let new_title = title.clone();
    let new_about = about.clone();
    let new_username = username.clone();
    conn.execute(
        "UPDATE chats SET title = ?1, about = ?2, username = ?3, updated_at = ?4 WHERE id = ?5",
        params![title, about, username, now_ms(), id],
    )
    .map_err(|e| {
        if e.to_string().contains("UNIQUE") {
            ApiError::conflict("channel username already taken")
        } else {
            ApiError::from(e)
        }
    })?;
    write_audit_log(&conn, Some(auth.id), "chat.update", &format!("{kind}:{id}:{new_title}"));
    if prev_title != new_title {
        write_chat_admin_event(&conn, id, auth.id, "title", json!({"prev": prev_title, "new": new_title}));
    }
    if prev_about != new_about {
        write_chat_admin_event(&conn, id, auth.id, "about", json!({"prev": prev_about, "new": new_about}));
    }
    if prev_username != new_username {
        write_chat_admin_event(&conn, id, auth.id, "username", json!({"prev": prev_username, "new": new_username}));
    }
    let members = member_ids(&conn, id)?;
    for uid in &members {
        if let Some(c) = chat_json(&conn, id, *uid)? {
            state.emit(vec![*uid], json!({ "type": "chat.update", "data": { "chat": c } }));
        }
    }
    let chat = chat_json(&conn, id, auth.id)?.ok_or_else(|| ApiError::internal("chat disappeared"))?;
    Ok(Json(json!({ "chat": chat })))
}

pub async fn delete_chat(
    State(state): State<AppState>,
    headers: HeaderMap,
    Path(id): Path<i64>,
) -> ApiResult<Json<Value>> {
    let conn = state.db.lock().unwrap();
    let auth = auth_from_headers(&headers, &conn, &state.secret)?;
    let (kind, owner_id): (String, i64) = conn
        .query_row("SELECT kind, owner_id FROM chats WHERE id = ?1", params![id], |r| Ok((r.get(0)?, r.get(1)?)))
        .optional()?
        .ok_or_else(|| ApiError::not_found("chat not found"))?;
    if kind == "dm" {
        return Err(ApiError::bad_request("dm cannot be deleted this way"));
    }
    if owner_id != auth.id {
        return Err(ApiError::forbidden("only owner can delete the chat"));
    }
    let members = member_ids(&conn, id)?;
    conn.execute("DELETE FROM chats WHERE id = ?1", params![id])?;
    write_audit_log(&conn, Some(auth.id), "chat.delete", &format!("{kind}:{id}"));
    drop(conn);
    state.emit(members, json!({ "type": "chat.deleted", "data": { "chatId": id } }));
    Ok(Json(json!({ "ok": true })))
}

#[derive(Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct SetAdminReq {
    pub admin: Option<bool>,
    pub role: Option<String>,
    pub rights: Option<Value>,
    pub rank: Option<String>,
}

pub async fn set_admin(
    State(state): State<AppState>,
    headers: HeaderMap,
    Path((id, uid)): Path<(i64, i64)>,
    Json(req): Json<SetAdminReq>,
) -> ApiResult<Json<Value>> {
    let conn = state.db.lock().unwrap();
    let auth = auth_from_headers(&headers, &conn, &state.secret)?;
    let my_role = member_role(&conn, id, auth.id)?.ok_or_else(|| ApiError::forbidden("not a member"))?;
    if my_role != "owner" && !has_admin_right(&conn, id, auth.id, "addAdmins")? {
        return Err(ApiError::forbidden("you do not have permission to manage admins"));
    }
    let target_role = member_role(&conn, id, uid)?.ok_or_else(|| ApiError::not_found("member not found"))?;
    if target_role == "owner" || uid == auth.id {
        return Err(ApiError::bad_request("owner role cannot be changed"));
    }
    if req.role.as_deref() == Some("owner") {
        return Err(ApiError::bad_request("use transfer-owner to transfer ownership"));
    }
    if my_role != "owner" && (target_role == "admin" || req.rank.is_some()) {
        return Err(ApiError::forbidden("only the owner can modify administrators"));
    }
    let make_admin = req.admin.unwrap_or_else(|| req.role.as_deref() == Some("admin"));
    let new_role = if make_admin { "admin" } else { "member" };
    let rights = if make_admin {
        let wanted = match &req.rights {
            Some(v) => clean_rights(Some(v), ADMIN_RIGHT_KEYS),
            None => default_admin_rights(),
        };
        if my_role != "owner" {
            let mine = effective_admin_rights(&conn, id, auth.id)?;
            if let Some(obj) = wanted.as_object() {
                for key in obj.keys() {
                    if !mine.get(key).and_then(|v| v.as_bool()).unwrap_or(false) {
                        return Err(ApiError::forbidden("you cannot grant permissions you do not have"));
                    }
                }
            }
        }
        wanted
    } else {
        json!({})
    };
    let rank: String = req.rank.unwrap_or_default().trim().chars().take(16).collect();
    conn.execute(
        "UPDATE chat_members SET role = ?1, admin_rights = ?2, rank = ?3 WHERE chat_id = ?4 AND user_id = ?5",
        params![new_role, rights.to_string(), rank, id, uid],
    )?;
    write_audit_log(&conn, Some(auth.id), "chat.admin", &format!("{id}:{uid}:{new_role}:{rights}"));
    let all = member_ids(&conn, id)?;
    state.emit(all, json!({ "type": "member.update", "data": { "chatId": id, "admin": uid, "role": new_role, "rights": rights, "rank": rank } }));
    Ok(Json(json!({ "ok": true, "role": new_role, "rights": rights, "rank": rank })))
}

#[derive(Deserialize)]
pub struct ChannelSearchQuery {
    pub q: Option<String>,
}

pub async fn search_channels(
    State(state): State<AppState>,
    headers: HeaderMap,
    Query(q): Query<ChannelSearchQuery>,
) -> ApiResult<Json<Value>> {
    let conn = state.db.lock().unwrap();
    let auth = auth_from_headers(&headers, &conn, &state.secret)?;
    let raw = q.q.unwrap_or_default();
    let query = raw.trim().trim_start_matches('@').to_ascii_lowercase();
    let mut ids: Vec<i64> = Vec::new();
    if query.is_empty() {
        let mut stmt = conn.prepare(
            "SELECT id FROM chats WHERE kind = 'channel' AND username IS NOT NULL AND username != '' ORDER BY updated_at DESC, id DESC LIMIT 50",
        )?;
        let rows = stmt.query_map([], |r| r.get::<_, i64>(0))?;
        for x in rows.flatten() { ids.push(x); }
    } else {
        let like = format!("%{}%", query);
        let mut stmt = conn.prepare(
            "SELECT id FROM chats WHERE kind = 'channel' AND username IS NOT NULL AND username != '' \
             AND (lower(username) LIKE ?1 OR lower(title) LIKE ?1) ORDER BY updated_at DESC, id DESC LIMIT 50",
        )?;
        let rows = stmt.query_map(params![like], |r| r.get::<_, i64>(0))?;
        for x in rows.flatten() { ids.push(x); }
    }
    let mut chats = Vec::new();
    for cid in ids {
        let username: Option<String> = conn
            .query_row("SELECT username FROM chats WHERE id = ?1", params![cid], |r| r.get(0))
            .optional()?
            .flatten();
        if !has_public_username(&conn, cid, username.as_deref())? {
            continue;
        }
        if let Some(c) = chat_json(&conn, cid, auth.id)? {
            chats.push(crate::repo::redact_public_chat(c));
        }
    }
    Ok(Json(json!({ "chats": chats })))
}

#[derive(Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct ReadReq {
    pub last_read_id: Option<i64>,
}

pub async fn mark_read(
    State(state): State<AppState>,
    headers: HeaderMap,
    Path(id): Path<i64>,
    Json(req): Json<ReadReq>,
) -> ApiResult<Json<Value>> {
    let conn = state.db.lock().unwrap();
    let auth = auth_from_headers(&headers, &conn, &state.secret)?;
    member_role(&conn, id, auth.id)?.ok_or_else(|| ApiError::forbidden("not a member"))?;
    let max_id: i64 = conn
        .query_row("SELECT COALESCE(MAX(id), 0) FROM messages WHERE chat_id = ?1", params![id], |r| r.get(0))?;
    let target = req.last_read_id.unwrap_or(max_id).clamp(0, max_id);
    let read_at = crate::repo::now_ms();
    conn.execute(
        "UPDATE chat_members SET last_read_id = MAX(last_read_id, ?1), \
         last_read_at = CASE WHEN ?1 > last_read_id THEN ?4 \
                             WHEN last_read_at = 0 AND ?1 > 0 THEN ?4 \
                             ELSE last_read_at END \
         WHERE chat_id = ?2 AND user_id = ?3",
        params![target, id, auth.id, read_at],
    )?;
    let actual_read: i64 = conn
        .query_row("SELECT last_read_id FROM chat_members WHERE chat_id = ?1 AND user_id = ?2", params![id, auth.id], |r| r.get(0))
        .unwrap_or(target);
    let members = member_ids(&conn, id)?;
    state.emit(
        members,
        json!({ "type": "read.update", "data": { "chatId": id, "userId": auth.id, "lastReadId": actual_read } }),
    );
    Ok(Json(json!({ "ok": true, "lastReadId": actual_read })))
}


#[derive(Deserialize)]
pub struct MessageViewsReq {
    pub ids: Vec<i64>,
}

/// Who has actually read up to this message. The server already records the
/// highest read message and read time for every member, so this is derived
/// from that state rather than exposing the private read cursor itself.
pub async fn message_readers(
    State(state): State<AppState>,
    headers: HeaderMap,
    Path((id, mid)): Path<(i64, i64)>,
) -> ApiResult<Json<Value>> {
    let conn = state.db.lock().unwrap();
    let auth = auth_from_headers(&headers, &conn, &state.secret)?;
    member_role(&conn, id, auth.id)?.ok_or_else(|| ApiError::forbidden("not a member"))?;
    let sender: Option<i64> = conn
        .query_row(
            "SELECT sender_id FROM messages WHERE id = ?1 AND chat_id = ?2",
            params![mid, id],
            |r| r.get(0),
        )
        .optional()?;
    let Some(sender) = sender else {
        return Err(ApiError::not_found("message not found"));
    };
    let mut readers = Vec::new();
    {
        let mut stmt = conn.prepare(
            "SELECT user_id, last_read_at FROM chat_members \
             WHERE chat_id = ?1 AND user_id != ?2 AND last_read_id >= ?3 \
             ORDER BY last_read_at ASC, user_id ASC",
        )?;
        let rows = stmt.query_map(params![id, sender, mid], |r| {
            Ok((r.get::<_, i64>(0)?, r.get::<_, i64>(1)?))
        })?;
        for row in rows {
            let (uid, read_at) = row?;
            if uid != auth.id && !privacy_allows(&conn, uid, auth.id, "TL_inputPrivacyKeyReadReceipts") {
                continue;
            }
            readers.push(json!({ "userId": uid, "date": read_at / 1000 }));
        }
    }
    Ok(Json(json!({ "readers": readers })))
}

/// Return per-message view/forward counters. Reads are real read cursors and
/// forwards are real persisted forwarded copies, not fabricated zeroes.
pub async fn message_views(
    State(state): State<AppState>,
    headers: HeaderMap,
    Path(id): Path<i64>,
    Json(req): Json<MessageViewsReq>,
) -> ApiResult<Json<Value>> {
    let conn = state.db.lock().unwrap();
    let auth = auth_from_headers(&headers, &conn, &state.secret)?;
    member_role(&conn, id, auth.id)?.ok_or_else(|| ApiError::forbidden("not a member"))?;
    let mut views = Vec::new();
    for mid in req.ids.iter().take(100) {
        let sender: Option<i64> = conn
            .query_row(
                "SELECT sender_id FROM messages WHERE id = ?1 AND chat_id = ?2",
                params![mid, id],
                |r| r.get(0),
            )
            .optional()?;
        let mut count: i64 = 0;
        let mut forwards: i64 = 0;
        if let Some(sender) = sender {
            count = conn.query_row(
                "SELECT COUNT(*) FROM chat_members \
                 WHERE chat_id = ?1 AND user_id != ?2 AND last_read_id >= ?3",
                params![id, sender, mid],
                |r| r.get(0),
            )?;
            forwards = conn.query_row(
                "SELECT COUNT(*) FROM messages \
                 WHERE forward_from_chat_id = ?1 AND forward_from_message_id = ?2 \
                   AND deleted_at IS NULL",
                params![id, mid],
                |r| r.get(0),
            )?;
        }
        views.push(json!({ "messageId": mid, "views": count, "forwards": forwards }));
    }
    Ok(Json(json!({ "views": views })))
}

/// Number of distinct other members with at least one live WebSocket right now.
pub async fn chat_onlines(
    State(state): State<AppState>,
    headers: HeaderMap,
    Path(id): Path<i64>,
) -> ApiResult<Json<Value>> {
    let (uid, members) = {
        let conn = state.db.lock().unwrap();
        let auth = auth_from_headers(&headers, &conn, &state.secret)?;
        member_role(&conn, id, auth.id)?.ok_or_else(|| ApiError::forbidden("not a member"))?;
        let visible: Vec<i64> = member_ids(&conn, id)?
            .into_iter()
            .filter(|other| *other != auth.id && privacy_allows(&conn, *other, auth.id, "TL_inputPrivacyKeyStatusTimestamp"))
            .collect();
        (auth.id, visible)
    };
    let online = state.online.lock().unwrap();
    let count = members
        .into_iter()
        .filter(|other| *other != uid && online.get(other).copied().unwrap_or(0) > 0)
        .count();
    Ok(Json(json!({ "onlines": count })))
}

pub async fn typing(
    State(state): State<AppState>,
    headers: HeaderMap,
    Path(id): Path<i64>,
) -> ApiResult<Json<Value>> {
    let conn = state.db.lock().unwrap();
    let auth = auth_from_headers(&headers, &conn, &state.secret)?;
    member_role(&conn, id, auth.id)?.ok_or_else(|| ApiError::forbidden("not a member"))?;
    let members: Vec<i64> = member_ids(&conn, id)?.into_iter().filter(|u| *u != auth.id).collect();
    state.emit(
        members,
        json!({ "type": "typing", "data": { "chatId": id, "userId": auth.id, "displayName": auth.display_name } }),
    );
    Ok(Json(json!({ "ok": true })))
}

#[derive(Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct HistoryQuery {
    pub before_id: Option<i64>,
    pub limit: Option<i64>,
    pub offset_id: Option<i64>,
    pub add_offset: Option<i64>,
}

pub async fn list_messages(
    State(state): State<AppState>,
    headers: HeaderMap,
    Path(id): Path<i64>,
    Query(q): Query<HistoryQuery>,
) -> ApiResult<Json<Value>> {
    let conn = state.db.lock().unwrap();
    let auth = auth_from_headers(&headers, &conn, &state.secret)?;
    ensure_member_can_view(&conn, id, auth.id)?;
    let limit = q.limit.unwrap_or(50).clamp(1, 100);
    let now = now_ms();
    let _ = conn.execute("DELETE FROM messages WHERE expires_at IS NOT NULL AND expires_at <= ?1", params![now]);
    let total: i64 = conn.query_row(
        "SELECT COUNT(*) FROM messages m WHERE m.chat_id = ?1 AND m.deleted_at IS NULL \
         AND (m.scheduled_at = 0 OR m.scheduled_at <= ?3) \
         AND NOT EXISTS (SELECT 1 FROM message_hidden mh WHERE mh.message_id = m.id AND mh.user_id = ?2)",
        params![id, auth.id, now],
        |r| r.get(0),
    )?;
    let take: Vec<i64>;
    let has_more: bool;
    if q.offset_id.is_some() || q.add_offset.is_some() {
        // Telegram messages.getHistory pagination: list is newest-first, offset from
        // the beginning up to offset_id (inclusive), then add_offset (may be negative).
        let offset_id = q.offset_id.unwrap_or(0);
        let add_offset = q.add_offset.unwrap_or(0);
        let base: i64 = if offset_id > 0 {
            conn.query_row(
                "SELECT COUNT(*) FROM messages m WHERE m.chat_id = ?1 AND m.deleted_at IS NULL AND m.id >= ?2 \
                 AND (m.scheduled_at = 0 OR m.scheduled_at <= ?4) \
                 AND NOT EXISTS (SELECT 1 FROM message_hidden mh WHERE mh.message_id = m.id AND mh.user_id = ?3)",
                params![id, offset_id, auth.id, now],
                |r| r.get(0),
            )?
        } else {
            0
        };
        let skip = (base + add_offset).max(0);
        let mut stmt = conn.prepare(
            "SELECT m.id FROM messages m WHERE m.chat_id = ?1 AND m.deleted_at IS NULL \
             AND (m.scheduled_at = 0 OR m.scheduled_at <= ?5) \
             AND NOT EXISTS (SELECT 1 FROM message_hidden mh WHERE mh.message_id = m.id AND mh.user_id = ?4) \
             ORDER BY m.id DESC LIMIT ?2 OFFSET ?3",
        )?;
        let ids: Vec<i64> = stmt
            .query_map(params![id, limit + 1, skip, auth.id, now], |r| r.get(0))?
            .filter_map(|x| x.ok())
            .collect();
        has_more = ids.len() as i64 > limit;
        take = ids.into_iter().take(limit as usize).collect();
    } else {
        let before = q.before_id.unwrap_or(i64::MAX);
        let mut stmt = conn.prepare(
            "SELECT m.id FROM messages m WHERE m.chat_id = ?1 AND m.deleted_at IS NULL AND m.id < ?2 \
             AND (m.scheduled_at = 0 OR m.scheduled_at <= ?5) \
             AND NOT EXISTS (SELECT 1 FROM message_hidden mh WHERE mh.message_id = m.id AND mh.user_id = ?4) \
             ORDER BY m.id DESC LIMIT ?3",
        )?;
        let ids: Vec<i64> = stmt
            .query_map(params![id, before, limit + 1, auth.id, now], |r| r.get(0))?
            .filter_map(|x| x.ok())
            .collect();
        has_more = ids.len() as i64 > limit;
        take = ids.into_iter().take(limit as usize).collect();
    }
    let mut messages = Vec::new();
    for mid in take.into_iter().rev() {
        if let Some(m) = message_json(&conn, mid, false)? {
            messages.push(m);
        }
    }
    Ok(Json(json!({ "messages": messages, "hasMore": has_more, "total": total })))
}

#[derive(Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct SendMessageReq {
    pub text: Option<String>,
    pub client_msg_id: Option<String>,
    pub reply_to_id: Option<i64>,
    pub grouped_id: Option<i64>,
    pub media_id: Option<i64>,
    pub video_media_id: Option<i64>,
    #[serde(rename = "type")]
    pub msg_type: Option<String>,
    pub ttl_seconds: Option<i64>,
    pub burn_mode: Option<String>,
    pub view_once: Option<bool>,
    pub silent: Option<bool>,
    pub schedule_date: Option<i64>,
    pub topic_id: Option<i64>,
}

#[derive(Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct ListTopicMessagesQuery {
    pub topic_id: Option<i64>,
    pub limit: Option<i64>,
    pub offset_id: Option<i64>,
    pub add_offset: Option<i64>,
}

pub async fn send_message(
    State(state): State<AppState>,
    headers: HeaderMap,
    Path(id): Path<i64>,
    Json(req): Json<SendMessageReq>,
) -> ApiResult<(StatusCode, Json<Value>)> {
    let conn = state.db.lock().unwrap();
    let auth = auth_from_headers(&headers, &conn, &state.secret)?;
    let role = ensure_member_can_view(&conn, id, auth.id)?;
    let kind: String = conn.query_row("SELECT kind FROM chats WHERE id = ?1", params![id], |r| r.get(0))?;
    assert_dm_not_blocked(&conn, id, auth.id)?;
    let now = now_ms();
    let silent = req.silent.unwrap_or(false);
    let schedule_ms = req.schedule_date.unwrap_or(0);
    let scheduled_at = if schedule_ms > now { schedule_ms } else { 0 };
    if kind == "channel" && role != "owner" && !has_admin_right(&conn, id, auth.id, "postMessages")? {
        return Err(ApiError::forbidden("you do not have permission to post in this channel"));
    }
    let text = req.text.unwrap_or_default();
    if text.len() > 100_000 {
        return Err(ApiError::bad_request("message too long"));
    }
    let msg_type = req.msg_type.unwrap_or_else(|| if req.media_id.is_some() { "file".into() } else { "text".into() });
    if !["text", "photo", "video", "voice", "video_note", "file", "gif"].contains(&msg_type.as_str()) {
        return Err(ApiError::bad_request("invalid message type"));
    }
    if text.trim().is_empty() && req.media_id.is_none() {
        return Err(ApiError::bad_request("text or mediaId is required"));
    }
    if kind != "dm" && role == "member" {
        let banned = effective_banned_rights(&conn, id, auth.id)?;
        let flag = |k: &str| banned.get(k).and_then(|v| v.as_bool()).unwrap_or(false);
        let denied = if flag("sendMessages") {
            true
        } else if req.media_id.is_none() {
            flag("sendPlain")
        } else {
            flag("sendMedia")
                || match msg_type.as_str() {
                    "photo" => flag("sendPhotos"),
                    "video" => flag("sendVideos"),
                    "voice" => flag("sendVoices"),
                    "video_note" => flag("sendRoundvideos"),
                    "gif" => flag("sendGifs"),
                    "file" => flag("sendDocs"),
                    _ => false,
                }
        };
        if denied {
            return Err(ApiError::forbidden("you are not allowed to send this type of message in this chat"));
        }
        let slow = chat_settings(&conn, id)?.get("slowMode").and_then(|v| v.as_i64()).unwrap_or(0);
        if slow > 0 {
            let last: i64 = conn
                .query_row(
                    "SELECT COALESCE(MAX(created_at), 0) FROM messages WHERE chat_id = ?1 AND sender_id = ?2 AND deleted_at IS NULL AND (scheduled_at = 0 OR scheduled_at <= ?3)",
                    params![id, auth.id, now],
                    |r| r.get(0),
                )
                .unwrap_or(0);
            let now = now_ms();
            if last > 0 && now - last < slow * 1000 {
                let wait = ((slow * 1000 - (now - last)) / 1000).max(1);
                return Err(ApiError::bad_request(format!("slow mode: please wait {wait}s before sending again")));
            }
        }
    }
    if let Some(mid) = req.reply_to_id {
        let exists: Option<i64> = conn
            .query_row("SELECT id FROM messages WHERE id = ?1 AND chat_id = ?2 AND deleted_at IS NULL AND (scheduled_at = 0 OR scheduled_at <= ?3)", params![mid, id, now], |r| r.get(0))
            .optional()?;
        if exists.is_none() {
            return Err(ApiError::bad_request("replyToId not found in this chat"));
        }
    }
    for (mid, label) in [(req.media_id, "mediaId"), (req.video_media_id, "videoMediaId")] {
        let Some(mid) = mid else { continue };
        let owner: Option<i64> = conn.query_row("SELECT owner_id FROM media WHERE id = ?1", params![mid], |r| r.get(0)).optional()?;
        match owner {
            None => return Err(ApiError::bad_request(format!("{label} not found"))),
            Some(owner) if owner != auth.id => return Err(ApiError::forbidden(format!("{label} belongs to another user"))),
            _ => {}
        }
    }
    if let Some(cid) = req.client_msg_id.as_deref() {
        let existing: Option<i64> = conn
            .query_row(
                "SELECT id FROM messages WHERE chat_id = ?1 AND sender_id = ?2 AND client_msg_id = ?3",
                params![id, auth.id, cid],
                |r| r.get(0),
            )
            .optional()?;
        if let Some(mid) = existing {
            let msg = message_json(&conn, mid, false)?.ok_or_else(|| ApiError::internal("message disappeared"))?;
            return Ok((StatusCode::OK, Json(msg)));
        }
    }
    let chat_ttl: i64 = conn.query_row("SELECT ttl_period FROM chats WHERE id = ?1", params![id], |r| r.get(0)).unwrap_or(0);
    let ttl_seconds = req.ttl_seconds.unwrap_or(0).max(0);
    let effective_ttl = if ttl_seconds > 0 { ttl_seconds } else { chat_ttl.max(0) };
    let mut topic_id = req.topic_id.unwrap_or(0).max(0);
    if kind == "dm" || topic_id == 1 {
        topic_id = 0;
    }
    if topic_id > 1 {
        let is_forum = chat_settings(&conn, id)?.get("forum").and_then(Value::as_bool).unwrap_or(false);
        if is_forum {
            let topic: Option<i64> = conn
                .query_row("SELECT closed FROM forum_topics WHERE chat_id = ?1 AND id = ?2 AND hidden = 0", params![id, topic_id], |r| r.get(0))
                .optional()?;
            let Some(closed) = topic else { return Err(ApiError::bad_request("topic not found")); };
            if closed != 0 && role == "member" && !has_admin_right(&conn, id, auth.id, "manageTopics")? {
                return Err(ApiError::forbidden("this topic is closed"));
            }
        } else {
            return Err(ApiError::bad_request("topics are not enabled in this chat"));
        }
    }
    let delivery_base = if scheduled_at > 0 { scheduled_at } else { now };
    let expires_at: Option<i64> = if effective_ttl > 0 { Some(delivery_base + effective_ttl * 1000) } else { None };
    conn.execute(
        "INSERT INTO messages (chat_id, sender_id, type, text, media_id, video_media_id, reply_to_id, grouped_id, client_msg_id, created_at, ttl_seconds, expires_at, silent, scheduled_at, topic_id) \
         VALUES (?1, ?2, ?3, ?4, ?5, ?6, ?7, ?8, ?9, ?10, ?11, ?12, ?13, ?14, ?15)",
        params![id, auth.id, msg_type, text, req.media_id, req.video_media_id, req.reply_to_id, req.grouped_id, req.client_msg_id, now, effective_ttl, expires_at, silent, scheduled_at, topic_id],
    )?;
    let mid = conn.last_insert_rowid();
    crate::log::info(
        "MSG",
        format!("new message id={} chat={} sender={} type={} chars={}", mid, id, auth.id, msg_type, text.chars().count()),
    );
    conn.execute(
        "INSERT INTO message_versions (message_id, version, text, editor_id, created_at) VALUES (?1, 1, ?2, ?3, ?4)",
        params![mid, text, auth.id, now],
    )?;
    if scheduled_at == 0 {
        conn.execute("UPDATE chats SET updated_at = ?1 WHERE id = ?2", params![now, id])?;
    }
    let msg = message_json(&conn, mid, false)?.ok_or_else(|| ApiError::internal("message disappeared"))?;
    if scheduled_at == 0 {
        let members = member_ids(&conn, id)?;
        let payload = json!({ "type": "message.new", "data": { "chatId": id, "message": msg } });
        state.emit(members.clone(), payload);
    }
    Ok((StatusCode::CREATED, Json(msg)))
}

#[derive(Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct ChatTtlReq {
    pub period: i64,
}

pub async fn set_chat_ttl(
    State(state): State<AppState>,
    headers: HeaderMap,
    Path(id): Path<i64>,
    Json(req): Json<ChatTtlReq>,
) -> ApiResult<Json<Value>> {
    let conn = state.db.lock().unwrap();
    let auth = auth_from_headers(&headers, &conn, &state.secret)?;
    let role = member_role(&conn, id, auth.id)?.ok_or_else(|| ApiError::forbidden("not a member"))?;
    if role != "owner" && !has_admin_right(&conn, id, auth.id, "changeInfo")? {
        return Err(ApiError::forbidden("you do not have permission to change the auto-delete timer"));
    }
    let period = req.period.clamp(0, 366 * 24 * 3600);
    conn.execute("UPDATE chats SET ttl_period = ?1, updated_at = ?2 WHERE id = ?3", params![period, now_ms(), id])?;
    let chat = chat_json(&conn, id, auth.id)?.ok_or_else(|| ApiError::not_found("chat not found"))?;
    for uid in member_ids(&conn, id)? {
        if let Some(c) = chat_json(&conn, id, uid)? {
            state.emit(vec![uid], json!({ "type": "chat.update", "data": { "chat": c } }));
        }
    }
    Ok(Json(chat))
}


pub async fn list_scheduled(
    State(state): State<AppState>,
    headers: HeaderMap,
    Path(id): Path<i64>,
) -> ApiResult<Json<Value>> {
    let conn = state.db.lock().unwrap();
    let auth = auth_from_headers(&headers, &conn, &state.secret)?;
    ensure_member_can_view(&conn, id, auth.id)?;
    let now = now_ms();
    let ids: Vec<i64> = {
        let mut stmt = conn.prepare(
            "SELECT id FROM messages WHERE chat_id = ?1 AND sender_id = ?2 AND deleted_at IS NULL \
             AND scheduled_at > ?3 ORDER BY scheduled_at ASC, id ASC",
        )?;
        let rows = stmt.query_map(params![id, auth.id, now], |r| r.get(0))?;
        rows.filter_map(|x| x.ok()).collect()
    };
    let mut messages = Vec::new();
    for mid in ids {
        if let Some(msg) = message_json(&conn, mid, false)? {
            messages.push(msg);
        }
    }
    Ok(Json(json!({ "messages": messages })))
}

#[derive(Deserialize)]
pub struct ScheduledSendReq {
    pub ids: Vec<i64>,
}

pub async fn send_scheduled_now(
    State(state): State<AppState>,
    headers: HeaderMap,
    Path(id): Path<i64>,
    Json(req): Json<ScheduledSendReq>,
) -> ApiResult<Json<Value>> {
    let conn = state.db.lock().unwrap();
    let auth = auth_from_headers(&headers, &conn, &state.secret)?;
    ensure_member_can_view(&conn, id, auth.id)?;
    let now = now_ms();
    let mut sent = Vec::new();
    for mid in req.ids {
        let exists: Option<i64> = conn
            .query_row(
                "SELECT id FROM messages WHERE id = ?1 AND chat_id = ?2 AND sender_id = ?3 \
                 AND deleted_at IS NULL AND scheduled_at > ?4",
                params![mid, id, auth.id, now],
                |r| r.get(0),
            )
            .optional()?;
        let Some(mid) = exists else { continue };
        conn.execute(
            "UPDATE messages SET scheduled_at = 0, created_at = ?1 WHERE id = ?2",
            params![now, mid],
        )?;
        if let Some(msg) = message_json(&conn, mid, false)? {
            sent.push(msg);
        }
    }
    let members = member_ids(&conn, id)?;
    drop(conn);
    for msg in &sent {
        let mid = msg.get("id").and_then(Value::as_i64).unwrap_or(0);
        state.emit(
            members.clone(),
            json!({ "type": "message.new", "data": { "chatId": id, "message": msg } }),
        );
        state.emit(
            vec![auth.id],
            json!({ "type": "scheduled.delete", "data": { "chatId": id, "messageId": mid } }),
        );
    }
    Ok(Json(json!({ "messages": sent })))
}

/// Publish scheduled messages whose delivery time has arrived. The database
/// update is the claim, so a concurrent call cannot emit the same message twice.
pub fn deliver_due_scheduled(state: &AppState) {
    let now = now_ms();
    let mut due: Vec<(i64, i64, Value)> = Vec::new();
    {
        let Ok(conn) = state.db.lock() else { return };
        let ids: Vec<i64> = {
            let Ok(mut stmt) = conn.prepare(
                "SELECT id FROM messages WHERE scheduled_at > 0 AND scheduled_at <= ?1 \
                 AND deleted_at IS NULL ORDER BY scheduled_at ASC, id ASC LIMIT 50",
            ) else {
                return;
            };
            let Ok(rows) = stmt.query_map(params![now], |r| r.get(0)) else { return };
            rows.filter_map(|x| x.ok()).collect()
        };
        for mid in ids {
            let claimed = conn
                .execute(
                    "UPDATE messages SET scheduled_at = 0, created_at = ?1 \
                     WHERE id = ?2 AND scheduled_at > 0 AND scheduled_at <= ?1 AND deleted_at IS NULL",
                    params![now, mid],
                )
                .unwrap_or(0);
            if claimed != 1 {
                continue;
            }
            if let Ok(Some(msg)) = message_json(&conn, mid, false) {
                let chat_id = msg.get("chatId").and_then(Value::as_i64).unwrap_or(0);
                if chat_id > 0 {
                    due.push((chat_id, mid, msg));
                }
            }
        }
    }
    for (chat_id, mid, msg) in due {
        let members = {
            let Ok(conn) = state.db.lock() else { return };
            member_ids(&conn, chat_id).unwrap_or_default()
        };
        let sender_id = msg.get("senderId").and_then(Value::as_i64).unwrap_or(0);
        state.emit(
            members,
            json!({ "type": "message.new", "data": { "chatId": chat_id, "message": msg } }),
        );
        if sender_id > 0 {
            state.emit(
                vec![sender_id],
                json!({ "type": "scheduled.delete", "data": { "chatId": chat_id, "messageId": mid } }),
            );
        }
    }
}

#[derive(Deserialize)]
pub struct EditMessageReq {
    pub text: String,
}

pub async fn get_message(
    State(state): State<AppState>,
    headers: HeaderMap,
    Path(mid): Path<i64>,
) -> ApiResult<Json<Value>> {
    let conn = state.db.lock().unwrap();
    let auth = auth_from_headers(&headers, &conn, &state.secret)?;
    let msg = message_json(&conn, mid, false)?
        .ok_or_else(|| ApiError::not_found("message not found"))?;
    let chat_id = msg.get("chatId").and_then(|v| v.as_i64()).unwrap_or(0);
    ensure_member_can_view(&conn, chat_id, auth.id)?;
    let hidden: bool = conn.query_row(
        "SELECT EXISTS(SELECT 1 FROM message_hidden WHERE user_id = ?1 AND message_id = ?2)",
        params![auth.id, mid], |r| r.get(0),
    )?;
    if hidden {
        return Err(ApiError::not_found("message not found"));
    }
    let scheduled_at = msg.get("scheduledAt").and_then(Value::as_i64).unwrap_or(0);
    let sender_id = msg.get("senderId").and_then(Value::as_i64).unwrap_or(0);
    if scheduled_at > now_ms() && sender_id != auth.id {
        return Err(ApiError::not_found("message not found"));
    }
    Ok(Json(msg))
}

pub async fn edit_message(
    State(state): State<AppState>,
    headers: HeaderMap,
    Path(mid): Path<i64>,
    Json(req): Json<EditMessageReq>,
) -> ApiResult<Json<Value>> {
    let conn = state.db.lock().unwrap();
    let auth = auth_from_headers(&headers, &conn, &state.secret)?;
    let row: Option<(i64, i64, Option<i64>, i64, i64)> = conn
        .query_row(
            "SELECT chat_id, sender_id, deleted_at, version, scheduled_at FROM messages WHERE id = ?1",
            params![mid],
            |r| Ok((r.get(0)?, r.get(1)?, r.get(2)?, r.get(3)?, r.get(4)?)),
        )
        .optional()?;
    let Some((chat_id, sender_id, deleted_at, version, scheduled_at)) = row else {
        return Err(ApiError::not_found("message not found"));
    };
    if deleted_at.is_some() {
        return Err(ApiError::bad_request("message was deleted"));
    }
    member_role(&conn, chat_id, auth.id)?.ok_or_else(|| ApiError::forbidden("not a member"))?;
    let was_scheduled = scheduled_at > now_ms();
    if was_scheduled && sender_id != auth.id {
        return Err(ApiError::forbidden("only the sender can edit a scheduled message"));
    }
    if !was_scheduled && sender_id != auth.id && !has_admin_right(&conn, chat_id, auth.id, "editMessages")? {
        return Err(ApiError::forbidden("you do not have permission to edit this message"));
    }
    let text = req.text;
    if text.trim().is_empty() || text.len() > 100_000 {
        return Err(ApiError::bad_request("invalid text"));
    }
    let kind: String = conn.query_row("SELECT kind FROM chats WHERE id = ?1", params![chat_id], |r| r.get(0))?;
    let previous_snapshot = message_json(&conn, mid, false)?;
    let now = now_ms();
    let next_version = version + 1;
    conn.execute(
        "UPDATE messages SET text = ?1, edited_at = ?2, version = ?3 WHERE id = ?4",
        params![text, now, next_version, mid],
    )?;
    conn.execute(
        "INSERT INTO message_versions (message_id, version, text, editor_id, created_at) VALUES (?1, ?2, ?3, ?4, ?5)",
        params![mid, next_version, text, auth.id, now],
    )?;
    let msg = message_json(&conn, mid, false)?.ok_or_else(|| ApiError::internal("message disappeared"))?;
    if !was_scheduled {
        if kind != "dm" {
            if let Some(ref previous) = previous_snapshot {
                write_chat_admin_event(&conn, chat_id, auth.id, "editMessage", json!({ "prev": previous, "new": msg }));
            }
        }
        let members = member_ids(&conn, chat_id)?;
        state.emit(members, json!({ "type": "message.edit", "data": { "chatId": chat_id, "message": msg } }));
    }
    Ok(Json(msg))
}

pub async fn delete_message(
    State(state): State<AppState>,
    headers: HeaderMap,
    Path(mid): Path<i64>,
) -> ApiResult<Json<Value>> {
    let conn = state.db.lock().unwrap();
    let auth = auth_from_headers(&headers, &conn, &state.secret)?;
    let row: Option<(i64, i64, Option<i64>, i64)> = conn
        .query_row(
            "SELECT chat_id, sender_id, deleted_at, scheduled_at FROM messages WHERE id = ?1",
            params![mid],
            |r| Ok((r.get(0)?, r.get(1)?, r.get(2)?, r.get(3)?)),
        )
        .optional()?;
    let Some((chat_id, sender_id, deleted_at, scheduled_at)) = row else {
        return Err(ApiError::not_found("message not found"));
    };
    if deleted_at.is_some() {
        return Ok(Json(json!({ "ok": true })));
    }
    member_role(&conn, chat_id, auth.id)?.ok_or_else(|| ApiError::forbidden("not a member"))?;
    let now = now_ms();
    let was_scheduled = scheduled_at > now;
    if was_scheduled && sender_id != auth.id {
        return Err(ApiError::forbidden("only the sender can delete a scheduled message"));
    }
    if !was_scheduled && sender_id != auth.id && !has_admin_right(&conn, chat_id, auth.id, "deleteMessages")? {
        return Err(ApiError::forbidden("you do not have permission to delete this message"));
    }
    let kind: String = conn.query_row("SELECT kind FROM chats WHERE id = ?1", params![chat_id], |r| r.get(0))?;
    let snapshot = if !was_scheduled { message_json(&conn, mid, false)? } else { None };
    let keep: i64 = conn.query_row("SELECT delete_keep_original FROM audit_settings WHERE id = 1", [], |r| r.get(0))?;
    if keep == 0 {
        conn.execute("DELETE FROM message_versions WHERE message_id = ?1", params![mid])?;
        conn.execute(
            "UPDATE messages SET text = '', media_id = NULL, deleted_at = ?1, deleted_by = ?2 WHERE id = ?3",
            params![now, auth.id, mid],
        )?;
    } else {
        conn.execute(
            "UPDATE messages SET deleted_at = ?1, deleted_by = ?2 WHERE id = ?3",
            params![now, auth.id, mid],
        )?;
    }
    write_audit_log(&conn, Some(auth.id), "message.delete", &format!("chat:{chat_id} msg:{mid} keep:{keep} scheduled:{was_scheduled}"));
    if !was_scheduled && kind != "dm" {
        if let Some(message) = snapshot {
            write_chat_admin_event(&conn, chat_id, auth.id, "deleteMessage", json!({ "message": message }));
        }
    }
    if was_scheduled {
        return Ok(Json(json!({ "ok": true, "messageId": mid, "deletedAt": now, "scheduled": true })));
    }
    let members = member_ids(&conn, chat_id)?;
    state.emit(
        members,
        json!({ "type": "message.delete", "data": { "chatId": chat_id, "messageId": mid, "deletedBy": auth.id, "deletedAt": now } }),
    );
    Ok(Json(json!({ "ok": true, "messageId": mid, "deletedAt": now })))
}

#[derive(Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct ForwardMessageReq {
    pub message_id: i64,
    pub text: Option<String>,
    pub client_msg_id: Option<String>,
    pub reply_to_id: Option<i64>,
    pub grouped_id: Option<i64>,
    pub silent: Option<bool>,
    pub schedule_date: Option<i64>,
}

pub async fn forward_message(
    State(state): State<AppState>,
    headers: HeaderMap,
    Path(id): Path<i64>,
    Json(req): Json<ForwardMessageReq>,
) -> ApiResult<(StatusCode, Json<Value>)> {
    let conn = state.db.lock().unwrap();
    let auth = auth_from_headers(&headers, &conn, &state.secret)?;
    let target_role = ensure_member_can_view(&conn, id, auth.id)?;
    let target_kind: String = conn.query_row("SELECT kind FROM chats WHERE id = ?1", params![id], |r| r.get(0))?;
    assert_dm_not_blocked(&conn, id, auth.id)?;
    if target_kind == "channel" && target_role != "owner" && !has_admin_right(&conn, id, auth.id, "postMessages")? {
        return Err(ApiError::forbidden("you do not have permission to post in this channel"));
    }
    let source = message_json(&conn, req.message_id, false)?.ok_or_else(|| ApiError::not_found("source message not found"))?;
    let source_scheduled = source.get("scheduledAt").and_then(|v| v.as_i64()).unwrap_or(0) > now_ms();
    if source_scheduled {
        return Err(ApiError::not_found("source message not found"));
    }
    if source.get("isDeleted").and_then(|v| v.as_bool()).unwrap_or(false) {
        return Err(ApiError::bad_request("source message was deleted"));
    }
    let source_chat_id = source.get("chatId").and_then(|v| v.as_i64()).unwrap_or(0);
    let hidden: bool = conn.query_row(
        "SELECT EXISTS(SELECT 1 FROM message_hidden WHERE user_id = ?1 AND message_id = ?2)",
        params![auth.id, req.message_id], |r| r.get(0),
    )?;
    if hidden {
        return Err(ApiError::not_found("source message not found"));
    }
    ensure_member_can_view(&conn, source_chat_id, auth.id)?;
    let source_chat = chat_json(&conn, source_chat_id, auth.id)?.ok_or_else(|| ApiError::not_found("source chat not found"))?;
    let source_no_forwards = source.get("noForwards").and_then(|v| v.as_bool()).unwrap_or(false)
        || source_chat.get("noForwards").and_then(|v| v.as_bool()).unwrap_or(false)
        || source_chat.get("settings").and_then(|s| s.get("noForwards")).and_then(|v| v.as_bool()).unwrap_or(false);
    if source_no_forwards {
        return Err(ApiError::forbidden("forwarding is not allowed in this chat"));
    }
    if let Some(cid) = req.client_msg_id.as_deref() {
        let existing: Option<i64> = conn.query_row(
            "SELECT id FROM messages WHERE chat_id = ?1 AND sender_id = ?2 AND client_msg_id = ?3",
            params![id, auth.id, cid], |r| r.get(0),
        ).optional()?;
        if let Some(mid) = existing {
            let msg = message_json(&conn, mid, false)?.ok_or_else(|| ApiError::internal("message disappeared"))?;
            return Ok((StatusCode::OK, Json(msg)));
        }
    }
    if let Some(mid) = req.reply_to_id {
        let exists: Option<i64> = conn.query_row(
            "SELECT id FROM messages WHERE id = ?1 AND chat_id = ?2 AND deleted_at IS NULL AND (scheduled_at = 0 OR scheduled_at <= ?3)",
            params![mid, id, now_ms()], |r| r.get(0),
        ).optional()?;
        if exists.is_none() { return Err(ApiError::bad_request("replyToId not found in this chat")); }
    }
    let msg_type = source.get("type").and_then(|v| v.as_str()).unwrap_or("text").to_string();
    // Captions are end-to-end encrypted for the target chat by the forwarding client.
    // Derive source metadata and media ids on the server, but accept only the re-encrypted caption.
    let text = req.text.unwrap_or_default();
    if text.len() > 100_000 { return Err(ApiError::bad_request("message too long")); }
    let media_id = source.get("media").and_then(|m| m.get("id")).and_then(|v| v.as_i64());
    let video_media_id = source.get("videoMediaId").and_then(|v| v.as_i64());
    if target_kind != "dm" && target_role == "member" {
        let banned = effective_banned_rights(&conn, id, auth.id)?;
        let flag = |k: &str| banned.get(k).and_then(|v| v.as_bool()).unwrap_or(false);
        let denied = if flag("sendMessages") { true } else if media_id.is_none() { flag("sendPlain") } else { flag("sendMedia") };
        if denied { return Err(ApiError::forbidden("you do not have permission to send this message")); }
    }
    let source_kind = source_chat.get("kind").and_then(|v| v.as_str()).unwrap_or("");
    let source_chat_id = source_chat.get("id").and_then(|v| v.as_i64()).unwrap_or(source_chat_id);
    let forward_from_chat = if source_kind == "dm" { None } else { Some(source_chat_id) };
    let forward_from_message = if source_kind == "dm" { None } else { Some(req.message_id) };
    let forward_from_name = if source_kind == "dm" {
        source.get("sender").and_then(|s| s.get("displayName")).and_then(|v| v.as_str()).unwrap_or("").to_string()
    } else {
        source_chat.get("title").and_then(|v| v.as_str()).unwrap_or("").to_string()
    };
    let forward_date = source.get("createdAt").and_then(|v| v.as_i64()).unwrap_or(0);
    let forward_author = source.get("postAuthor").and_then(|v| v.as_str()).unwrap_or("").to_string();
    let now = now_ms();
    let silent = req.silent.unwrap_or(false);
    let schedule_ms = req.schedule_date.unwrap_or(0);
    let scheduled_at = if schedule_ms > now { schedule_ms } else { 0 };
    let chat_ttl: i64 = conn.query_row("SELECT ttl_period FROM chats WHERE id = ?1", params![id], |r| r.get(0)).unwrap_or(0);
    let effective_ttl = chat_ttl.max(0);
    let delivery_base = if scheduled_at > 0 { scheduled_at } else { now };
    let expires_at: Option<i64> = if effective_ttl > 0 { Some(delivery_base + effective_ttl * 1000) } else { None };
    conn.execute(
        "INSERT INTO messages (chat_id, sender_id, type, text, media_id, video_media_id, reply_to_id, grouped_id, client_msg_id, created_at, ttl_seconds, expires_at, \
         forward_from_chat_id, forward_from_message_id, forward_from_name, forward_date, forward_author, silent, scheduled_at) \
         VALUES (?1, ?2, ?3, ?4, ?5, ?6, ?7, ?8, ?9, ?10, ?11, ?12, ?13, ?14, ?15, ?16, ?17, ?18, ?19)",
        params![id, auth.id, msg_type, text, media_id, video_media_id, req.reply_to_id, req.grouped_id, req.client_msg_id, now, effective_ttl, expires_at,
            forward_from_chat, forward_from_message, forward_from_name, forward_date, forward_author, silent, scheduled_at],
    )?;
    let mid = conn.last_insert_rowid();
    conn.execute(
        "INSERT INTO message_versions (message_id, version, text, editor_id, created_at) VALUES (?1, 1, ?2, ?3, ?4)",
        params![mid, text, auth.id, now],
    )?;
    if scheduled_at == 0 {
        conn.execute("UPDATE chats SET updated_at = ?1 WHERE id = ?2", params![now, id])?;
    }
    let msg = message_json(&conn, mid, false)?.ok_or_else(|| ApiError::internal("message disappeared"))?;
    if scheduled_at == 0 {
        let members = member_ids(&conn, id)?;
        state.emit(members, json!({ "type": "message.new", "data": { "chatId": id, "message": msg } }));
    }
    Ok((StatusCode::CREATED, Json(msg)))
}

pub async fn hide_message(
    State(state): State<AppState>,
    headers: HeaderMap,
    Path(mid): Path<i64>,
) -> ApiResult<Json<Value>> {
    let conn = state.db.lock().unwrap();
    let auth = auth_from_headers(&headers, &conn, &state.secret)?;
    let chat_id: Option<i64> = conn
        .query_row("SELECT chat_id FROM messages WHERE id = ?1", params![mid], |r| r.get(0))
        .optional()?;
    let Some(chat_id) = chat_id else { return Err(ApiError::not_found("message not found")); };
    member_role(&conn, chat_id, auth.id)?.ok_or_else(|| ApiError::forbidden("not a member"))?;
    let now = now_ms();
    conn.execute(
        "INSERT OR IGNORE INTO message_hidden (user_id, message_id, hidden_at) VALUES (?1, ?2, ?3)",
        params![auth.id, mid, now],
    )?;
    state.emit(
        vec![auth.id],
        json!({ "type": "message.delete", "data": { "chatId": chat_id, "messageId": mid, "deletedBy": auth.id, "deletedAt": now, "forUser": auth.id } }),
    );
    Ok(Json(json!({ "ok": true, "messageId": mid, "hidden": true })))
}

#[derive(Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct ClearHistoryQuery {
    pub max_id: Option<i64>,
    pub revoke: Option<bool>,
}

pub async fn clear_history(
    State(state): State<AppState>,
    headers: HeaderMap,
    Path(id): Path<i64>,
    Query(q): Query<ClearHistoryQuery>,
) -> ApiResult<Json<Value>> {
    let conn = state.db.lock().unwrap();
    let auth = auth_from_headers(&headers, &conn, &state.secret)?;
    let role = ensure_member_can_view(&conn, id, auth.id)?;
    let kind: String = conn.query_row("SELECT kind FROM chats WHERE id = ?1", params![id], |r| r.get(0))?;
    let max_id = q.max_id.unwrap_or(i64::MAX);
    let revoke = q.revoke.unwrap_or(false);
    let now = now_ms();
    if !revoke {
        let count = conn.execute(
            "INSERT OR IGNORE INTO message_hidden (user_id, message_id, hidden_at) \
             SELECT ?1, m.id, ?2 FROM messages m WHERE m.chat_id = ?3 AND m.id <= ?4 \
             AND (m.scheduled_at = 0 OR m.scheduled_at <= ?5) \
             AND NOT EXISTS (SELECT 1 FROM message_hidden mh WHERE mh.user_id = ?1 AND mh.message_id = m.id)",
            params![auth.id, now, id, max_id, now],
        )?;
        return Ok(Json(json!({ "ok": true, "count": count, "upToId": max_id, "revoke": false })));
    }
    let can_revoke_all = kind == "dm" || role == "owner" || has_admin_right(&conn, id, auth.id, "deleteMessages")?;
    if !can_revoke_all {
        return Err(ApiError::forbidden("you do not have permission to clear the history for everyone"));
    }
    let ids: Vec<i64> = {
        let mut stmt = conn.prepare(
            "SELECT m.id FROM messages m WHERE m.chat_id = ?1 AND m.deleted_at IS NULL AND m.id <= ?2 \
             AND (m.scheduled_at = 0 OR m.scheduled_at <= ?3)",
        )?;
        let rows = stmt.query_map(params![id, max_id, now], |r| r.get(0))?;
        rows.filter_map(|x| x.ok()).collect()
    };
    let keep: i64 = conn.query_row("SELECT delete_keep_original FROM audit_settings WHERE id = 1", [], |r| r.get(0))?;
    if keep == 0 {
        for mid in &ids {
            conn.execute("DELETE FROM message_versions WHERE message_id = ?1", params![mid])?;
        }
        conn.execute(
            "UPDATE messages SET text = '', media_id = NULL, video_media_id = NULL, deleted_at = ?1, deleted_by = ?2 \
             WHERE chat_id = ?3 AND deleted_at IS NULL AND id <= ?4 AND (scheduled_at = 0 OR scheduled_at <= ?1)",
            params![now, auth.id, id, max_id],
        )?;
    } else {
        conn.execute(
            "UPDATE messages SET deleted_at = ?1, deleted_by = ?2 WHERE chat_id = ?3 AND deleted_at IS NULL AND id <= ?4 AND (scheduled_at = 0 OR scheduled_at <= ?1)",
            params![now, auth.id, id, max_id],
        )?;
    }
    write_audit_log(&conn, Some(auth.id), "history.clear", &format!("chat:{id} up_to:{max_id} keep:{keep}"));
    let members = member_ids(&conn, id)?;
    for mid in &ids {
        state.emit(
            members.clone(),
            json!({ "type": "message.delete", "data": { "chatId": id, "messageId": mid, "deletedBy": auth.id, "deletedAt": now, "forEveryone": true } }),
        );
    }
    Ok(Json(json!({ "ok": true, "count": ids.len(), "upToId": max_id, "revoke": true, "ids": ids })))
}

pub async fn message_versions(
    State(state): State<AppState>,
    headers: HeaderMap,
    Path(mid): Path<i64>,
) -> ApiResult<Json<Value>> {
    let conn = state.db.lock().unwrap();
    let auth = auth_from_headers(&headers, &conn, &state.secret)?;
    let row: Option<(i64, i64)> = conn
        .query_row("SELECT chat_id, sender_id FROM messages WHERE id = ?1", params![mid], |r| {
            Ok((r.get(0)?, r.get(1)?))
        })
        .optional()?;
    let Some((chat_id, sender_id)) = row else { return Err(ApiError::not_found("message not found")); };
    member_role(&conn, chat_id, auth.id)?.ok_or_else(|| ApiError::forbidden("not a member"))?;
    let public: i64 = conn.query_row("SELECT edit_history_public FROM audit_settings WHERE id = 1", [], |r| r.get(0))?;
    if public == 0 && !auth.is_admin && !auth.is_super_admin && sender_id != auth.id {
        return Err(ApiError::forbidden("edit history is not public"));
    }
    let mut stmt = conn.prepare(
        "SELECT v.version, v.text, v.editor_id, v.created_at, COALESCE(u.public_key, '') \
         FROM message_versions v LEFT JOIN users u ON u.id = v.editor_id \
         WHERE v.message_id = ?1 ORDER BY v.version",
    )?;
    let versions: Vec<Value> = stmt
        .query_map(params![mid], |r| {
            Ok(json!({
                "version": r.get::<_, i64>(0)?,
                "text": r.get::<_, String>(1)?,
                "editorId": r.get::<_, Option<i64>>(2)?,
                "createdAt": r.get::<_, i64>(3)?,
                "publicKey": r.get::<_, String>(4)?
            }))
        })?
        .filter_map(|x| x.ok())
        .collect();
    Ok(Json(json!({ "messageId": mid, "versions": versions })))
}


pub async fn user_page(State(state): State<AppState>, Path(username): Path<String>) -> Response {
    let lookup = username.trim().trim_start_matches('@');
    let row: Option<(String, String, String)> = {
        let conn = state.db.lock().unwrap();
        conn.query_row(
            "SELECT username, display_name, bio FROM users WHERE username = ?1 COLLATE NOCASE",
            params![lookup],
            |r| Ok((r.get(0)?, r.get(1)?, r.get(2)?)),
        )
        .optional()
        .unwrap_or(None)
    };
    let Some((uname, display, bio)) = row else {
        return (StatusCode::NOT_FOUND, Html("<!doctype html><meta charset=utf-8><body style='background:#17212b;color:#fff;font-family:sans-serif;text-align:center;padding:60px 20px'><h2>Mygram 用户不存在</h2><p style='color:#8fa3b8'>User not found</p></body>".to_string())).into_response();
    };
    let esc = |s: &str| s.replace('&', "&amp;").replace('<', "&lt;").replace('>', "&gt;").replace('"', "&quot;");
    let name = if display.trim().is_empty() { uname.clone() } else { display.clone() };
    let initial = name.chars().next().unwrap_or('M').to_uppercase().collect::<String>();
    let bio_html = if bio.trim().is_empty() {
        String::new()
    } else {
        format!("<p class='bio'>{}</p>", esc(&bio))
    };
    let html = format!(
        "<!doctype html><html><head><meta charset='utf-8'><meta name='viewport' content='width=device-width,initial-scale=1'><title>{} · Mygram</title><style>body{{margin:0;background:#17212b;color:#f5f7fa;font-family:-apple-system,BlinkMacSystemFont,'Segoe UI',sans-serif;display:flex;align-items:center;justify-content:center;min-height:100vh}}.card{{width:min(88vw,360px);background:#232d3b;border-radius:22px;padding:34px 24px;text-align:center;box-shadow:0 10px 40px rgba(0,0,0,.35)}}.avatar{{width:88px;height:88px;border-radius:50%;margin:0 auto 18px;background:linear-gradient(135deg,#2b5278,#5288c1);line-height:88px;font-size:38px;font-weight:700}}.name{{font-size:24px;font-weight:700}}.handle{{color:#6ab3f3;margin-top:6px;font-size:16px}}.bio{{color:#a9bacb;font-size:14px;line-height:1.5;margin:16px 0 0}}.hint{{margin-top:24px;padding-top:18px;border-top:1px solid #2d3b4d;color:#8fa3b8;font-size:13px;line-height:1.5}}</style></head><body><div class='card'><div class='avatar'>{}</div><div class='name'>{}</div><div class='handle'>@{} · Mygram</div>{}<div class='hint'>在 Mygram 中搜索 @{} 即可联系</div></div></body></html>",
        esc(&name), esc(&initial), esc(&name), esc(&uname), bio_html, esc(&uname)
    );
    (StatusCode::OK, Html(html)).into_response()
}

pub async fn cloud_get(
    State(state): State<AppState>,
    headers: HeaderMap,
    Path(key): Path<String>,
) -> ApiResult<Json<Value>> {
    let conn = state.db.lock().unwrap();
    let auth = auth_from_headers(&headers, &conn, &state.secret)?;
    let row: Option<(String, i64)> = conn
        .query_row(
            "SELECT value, updated_at FROM cloud_storage WHERE user_id = ?1 AND key = ?2",
            params![auth.id, key],
            |r| Ok((r.get(0)?, r.get(1)?)),
        )
        .optional()?;
    Ok(Json(match row {
        Some((value, updated_at)) => json!({ "key": key, "value": value, "updatedAt": updated_at }),
        None => json!({ "key": key, "value": Value::Null, "updatedAt": 0 }),
    }))
}

#[derive(Deserialize)]
pub struct CloudValueReq {
    pub value: String,
}

pub async fn cloud_put(
    State(state): State<AppState>,
    headers: HeaderMap,
    Path(key): Path<String>,
    Json(req): Json<CloudValueReq>,
) -> ApiResult<Json<Value>> {
    let conn = state.db.lock().unwrap();
    let auth = auth_from_headers(&headers, &conn, &state.secret)?;
    if key.len() > 128 {
        return Err(ApiError::bad_request("key too long"));
    }
    if req.value.len() > 8 * 1024 * 1024 {
        return Err(ApiError::bad_request("value too large (max 8MB)"));
    }
    let now = now_ms();
    conn.execute(
        "INSERT INTO cloud_storage (user_id, key, value, updated_at) VALUES (?1, ?2, ?3, ?4) \
         ON CONFLICT(user_id, key) DO UPDATE SET value = excluded.value, updated_at = excluded.updated_at",
        params![auth.id, key, req.value, now],
    )?;
    Ok(Json(json!({ "ok": true, "updatedAt": now })))
}

pub async fn cloud_delete(
    State(state): State<AppState>,
    headers: HeaderMap,
    Path(key): Path<String>,
) -> ApiResult<Json<Value>> {
    let conn = state.db.lock().unwrap();
    let auth = auth_from_headers(&headers, &conn, &state.secret)?;
    conn.execute("DELETE FROM cloud_storage WHERE user_id = ?1 AND key = ?2", params![auth.id, key])?;
    Ok(Json(json!({ "ok": true })))
}

pub async fn cloud_keys(
    State(state): State<AppState>,
    headers: HeaderMap,
) -> ApiResult<Json<Value>> {
    let conn = state.db.lock().unwrap();
    let auth = auth_from_headers(&headers, &conn, &state.secret)?;
    let mut stmt = conn.prepare("SELECT key FROM cloud_storage WHERE user_id = ?1 ORDER BY key")?;
    let keys: Vec<String> = stmt
        .query_map(params![auth.id], |r| r.get::<_, String>(0))?
        .filter_map(|x| x.ok())
        .collect();
    Ok(Json(json!({ "keys": keys })))
}

pub async fn upload_media(
    State(state): State<AppState>,
    headers: HeaderMap,
    body: Bytes,
) -> ApiResult<Json<Value>> {
    let conn = state.db.lock().unwrap();
    let auth = auth_from_headers(&headers, &conn, &state.secret)?;
    if body.is_empty() {
        return Err(ApiError::bad_request("empty body"));
    }
    if body.len() > 2048usize * 1024 * 1024 {
        return Err(ApiError::bad_request("file too large (max 2GB)"));
    }
    let filename = headers
        .get("x-file-name")
        .and_then(|v| v.to_str().ok())
        .map(percent_decode)
        .filter(|s| !s.is_empty())
        .unwrap_or_else(|| "file.bin".into());
    let safe_name: String = filename.chars().filter(|c| *c != '/' && *c != '\\' && *c != '\0').take(180).collect();
    let mime = headers
        .get(header::CONTENT_TYPE)
        .and_then(|v| v.to_str().ok())
        .unwrap_or("application/octet-stream")
        .to_string();
    let mut rnd = [0u8; 12];
    rand::thread_rng().fill_bytes(&mut rnd);
    let stored = format!("{}.bin", hex::encode(rnd));
    let path = state.upload_dir.join(&stored);
    std::fs::write(&path, &body).map_err(|_| ApiError::internal("failed to store file"))?;
    let stored_size = body.len() as i64;
    let width = headers
        .get("x-media-width")
        .and_then(|v| v.to_str().ok())
        .and_then(|s| s.parse::<i64>().ok())
        .unwrap_or(0)
        .max(0);
    let height = headers
        .get("x-media-height")
        .and_then(|v| v.to_str().ok())
        .and_then(|s| s.parse::<i64>().ok())
        .unwrap_or(0)
        .max(0);
    let duration = headers
        .get("x-media-duration")
        .and_then(|v| v.to_str().ok())
        .and_then(|s| s.parse::<i64>().ok())
        .unwrap_or(0)
        .max(0);
    let encrypted = headers
        .get("x-mygram-e2ee")
        .and_then(|v| v.to_str().ok())
        .map(|s| s == "1")
        .unwrap_or(false) as i64;
    let size = if encrypted != 0 && stored_size > 32 { stored_size - 32 } else { stored_size };
    conn.execute(
        "INSERT INTO media (owner_id, filename, mime, size, width, height, duration, path, created_at, encrypted, logical_size) VALUES (?1, ?2, ?3, ?4, ?5, ?6, ?7, ?8, ?9, ?10, 1)",
        params![auth.id, safe_name, mime, size, width, height, duration, path.to_string_lossy(), now_ms(), encrypted],
    )?;
    let mid = conn.last_insert_rowid();
    crate::log::info(
        "MEDIA",
        format!("upload ok id={} owner={} bytes={} stored={} mime={} name={}", mid, auth.id, size, stored_size, mime, safe_name),
    );
    let media = media_json(&conn, Some(mid))?;
    Ok(Json(media))
}

fn percent_decode(s: &str) -> String {
    let bytes = s.as_bytes();
    let mut out = Vec::with_capacity(bytes.len());
    let mut i = 0;
    while i < bytes.len() {
        if bytes[i] == b'%' && i + 2 < bytes.len() {
            if let Ok(v) = u8::from_str_radix(&s[i + 1..i + 3], 16) {
                out.push(v);
                i += 3;
                continue;
            }
        }
        out.push(bytes[i]);
        i += 1;
    }
    String::from_utf8_lossy(&out).to_string()
}

pub async fn download_media(
    State(state): State<AppState>,
    headers: HeaderMap,
    Path(id): Path<i64>,
) -> ApiResult<Response> {
    let (filename, mime, path): (String, String, String) = {
        let conn = state.db.lock().unwrap();
        let auth = auth_from_headers(&headers, &conn, &state.secret)?;
        let owner_id: Option<i64> = conn
            .query_row("SELECT owner_id FROM media WHERE id = ?1", params![id], |r| r.get(0))
            .optional()?;
        let Some(owner_id) = owner_id else {
            return Err(media_not_found(id, "database row missing"));
        };
        let mut allowed = owner_id == auth.id;
        if !allowed {
            let avatar: Option<i64> = conn
                .query_row("SELECT 1 FROM users WHERE avatar_media_id = ?1 LIMIT 1", params![id], |r| r.get(0))
                .optional()?;
            allowed = avatar.is_some();
        }
        if !allowed {
            allowed = conn
                .query_row(
                    "SELECT 1 FROM sticker_installs si JOIN sticker_items it ON it.set_id = si.set_id WHERE si.user_id = ?1 AND it.media_id = ?2 LIMIT 1",
                    params![auth.id, id],
                    |_| Ok(()),
                )
                .optional()?
                .is_some();
        }
        if !allowed {
            let in_chat: Option<(i64, i64)> = conn
                .query_row(
                    "SELECT m.chat_id, m.id FROM messages m JOIN chat_members cm ON cm.chat_id = m.chat_id AND cm.user_id = ?1 WHERE m.deleted_at IS NULL AND (m.expires_at IS NULL OR m.expires_at > ?2) AND (m.media_id = ?3 OR m.video_media_id = ?3) LIMIT 1",
                    params![auth.id, now_ms(), id],
                    |r| Ok((r.get(0)?, r.get(1)?)),
                )
                .optional()?;
            if let Some((chat_id, _)) = in_chat {
                allowed = ensure_member_can_view(&conn, chat_id, auth.id).is_ok();
            }
        }
        if !allowed {
            return Err(ApiError::forbidden("you do not have access to this media"));
        }
        conn.query_row(
            "SELECT filename, mime, path FROM media WHERE id = ?1",
            params![id],
            |r| Ok((r.get(0)?, r.get(1)?, r.get(2)?)),
        )
        .optional()?
        .ok_or_else(|| media_not_found(id, "database row missing"))?
    };
    let data = std::fs::read(&path).map_err(|_| media_not_found(id, "file missing on disk"))?;
    crate::log::info("MEDIA", format!("download id={} bytes={} mime={}", id, data.len(), mime));
    let mut resp = data.into_response();
    resp.headers_mut().insert(
        header::CONTENT_TYPE,
        HeaderValue::from_str(&mime).unwrap_or_else(|_| HeaderValue::from_static("application/octet-stream")),
    );
    let safe = filename.replace('"', "");
    if let Ok(v) = HeaderValue::from_str(&format!("inline; filename*=UTF-8''{}", url_encode(&safe))) {
        resp.headers_mut().insert(header::CONTENT_DISPOSITION, v);
    }
    Ok(resp)
}

/// A phone with stale local history repeatedly asks for old attachment ids in
/// small ranges. Keep one warning per id per five minutes instead of a warning
/// (and an HTTP 404 line) for every range. The per-range HTTP line is also
/// skipped in `log_http`, so the first log in each window is enough to diagnose it.
fn media_not_found(id: i64, reason: &str) -> ApiError {
    static LAST_LOGGED: OnceLock<Mutex<HashMap<i64, Instant>>> = OnceLock::new();
    const LOG_INTERVAL: Duration = Duration::from_secs(5 * 60);
    let now = Instant::now();
    let mut logged = LAST_LOGGED.get_or_init(|| Mutex::new(HashMap::new())).lock().unwrap_or_else(|e| e.into_inner());
    let should_log = logged.get(&id).map_or(true, |last| now.duration_since(*last) >= LOG_INTERVAL);
    if should_log {
        crate::log::warn("MEDIA", format!("download id={} unavailable: {}; suppressing repeats for 5 minutes", id, reason));
        logged.insert(id, now);
        if logged.len() > 4096 {
            logged.retain(|_, last| now.duration_since(*last) < LOG_INTERVAL);
        }
    }
    ApiError::not_found("media not found").silent()
}

fn url_encode(s: &str) -> String {
    let mut out = String::new();
    for b in s.as_bytes() {
        if b.is_ascii_alphanumeric() || matches!(b, b'-' | b'_' | b'.' | b'~') {
            out.push(*b as char);
        } else {
            out.push_str(&format!("%{:02X}", b));
        }
    }
    out
}

pub async fn update_chat_settings(
    State(state): State<AppState>,
    headers: HeaderMap,
    Path(id): Path<i64>,
    Json(patch): Json<serde_json::Map<String, Value>>,
) -> ApiResult<Json<Value>> {
    let conn = state.db.lock().unwrap();
    let auth = auth_from_headers(&headers, &conn, &state.secret)?;
    let kind: String = conn
        .query_row("SELECT kind FROM chats WHERE id = ?1", params![id], |r| r.get(0))
        .optional()?
        .ok_or_else(|| ApiError::not_found("chat not found"))?;
    if kind == "dm" {
        return Err(ApiError::bad_request("dm has no group settings"));
    }
    member_role(&conn, id, auth.id)?.ok_or_else(|| ApiError::forbidden("not a member"))?;
    if !has_admin_right(&conn, id, auth.id, "changeInfo")? {
        return Err(ApiError::forbidden("you do not have permission to change chat settings"));
    }
    let mut settings = chat_settings(&conn, id)?;
    let old_settings = settings.clone();
    for (key, value) in &patch {
        match key.as_str() {
            "slowMode" => {
                let n = value.as_i64().ok_or_else(|| ApiError::bad_request("slowMode must be a number"))?;
                if !(0..=86400).contains(&n) {
                    return Err(ApiError::bad_request("slowMode must be between 0 and 86400 seconds"));
                }
                settings["slowMode"] = json!(n);
            }
            "participantsHidden" | "joinToSend" | "joinByRequest" | "signatures" | "noForwards" | "usernameActive" => {
                let b = value.as_bool().ok_or_else(|| ApiError::bad_request(format!("{key} must be a boolean")))?;
                settings[key.as_str()] = json!(b);
            }
            "reactionsMode" => {
                let m = value.as_str().unwrap_or("");
                if !["all", "none", "some"].contains(&m) {
                    return Err(ApiError::bad_request("reactionsMode must be all, none or some"));
                }
                settings["reactionsMode"] = json!(m);
            }
            "availableReactions" => {
                let arr = value.as_array().ok_or_else(|| ApiError::bad_request("availableReactions must be an array"))?;
                if arr.len() > 64 {
                    return Err(ApiError::bad_request("too many available reactions"));
                }
                for item in arr {
                    if item.as_str().map(|s| s.is_empty() || s.chars().count() > 64).unwrap_or(true) {
                        return Err(ApiError::bad_request("invalid reaction in availableReactions"));
                    }
                }
                settings["availableReactions"] = json!(arr);
            }
            "defaultBannedRights" => {
                if !value.is_object() && !value.is_null() {
                    return Err(ApiError::bad_request("defaultBannedRights must be an object"));
                }
                settings["defaultBannedRights"] = if value.is_null() {
                    json!({})
                } else {
                    clean_rights(Some(value), BANNED_RIGHT_KEYS)
                };
            }
            "wallpaper" => {
                if !(value.is_null() || value.is_object() || value.is_string()) {
                    return Err(ApiError::bad_request("wallpaper must be an object, string or null"));
                }
                settings["wallpaper"] = value.clone();
            }
            "forum" => {
                let b = value.as_bool().ok_or_else(|| ApiError::bad_request("forum must be a boolean"))?;
                if kind != "group" {
                    return Err(ApiError::bad_request("forum mode is only available for groups"));
                }
                settings["forum"] = json!(b);
            }
            "color" => {
                let n = value.as_i64().ok_or_else(|| ApiError::bad_request("color must be a number"))?;
                if !(0..=0xFFFFFF).contains(&n) {
                    return Err(ApiError::bad_request("invalid color"));
                }
                settings["color"] = json!(n);
            }
            "emojiStatusDocumentId" | "emojiStatusUntil" | "discussionChatId" => {
                let n = value.as_i64().ok_or_else(|| ApiError::bad_request(format!("{key} must be a number")))?;
                if n < 0 {
                    return Err(ApiError::bad_request(format!("{key} cannot be negative")));
                }
                settings[key.as_str()] = json!(n);
            }
            "location" => {
                let s = value.as_str().ok_or_else(|| ApiError::bad_request("location must be a string"))?;
                if s.chars().count() > 255 {
                    return Err(ApiError::bad_request("location is too long"));
                }
                settings["location"] = json!(s);
            }
            _ => return Err(ApiError::bad_request(format!("unsupported chat setting: {key}"))),
        }
    }
    save_chat_settings(&conn, id, &settings)?;
    write_audit_log(&conn, Some(auth.id), "chat.settings", &format!("{id}:{patch:?}"));
    for key in ["slowMode", "noForwards", "signatures", "forum"] {
        let before = old_settings.get(key).cloned().unwrap_or(Value::Null);
        let after = settings.get(key).cloned().unwrap_or(Value::Null);
        if before != after {
            write_chat_admin_event(&conn, id, auth.id, key, json!({"prev": before, "new": after}));
        }
    }
    let members = member_ids(&conn, id)?;
    for uid in &members {
        if let Some(c) = chat_json(&conn, id, *uid)? {
            state.emit(vec![*uid], json!({ "type": "chat.update", "data": { "chat": c } }));
        }
    }
    let chat = chat_json(&conn, id, auth.id)?.ok_or_else(|| ApiError::internal("chat disappeared"))?;
    Ok(Json(json!({ "chat": chat })))
}

#[derive(Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct AdminLogQuery {
    pub limit: Option<i64>,
    pub before_id: Option<i64>,
    pub after_id: Option<i64>,
    pub q: Option<String>,
    pub actions: Option<String>,
    pub actors: Option<String>,
}

/// Chat-scoped administrator history. Only chat admins (and global admins) may read it.
/// Detailed records are produced for profile edits and privacy/visibility settings; the
/// adapter on Android exposes these as native channelAdminLogEvent actions.
pub async fn chat_admin_log(
    State(state): State<AppState>,
    headers: HeaderMap,
    Path(id): Path<i64>,
    Query(query): Query<AdminLogQuery>,
) -> ApiResult<Json<Value>> {
    let conn = state.db.lock().unwrap();
    let auth = auth_from_headers(&headers, &conn, &state.secret)?;
    let kind: Option<String> = conn
        .query_row("SELECT kind FROM chats WHERE id = ?1", params![id], |r| r.get(0))
        .optional()?;
    let kind = kind.ok_or_else(|| ApiError::not_found("chat not found"))?;
    if kind == "dm" {
        return Err(ApiError::bad_request("dm has no admin log"));
    }
    let role = member_role(&conn, id, auth.id)?.ok_or_else(|| ApiError::forbidden("not a member"))?;
    if !(role == "owner" || role == "admin" || auth.is_admin || auth.is_super_admin) {
        return Err(ApiError::forbidden("administrator rights required to view the admin log"));
    }
    let limit = query.limit.unwrap_or(50).clamp(1, 100) as usize;
    let before_id = query.before_id.filter(|v| *v > 0);
    let after_id = query.after_id.filter(|v| *v > 0);
    let needle = query.q.as_deref().unwrap_or("").trim().to_lowercase();
    let actions: Vec<String> = query
        .actions
        .as_deref()
        .unwrap_or("")
        .split(',')
        .map(|v| v.trim().to_string())
        .filter(|v| !v.is_empty())
        .collect();
    let actors: Vec<i64> = query
        .actors
        .as_deref()
        .unwrap_or("")
        .split(',')
        .filter_map(|v| v.trim().parse::<i64>().ok())
        .collect();
    let fetch_limit: i64 = if needle.is_empty() && actions.is_empty() && actors.is_empty() { limit as i64 } else { 500 };
    let mut stmt = conn.prepare(
        "SELECT id, actor_id, action, payload, created_at FROM chat_admin_log \
         WHERE chat_id = ?1 AND (?2 IS NULL OR id < ?2) AND (?3 IS NULL OR id > ?3) \
         ORDER BY id DESC LIMIT ?4",
    )?;
    let rows = stmt.query_map(params![id, before_id, after_id, fetch_limit], |r| {
        Ok((r.get::<_, i64>(0)?, r.get::<_, i64>(1)?, r.get::<_, String>(2)?, r.get::<_, String>(3)?, r.get::<_, i64>(4)?))
    })?;
    let mut events = Vec::new();
    for row in rows {
        let (event_id, actor_id, action, payload, created_at) = row?;
        if !actions.is_empty() && !actions.iter().any(|a| a == &action) {
            continue;
        }
        if !actors.is_empty() && !actors.contains(&actor_id) {
            continue;
        }
        if !needle.is_empty() {
            let haystack = format!("{} {}", action, payload).to_lowercase();
            if !haystack.contains(&needle) {
                continue;
            }
        }
        let payload_value: Value = serde_json::from_str(&payload).unwrap_or_else(|_| json!({}));
        events.push(json!({
            "id": event_id,
            "actorId": actor_id,
            "action": action,
            "payload": payload_value,
            "createdAt": created_at
        }));
        if events.len() >= limit {
            break;
        }
    }
    Ok(Json(json!({ "events": events })))
}

#[derive(Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct SetBannedReq {
    #[serde(default)]
    pub rights: Value,
    pub until_date: Option<i64>,
}

pub async fn set_banned(
    State(state): State<AppState>,
    headers: HeaderMap,
    Path((id, uid)): Path<(i64, i64)>,
    Json(req): Json<SetBannedReq>,
) -> ApiResult<Json<Value>> {
    let conn = state.db.lock().unwrap();
    let auth = auth_from_headers(&headers, &conn, &state.secret)?;
    let kind: String = conn
        .query_row("SELECT kind FROM chats WHERE id = ?1", params![id], |r| r.get(0))
        .optional()?
        .ok_or_else(|| ApiError::not_found("chat not found"))?;
    if kind == "dm" {
        return Err(ApiError::bad_request("dm members cannot be banned"));
    }
    member_role(&conn, id, auth.id)?.ok_or_else(|| ApiError::forbidden("not a member"))?;
    if !has_admin_right(&conn, id, auth.id, "banUsers")? {
        return Err(ApiError::forbidden("you do not have permission to ban or restrict members"));
    }
    if uid == auth.id {
        return Err(ApiError::bad_request("you cannot ban yourself; use leave instead"));
    }
    let target_role = member_role(&conn, id, uid)?;
    let existing_ban: Option<(String, i64)> = conn
        .query_row("SELECT rights, until FROM chat_bans WHERE chat_id = ?1 AND user_id = ?2", params![id, uid], |r| Ok((r.get(0)?, r.get(1)?)))
        .optional()?;
    if target_role.is_none() && existing_ban.is_none() {
        return Err(ApiError::not_found("member not found"));
    }
    if target_role.as_deref() == Some("owner") {
        return Err(ApiError::forbidden("the chat owner cannot be restricted"));
    }
    if target_role.as_deref() == Some("admin") {
        return Err(ApiError::forbidden("demote the administrator before restricting them"));
    }
    let rights = clean_rights(Some(&req.rights), BANNED_RIGHT_KEYS);
    let now = now_ms();
    let mut until_ms = req.until_date.unwrap_or(0).max(0);
    if until_ms > 0 && until_ms < 1_000_000_000_000 {
        until_ms *= 1000;
    }
    let expired = until_ms > 0 && until_ms <= now;
    let effective_rights = if expired { json!({}) } else { rights };
    let kicked = effective_rights.get("viewMessages").and_then(|v| v.as_bool()).unwrap_or(false);
    let all = member_ids(&conn, id)?;
    if kicked {
        conn.execute("DELETE FROM chat_members WHERE chat_id = ?1 AND user_id = ?2", params![id, uid])?;
        write_chat_admin_event(&conn, id, auth.id, "participantLeave", json!({ "userId": uid }));
        conn.execute(
            "INSERT INTO chat_bans (chat_id, user_id, rights, until, banned_by, banned_at) VALUES (?1, ?2, ?3, ?4, ?5, ?6) ON CONFLICT(chat_id, user_id) DO UPDATE SET rights = excluded.rights, until = excluded.until, banned_by = excluded.banned_by, banned_at = excluded.banned_at",
            params![id, uid, effective_rights.to_string(), until_ms, auth.id, now],
        )?;
        write_audit_log(&conn, Some(auth.id), "chat.ban", &format!("{id}:{uid}:{effective_rights}"));
        let remaining: Vec<i64> = all.into_iter().filter(|u| *u != uid).collect();
        state.emit(remaining, json!({ "type": "member.update", "data": { "chatId": id, "removed": [uid], "banned": uid } }));
        state.emit(vec![uid], json!({ "type": "chat.deleted", "data": { "chatId": id } }));
        return Ok(Json(json!({ "ok": true, "userId": uid, "rights": effective_rights, "banned": true, "untilDate": until_ms / 1000, "kicked": true })));
    }
    let has_restrictions = effective_rights.as_object().map(|o| !o.is_empty()).unwrap_or(false);
    if target_role.is_some() {
        if has_restrictions {
            conn.execute(
                "UPDATE chat_members SET banned_rights = ?1, ban_until = ?2 WHERE chat_id = ?3 AND user_id = ?4",
                params![effective_rights.to_string(), until_ms, id, uid],
            )?;
        } else {
            conn.execute(
                "UPDATE chat_members SET banned_rights = '{}', ban_until = 0 WHERE chat_id = ?1 AND user_id = ?2",
                params![id, uid],
            )?;
        }
        conn.execute("DELETE FROM chat_bans WHERE chat_id = ?1 AND user_id = ?2", params![id, uid])?;
        write_audit_log(&conn, Some(auth.id), "chat.restrict", &format!("{id}:{uid}:{effective_rights}"));
        state.emit(
            all,
            json!({ "type": "member.update", "data": { "chatId": id, "restricted": uid, "role": target_role, "bannedRights": effective_rights, "banUntil": if has_restrictions { until_ms } else { 0 } } }),
        );
        return Ok(Json(json!({ "ok": true, "userId": uid, "rights": effective_rights, "banned": has_restrictions, "untilDate": until_ms / 1000, "kicked": false })));
    }
    if has_restrictions {
        conn.execute(
            "INSERT INTO chat_bans (chat_id, user_id, rights, until, banned_by, banned_at) VALUES (?1, ?2, ?3, ?4, ?5, ?6) ON CONFLICT(chat_id, user_id) DO UPDATE SET rights = excluded.rights, until = excluded.until, banned_by = excluded.banned_by, banned_at = excluded.banned_at",
            params![id, uid, effective_rights.to_string(), until_ms, auth.id, now],
        )?;
    } else {
        conn.execute("DELETE FROM chat_bans WHERE chat_id = ?1 AND user_id = ?2", params![id, uid])?;
    }
    write_audit_log(&conn, Some(auth.id), "chat.ban", &format!("{id}:{uid}:{effective_rights}"));
    state.emit(
        all,
        json!({ "type": "member.update", "data": { "chatId": id, "restricted": uid, "bannedRights": effective_rights, "banUntil": if has_restrictions { until_ms } else { 0 }, "unbanned": !has_restrictions } }),
    );
    Ok(Json(json!({ "ok": true, "userId": uid, "rights": effective_rights, "banned": has_restrictions, "untilDate": until_ms / 1000, "kicked": false })))
}

#[derive(Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct TransferOwnerReq {
    pub user_id: i64,
}

pub async fn transfer_owner(
    State(state): State<AppState>,
    headers: HeaderMap,
    Path(id): Path<i64>,
    Json(req): Json<TransferOwnerReq>,
) -> ApiResult<Json<Value>> {
    let conn = state.db.lock().unwrap();
    let auth = auth_from_headers(&headers, &conn, &state.secret)?;
    let (kind, owner_id): (String, i64) = conn
        .query_row("SELECT kind, owner_id FROM chats WHERE id = ?1", params![id], |r| Ok((r.get(0)?, r.get(1)?)))
        .optional()?
        .ok_or_else(|| ApiError::not_found("chat not found"))?;
    if kind == "dm" {
        return Err(ApiError::bad_request("dm has no owner"));
    }
    if owner_id != auth.id {
        return Err(ApiError::forbidden("only the current owner can transfer ownership"));
    }
    let new_owner = req.user_id;
    if new_owner == auth.id || member_role(&conn, id, new_owner)?.is_none() {
        return Err(ApiError::bad_request("new owner must be another member of this chat"));
    }
    let now = now_ms();
    // Transfer is a handover, not a grant of every administrative right back to
    // the previous owner. The new owner can explicitly appoint them later.
    conn.execute(
        "UPDATE chat_members SET role = 'admin', admin_rights = '{}' WHERE chat_id = ?1 AND user_id = ?2",
        params![id, auth.id],
    )?;
    conn.execute(
        "UPDATE chat_members SET role = 'owner', admin_rights = '{}', banned_rights = '{}', ban_until = 0 WHERE chat_id = ?1 AND user_id = ?2",
        params![id, new_owner],
    )?;
    conn.execute("UPDATE chats SET owner_id = ?1, updated_at = ?2 WHERE id = ?3", params![new_owner, now, id])?;
    write_audit_log(&conn, Some(auth.id), "chat.transfer_owner", &format!("{id}:{new_owner}"));
    let all = member_ids(&conn, id)?;
    state.emit(all.clone(), json!({ "type": "member.update", "data": { "chatId": id, "ownerId": new_owner, "oldOwnerId": auth.id } }));
    for uid in &all {
        if let Some(c) = chat_json(&conn, id, *uid)? {
            state.emit(vec![*uid], json!({ "type": "chat.update", "data": { "chat": c } }));
        }
    }
    let chat = chat_json(&conn, id, auth.id)?.ok_or_else(|| ApiError::internal("chat disappeared"))?;
    Ok(Json(json!({ "ok": true, "chat": chat })))
}

pub fn ensure_member(conn: &Connection, chat_id: i64, user_id: i64) -> ApiResult<String> {
    member_role(conn, chat_id, user_id)?.ok_or_else(|| ApiError::forbidden("not a member"))
}

pub fn auth_user(conn: &Connection, headers: &HeaderMap, secret: &str) -> ApiResult<AuthUser> {
    auth_from_headers(headers, conn, secret)
}

#[derive(Deserialize)]
pub struct ReactionReq {
    pub reaction: Option<String>,
}

pub async fn set_reaction(
    State(state): State<AppState>,
    headers: HeaderMap,
    Path(mid): Path<i64>,
    Json(req): Json<ReactionReq>,
) -> ApiResult<Json<Value>> {
    let conn = state.db.lock().unwrap();
    let auth = auth_from_headers(&headers, &conn, &state.secret)?;
    let row: Option<(i64, Option<i64>, i64)> = conn
        .query_row(
            "SELECT chat_id, deleted_at, scheduled_at FROM messages WHERE id = ?1",
            params![mid],
            |r| Ok((r.get(0)?, r.get(1)?, r.get(2)?)),
        )
        .optional()?;
    let Some((chat_id, deleted_at, scheduled_at)) = row else {
        return Err(ApiError::not_found("message not found"));
    };
    if deleted_at.is_some() {
        return Err(ApiError::bad_request("message was deleted"));
    }
    if scheduled_at > now_ms() {
        return Err(ApiError::bad_request("scheduled messages cannot be reacted to"));
    }
    member_role(&conn, chat_id, auth.id)?.ok_or_else(|| ApiError::forbidden("not a member"))?;
    let reaction = req.reaction.unwrap_or_default().trim().to_string();
    if reaction.chars().count() > 32 {
        return Err(ApiError::bad_request("reaction too long"));
    }
    if !reaction.is_empty() && reaction.chars().all(|c| c.is_ascii_alphanumeric() || c.is_ascii_punctuation()) {
        return Err(ApiError::bad_request("reaction must be an emoji"));
    }
    let chat_kind: String = conn.query_row("SELECT kind FROM chats WHERE id = ?1", params![chat_id], |r| r.get(0))?;
    if chat_kind != "dm" {
        let settings = chat_settings(&conn, chat_id)?;
        if settings["reactionsMode"].as_str() == Some("none") {
            return Err(ApiError::forbidden("reactions are disabled in this chat"));
        }
        if !reaction.is_empty() && settings["reactionsMode"].as_str() == Some("some") {
            let allowed = settings["availableReactions"]
                .as_array()
                .map(|a| a.iter().any(|v| v.as_str() == Some(reaction.as_str())))
                .unwrap_or(false);
            if !allowed {
                return Err(ApiError::bad_request("this reaction is not allowed in this chat"));
            }
        }
        if !reaction.is_empty()
            && effective_banned_rights(&conn, chat_id, auth.id)?
                .get("sendReactions")
                .and_then(|v| v.as_bool())
                .unwrap_or(false)
        {
            return Err(ApiError::forbidden("you are not allowed to send reactions in this chat"));
        }
    }
    if reaction.is_empty() {
        conn.execute(
            "DELETE FROM message_reactions WHERE message_id = ?1 AND user_id = ?2",
            params![mid, auth.id],
        )?;
    } else {
        conn.execute(
            "INSERT INTO message_reactions (message_id, user_id, reaction, created_at) VALUES (?1, ?2, ?3, ?4) \
             ON CONFLICT(message_id, user_id) DO UPDATE SET reaction = excluded.reaction, created_at = excluded.created_at",
            params![mid, auth.id, reaction, now_ms()],
        )?;
    }
    let msg = message_json(&conn, mid, false)?.ok_or_else(|| ApiError::internal("message disappeared"))?;
    let members = member_ids(&conn, chat_id)?;
    state.emit(
        members,
        json!({ "type": "message.reactions", "data": { "chatId": chat_id, "messageId": mid, "message": msg } }),
    );
    Ok(Json(msg))
}

#[derive(Deserialize)]
pub struct PinReq {
    pub pinned: bool,
}

pub async fn set_pin(
    State(state): State<AppState>,
    headers: HeaderMap,
    Path(mid): Path<i64>,
    Json(req): Json<PinReq>,
) -> ApiResult<Json<Value>> {
    let conn = state.db.lock().unwrap();
    let auth = auth_from_headers(&headers, &conn, &state.secret)?;
    let row: Option<(i64, Option<i64>, i64)> = conn
        .query_row(
            "SELECT chat_id, deleted_at, scheduled_at FROM messages WHERE id = ?1",
            params![mid],
            |r| Ok((r.get(0)?, r.get(1)?, r.get(2)?)),
        )
        .optional()?;
    let Some((chat_id, deleted_at, scheduled_at)) = row else {
        return Err(ApiError::not_found("message not found"));
    };
    if deleted_at.is_some() {
        return Err(ApiError::bad_request("message was deleted"));
    }
    if scheduled_at > now_ms() {
        return Err(ApiError::bad_request("scheduled messages cannot be pinned"));
    }
    member_role(&conn, chat_id, auth.id)?.ok_or_else(|| ApiError::forbidden("not a member"))?;
    let kind: String = conn.query_row("SELECT kind FROM chats WHERE id = ?1", params![chat_id], |r| r.get(0))?;
    if kind != "dm" && !has_admin_right(&conn, chat_id, auth.id, "pinMessages")? {
        return Err(ApiError::forbidden("you do not have permission to pin messages"));
    }
    let now = now_ms();
    if req.pinned {
        conn.execute(
            "UPDATE messages SET pinned = 1, pinned_at = ?1, pinned_by = ?2 WHERE id = ?3",
            params![now, auth.id, mid],
        )?;
    } else {
        conn.execute(
            "UPDATE messages SET pinned = 0, pinned_at = NULL, pinned_by = NULL WHERE id = ?1",
            params![mid],
        )?;
    }
    let msg = message_json(&conn, mid, false)?.ok_or_else(|| ApiError::internal("message disappeared"))?;
    if kind != "dm" {
        write_chat_admin_event(&conn, chat_id, auth.id, "pinMessage", json!({ "message": msg, "pinned": req.pinned }));
    }
    let members = member_ids(&conn, chat_id)?;
    state.emit(
        members,
        json!({ "type": "message.pin", "data": { "chatId": chat_id, "messageId": mid, "pinned": req.pinned, "message": msg } }),
    );
    Ok(Json(msg))
}

// ───────────────────────── chat invite links ─────────────────────────

#[derive(Clone, Debug)]
struct InviteRow {
    chat_id: i64,
    link: String,
    token: String,
    admin_id: i64,
    date: i64,
    start_date: i64,
    expire_date: i64,
    usage_limit: i64,
    request_needed: bool,
    title: String,
    revoked: bool,
    permanent: bool,
}

impl InviteRow {
    fn from_row(r: &rusqlite::Row<'_>) -> rusqlite::Result<Self> {
        Ok(Self {
            chat_id: r.get("chat_id")?,
            link: r.get("link")?,
            token: r.get("token")?,
            admin_id: r.get("admin_id")?,
            date: r.get("date")?,
            start_date: r.get("start_date")?,
            expire_date: r.get("expire_date")?,
            usage_limit: r.get("usage_limit")?,
            request_needed: r.get::<_, i64>("request_needed")? != 0,
            title: r.get("title")?,
            revoked: r.get::<_, i64>("revoked")? != 0,
            permanent: r.get::<_, i64>("permanent")? != 0,
        })
    }
}

#[derive(Deserialize)]
pub struct InviteFilter {
    pub revoked: Option<bool>,
}

#[derive(Deserialize)]
pub struct InviteLinkQuery {
    pub link: String,
}

#[derive(Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct CreateInviteReq {
    #[serde(default)]
    pub legacy_revoke_permanent: bool,
    pub expire_date: Option<i64>,
    pub usage_limit: Option<i64>,
    pub request_needed: Option<bool>,
    pub title: Option<String>,
}

#[derive(Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct EditInviteReq {
    pub link: String,
    pub revoked: Option<bool>,
    pub expire_date: Option<i64>,
    pub usage_limit: Option<i64>,
    pub request_needed: Option<bool>,
    pub title: Option<String>,
}

#[derive(Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct DeleteRevokedInvitesReq {
    #[serde(default)]
    pub admin_id: i64,
}

fn normalize_invite_ref(raw: &str) -> Option<String> {
    let mut s = raw.trim().to_ascii_lowercase();
    if s.is_empty() {
        return None;
    }
    if let Some(rest) = s.strip_prefix("tg://join?invite=") {
        s = rest.to_string();
    } else if let Some(rest) = s.strip_prefix("tg://resolve?invite=") {
        s = rest.to_string();
    } else {
        for prefix in [
            "https://t.me/+",
            "http://t.me/+",
            "https://telegram.me/+",
            "https://t.me/joinchat/",
            "http://t.me/joinchat/",
            "https://telegram.me/joinchat/",
            "t.me/+",
            "t.me/joinchat/",
            "telegram.me/+",
            "telegram.me/joinchat/",
        ] {
            if let Some(rest) = s.strip_prefix(prefix) {
                s = rest.to_string();
                break;
            }
        }
        if s.starts_with('+') {
            s = s[1..].to_string();
        }
    }
    let s = s.split(['?', '#', '/']).next().unwrap_or("").to_string();
    if !(8..=128).contains(&s.len()) || !s.chars().all(|c| c.is_ascii_alphanumeric() || c == '_' || c == '-') {
        return None;
    }
    Some(s)
}

fn invite_usage(conn: &Connection, inv: &InviteRow) -> rusqlite::Result<(i64, i64)> {
    let usage: i64 = conn.query_row(
        "SELECT COUNT(*) FROM chat_invite_importers WHERE chat_id = ?1 AND link = ?2",
        params![inv.chat_id, inv.link],
        |r| r.get(0),
    )?;
    let requested: i64 = conn.query_row(
        "SELECT COUNT(*) FROM chat_join_requests WHERE chat_id = ?1 AND link = ?2",
        params![inv.chat_id, inv.link],
        |r| r.get(0),
    )?;
    Ok((usage, requested))
}

fn invite_is_expired(conn: &Connection, inv: &InviteRow) -> rusqlite::Result<bool> {
    if inv.permanent {
        return Ok(false);
    }
    let now = now_ms();
    if inv.expire_date > 0 && inv.expire_date <= now {
        return Ok(true);
    }
    let (usage, _) = invite_usage(conn, inv)?;
    Ok(inv.usage_limit > 0 && usage >= inv.usage_limit)
}

fn invite_json(conn: &Connection, inv: &InviteRow) -> rusqlite::Result<Value> {
    let (usage, requested) = invite_usage(conn, inv)?;
    let expired = invite_is_expired(conn, inv)?;
    Ok(json!({
        "link": inv.link,
        "adminId": inv.admin_id,
        "date": inv.date,
        "startDate": inv.start_date,
        "expireDate": inv.expire_date,
        "usageLimit": inv.usage_limit,
        "usage": usage,
        "requested": requested,
        "revoked": inv.revoked,
        "permanent": inv.permanent,
        "requestNeeded": inv.request_needed,
        "title": inv.title,
        "expired": expired
    }))
}

fn find_invite(conn: &Connection, chat_id: i64, reference: &str) -> rusqlite::Result<Option<InviteRow>> {
    let Some(token) = normalize_invite_ref(reference) else { return Ok(None); };
    conn.query_row(
        "SELECT * FROM chat_invites WHERE chat_id = ?1 AND token = ?2",
        params![chat_id, token],
        InviteRow::from_row,
    )
    .optional()
}

fn find_invite_anywhere(conn: &Connection, reference: &str) -> rusqlite::Result<Option<InviteRow>> {
    let Some(token) = normalize_invite_ref(reference) else { return Ok(None); };
    conn.query_row(
        "SELECT * FROM chat_invites WHERE token = ?1",
        params![token],
        InviteRow::from_row,
    )
    .optional()
}

fn insert_invite(
    conn: &Connection,
    chat_id: i64,
    admin_id: i64,
    permanent: bool,
    expire_date: i64,
    usage_limit: i64,
    request_needed: bool,
    title: &str,
    now: i64,
) -> rusqlite::Result<InviteRow> {
    let mut bytes = [0u8; 16];
    rand::thread_rng().fill_bytes(&mut bytes);
    let token = hex::encode(bytes);
    let link = format!("https://t.me/+{token}");
    conn.execute(
        "INSERT INTO chat_invites (chat_id, link, token, admin_id, date, start_date, expire_date, usage_limit, request_needed, title, revoked, permanent) \
         VALUES (?1, ?2, ?3, ?4, ?5, ?5, ?6, ?7, ?8, ?9, 0, ?10)",
        params![
            chat_id,
            link,
            token,
            admin_id,
            now,
            if permanent { 0 } else { expire_date },
            if permanent || request_needed { 0 } else { usage_limit },
            if permanent { 0 } else if request_needed { 1 } else { 0 },
            if permanent { "" } else { title },
            if permanent { 1 } else { 0 }
        ],
    )?;
    find_invite(conn, chat_id, &link)?.ok_or_else(|| rusqlite::Error::QueryReturnedNoRows)
}

/// Every non-DM chat has one active primary invite link. Existing installations
/// get theirs lazily when a member first opens the chat.
fn ensure_permanent_invite(conn: &Connection, chat_id: i64) -> rusqlite::Result<Option<InviteRow>> {
    let meta: Option<(String, i64)> = conn
        .query_row("SELECT kind, owner_id FROM chats WHERE id = ?1", params![chat_id], |r| Ok((r.get(0)?, r.get(1)?)))
        .optional()?;
    let Some((kind, owner_id)) = meta else { return Ok(None); };
    if kind == "dm" {
        return Ok(None);
    }
    if let Some(existing) = conn
        .query_row(
            "SELECT * FROM chat_invites WHERE chat_id = ?1 AND permanent = 1 AND revoked = 0 LIMIT 1",
            params![chat_id],
            InviteRow::from_row,
        )
        .optional()?
    {
        return Ok(Some(existing));
    }
    let now = now_ms();
    Ok(Some(insert_invite(conn, chat_id, owner_id, true, 0, 0, false, "", now)?))
}

fn replace_permanent_invite(conn: &Connection, chat_id: i64, admin_id: i64, now: i64) -> rusqlite::Result<(Option<InviteRow>, InviteRow)> {
    let old = conn
        .query_row(
            "SELECT * FROM chat_invites WHERE chat_id = ?1 AND permanent = 1 AND revoked = 0 ORDER BY date DESC LIMIT 1",
            params![chat_id],
            InviteRow::from_row,
        )
        .optional()?;
    conn.execute(
        "UPDATE chat_invites SET revoked = 1 WHERE chat_id = ?1 AND permanent = 1 AND revoked = 0",
        params![chat_id],
    )?;
    let new = insert_invite(conn, chat_id, admin_id, true, 0, 0, false, "", now)?;
    let old = match old {
        Some(row) => find_invite(conn, chat_id, &row.link)?,
        None => None,
    };
    Ok((old, new))
}

fn invite_error_expired() -> ApiError {
    ApiError::new(StatusCode::GONE, "INVITE_HASH_EXPIRED", "invite link has expired or was revoked")
}

fn invite_chat_kind(conn: &Connection, chat_id: i64) -> ApiResult<String> {
    let kind: Option<String> = conn
        .query_row("SELECT kind FROM chats WHERE id = ?1", params![chat_id], |r| r.get(0))
        .optional()?;
    let kind = kind.ok_or_else(|| ApiError::not_found("chat not found"))?;
    if kind == "dm" {
        return Err(ApiError::bad_request("direct messages do not have invite links"));
    }
    Ok(kind)
}

fn require_invite_manager(conn: &Connection, chat_id: i64, user_id: i64) -> ApiResult<()> {
    invite_chat_kind(conn, chat_id)?;
    let role = member_role(conn, chat_id, user_id)?.ok_or_else(|| ApiError::forbidden("not a member"))?;
    if role == "owner" || has_admin_right(conn, chat_id, user_id, "inviteUsers")? {
        Ok(())
    } else {
        Err(ApiError::forbidden("you do not have permission to manage invite links"))
    }
}

fn validate_invite_title(title: Option<&str>) -> ApiResult<String> {
    let value = title.unwrap_or("").trim().to_string();
    if value.chars().count() > 32 {
        return Err(ApiError::bad_request("invite title must be at most 32 characters"));
    }
    Ok(value)
}

pub async fn list_chat_invites(
    State(state): State<AppState>,
    headers: HeaderMap,
    Path(id): Path<i64>,
    Query(filter): Query<InviteFilter>,
) -> ApiResult<Json<Value>> {
    let conn = state.db.lock().unwrap();
    let auth = auth_from_headers(&headers, &conn, &state.secret)?;
    require_invite_manager(&conn, id, auth.id)?;
    let mut stmt = conn.prepare("SELECT * FROM chat_invites WHERE chat_id = ?1 ORDER BY date DESC, link")?;
    let rows = stmt.query_map(params![id], InviteRow::from_row)?;
    let mut invites = Vec::new();
    for inv in rows.flatten() {
        if filter.revoked.is_some_and(|wanted| wanted != inv.revoked) {
            continue;
        }
        invites.push(invite_json(&conn, &inv)?);
    }
    Ok(Json(json!({ "invites": invites })))
}

pub async fn create_chat_invite(
    State(state): State<AppState>,
    headers: HeaderMap,
    Path(id): Path<i64>,
    Json(req): Json<CreateInviteReq>,
) -> ApiResult<Json<Value>> {
    let conn = state.db.lock().unwrap();
    let auth = auth_from_headers(&headers, &conn, &state.secret)?;
    require_invite_manager(&conn, id, auth.id)?;
    let now = now_ms();
    let mut out;
    if req.legacy_revoke_permanent {
        let (old, new) = replace_permanent_invite(&conn, id, auth.id, now)?;
        out = json!({ "invite": invite_json(&conn, &new)?, "newInvite": Value::Null });
        if let Some(old) = old {
            out["revoked"] = invite_json(&conn, &old)?;
        }
        write_audit_log(&conn, Some(auth.id), "invite.permanent.replace", &format!("{id}:{}", new.link));
        return Ok(Json(out));
    }
    let title = validate_invite_title(req.title.as_deref())?;
    let expire_date = req.expire_date.unwrap_or(0);
    let usage_limit = req.usage_limit.unwrap_or(0);
    let request_needed = req.request_needed.unwrap_or(false);
    if expire_date < 0 {
        return Err(ApiError::bad_request("expireDate must not be negative"));
    }
    if expire_date > 0 && expire_date <= now {
        return Err(ApiError::bad_request("expireDate must be in the future"));
    }
    if usage_limit < 0 {
        return Err(ApiError::bad_request("usageLimit must not be negative"));
    }
    let new = insert_invite(
        &conn,
        id,
        auth.id,
        false,
        expire_date,
        usage_limit,
        request_needed,
        &title,
        now,
    )?;
    out = json!({ "invite": invite_json(&conn, &new)?, "revoked": Value::Null, "newInvite": Value::Null });
    write_audit_log(&conn, Some(auth.id), "invite.create", &format!("{id}:{}", new.link));
    Ok(Json(out))
}

pub async fn edit_chat_invite(
    State(state): State<AppState>,
    headers: HeaderMap,
    Path(id): Path<i64>,
    Json(req): Json<EditInviteReq>,
) -> ApiResult<Json<Value>> {
    let conn = state.db.lock().unwrap();
    let auth = auth_from_headers(&headers, &conn, &state.secret)?;
    require_invite_manager(&conn, id, auth.id)?;
    let inv = find_invite(&conn, id, &req.link)?.ok_or_else(|| ApiError::not_found("invite link not found"))?;
    let now = now_ms();
    if req.revoked == Some(true) {
        if inv.revoked {
            return Ok(Json(json!({ "invite": invite_json(&conn, &inv)?, "newInvite": Value::Null })));
        }
        if inv.permanent {
            let (old, new) = replace_permanent_invite(&conn, id, inv.admin_id, now)?;
            write_audit_log(&conn, Some(auth.id), "invite.permanent.revoke", &format!("{id}:{}", inv.link));
            return Ok(Json(json!({
                "invite": invite_json(&conn, old.as_ref().unwrap_or(&inv))?,
                "newInvite": invite_json(&conn, &new)?
            })));
        }
        conn.execute(
            "UPDATE chat_invites SET revoked = 1 WHERE chat_id = ?1 AND link = ?2",
            params![id, inv.link],
        )?;
        let updated = find_invite(&conn, id, &inv.link)?.ok_or_else(|| ApiError::internal("invite disappeared"))?;
        write_audit_log(&conn, Some(auth.id), "invite.revoke", &format!("{id}:{}", inv.link));
        return Ok(Json(json!({ "invite": invite_json(&conn, &updated)?, "newInvite": Value::Null })));
    }
    if inv.revoked {
        return Err(ApiError::bad_request("revoked invite links cannot be edited"));
    }
    if inv.permanent {
        if req.expire_date.is_some() || req.usage_limit.is_some() || req.request_needed.is_some() || req.title.is_some() {
            return Err(ApiError::bad_request("the primary invite link cannot be edited; replace it instead"));
        }
        return Ok(Json(json!({ "invite": invite_json(&conn, &inv)?, "newInvite": Value::Null })));
    }
    let mut expire_date = inv.expire_date;
    let mut usage_limit = inv.usage_limit;
    let mut request_needed = inv.request_needed;
    let mut title = inv.title.clone();
    if let Some(value) = req.expire_date {
        if value < 0 || (value > 0 && value <= now) {
            return Err(ApiError::bad_request("expireDate must be in the future or zero"));
        }
        expire_date = value;
    }
    if let Some(value) = req.usage_limit {
        if value < 0 {
            return Err(ApiError::bad_request("usageLimit must not be negative"));
        }
        usage_limit = value;
    }
    if let Some(value) = req.request_needed {
        request_needed = value;
    }
    if req.title.is_some() {
        title = validate_invite_title(req.title.as_deref())?;
    }
    if request_needed {
        usage_limit = 0;
    }
    let (usage, _) = invite_usage(&conn, &inv)?;
    if usage_limit > 0 && usage >= usage_limit {
        return Err(ApiError::bad_request("usageLimit must be greater than the number of users who already joined"));
    }
    conn.execute(
        "UPDATE chat_invites SET expire_date = ?1, usage_limit = ?2, request_needed = ?3, title = ?4 WHERE chat_id = ?5 AND link = ?6",
        params![expire_date, usage_limit, if request_needed { 1 } else { 0 }, title, id, inv.link],
    )?;
    let updated = find_invite(&conn, id, &inv.link)?.ok_or_else(|| ApiError::internal("invite disappeared"))?;
    write_audit_log(&conn, Some(auth.id), "invite.edit", &format!("{id}:{}", inv.link));
    Ok(Json(json!({ "invite": invite_json(&conn, &updated)?, "newInvite": Value::Null })))
}

pub async fn delete_chat_invite(
    State(state): State<AppState>,
    headers: HeaderMap,
    Path(id): Path<i64>,
    Query(query): Query<InviteLinkQuery>,
) -> ApiResult<Json<Value>> {
    let conn = state.db.lock().unwrap();
    let auth = auth_from_headers(&headers, &conn, &state.secret)?;
    require_invite_manager(&conn, id, auth.id)?;
    let inv = find_invite(&conn, id, &query.link)?.ok_or_else(|| ApiError::not_found("invite link not found"))?;
    if !inv.revoked {
        return Err(ApiError::bad_request("revoke the invite link before deleting it"));
    }
    conn.execute("DELETE FROM chat_invite_importers WHERE chat_id = ?1 AND link = ?2", params![id, inv.link])?;
    conn.execute("DELETE FROM chat_invites WHERE chat_id = ?1 AND link = ?2", params![id, inv.link])?;
    write_audit_log(&conn, Some(auth.id), "invite.delete", &format!("{id}:{}", inv.link));
    Ok(Json(json!({ "ok": true })))
}

pub async fn delete_revoked_chat_invites(
    State(state): State<AppState>,
    headers: HeaderMap,
    Path(id): Path<i64>,
    Json(req): Json<DeleteRevokedInvitesReq>,
) -> ApiResult<Json<Value>> {
    let conn = state.db.lock().unwrap();
    let auth = auth_from_headers(&headers, &conn, &state.secret)?;
    require_invite_manager(&conn, id, auth.id)?;
    let admin_id = if req.admin_id > 0 { req.admin_id } else { auth.id };
    if admin_id != auth.id {
        let role = member_role(&conn, id, auth.id)?.unwrap_or_default();
        if role != "owner" {
            return Err(ApiError::forbidden("only the owner can clear another administrator's revoked links"));
        }
    }
    let links: Vec<String> = {
        let mut stmt = conn.prepare("SELECT link FROM chat_invites WHERE chat_id = ?1 AND admin_id = ?2 AND revoked = 1")?;
        let rows = stmt.query_map(params![id, admin_id], |r| r.get(0))?;
        rows.filter_map(|x| x.ok()).collect()
    };
    for link in &links {
        conn.execute("DELETE FROM chat_invite_importers WHERE chat_id = ?1 AND link = ?2", params![id, link])?;
        conn.execute("DELETE FROM chat_invites WHERE chat_id = ?1 AND link = ?2", params![id, link])?;
    }
    write_audit_log(&conn, Some(auth.id), "invite.deleteRevoked", &format!("{id}:{admin_id}:{}", links.len()));
    Ok(Json(json!({ "ok": true, "deleted": links.len() })))
}

fn active_invite(conn: &Connection, reference: &str) -> ApiResult<InviteRow> {
    let inv = find_invite_anywhere(conn, reference)?.ok_or_else(invite_error_expired)?;
    if inv.revoked || invite_is_expired(conn, &inv)? {
        return Err(invite_error_expired());
    }
    Ok(inv)
}

pub async fn check_chat_invite(
    State(state): State<AppState>,
    headers: HeaderMap,
    Path(hash): Path<String>,
) -> ApiResult<Json<Value>> {
    let conn = state.db.lock().unwrap();
    let auth = auth_from_headers(&headers, &conn, &state.secret)?;
    let inv = active_invite(&conn, &hash)?;
    let meta: Option<(String, String, String, Option<String>)> = conn
        .query_row(
            "SELECT kind, title, about, username FROM chats WHERE id = ?1",
            params![inv.chat_id],
            |r| Ok((r.get(0)?, r.get(1)?, r.get(2)?, r.get(3)?)),
        )
        .optional()?;
    let Some((kind, title, about, username)) = meta else { return Err(invite_error_expired()); };
    let already = member_role(&conn, inv.chat_id, auth.id)?.is_some();
    let member_count: i64 = conn.query_row(
        "SELECT COUNT(*) FROM chat_members WHERE chat_id = ?1",
        params![inv.chat_id],
        |r| r.get(0),
    )?;
    let mut members = Vec::new();
    {
        let mut stmt = conn.prepare(
            "SELECT u.* FROM chat_members cm JOIN users u ON u.id = cm.user_id WHERE cm.chat_id = ?1 ORDER BY cm.joined_at LIMIT 50",
        )?;
        let rows = stmt.query_map(params![inv.chat_id], |r| user_json(r))?;
        members = rows.filter_map(|x| x.ok()).collect();
    }
    let chat = if already {
        chat_json(&conn, inv.chat_id, auth.id)?.unwrap_or(Value::Null)
    } else {
        Value::Null
    };
    Ok(Json(json!({
        "invite": invite_json(&conn, &inv)?,
        "chat": chat,
        "title": title,
        "about": about,
        "kind": kind,
        "username": username,
        "memberCount": member_count,
        "members": members,
        "alreadyMember": already
    })))
}

pub async fn import_chat_invite(
    State(state): State<AppState>,
    headers: HeaderMap,
    Path(hash): Path<String>,
) -> ApiResult<Json<Value>> {
    let conn = state.db.lock().unwrap();
    let auth = auth_from_headers(&headers, &conn, &state.secret)?;
    let inv = active_invite(&conn, &hash)?;
    let chat_id = inv.chat_id;
    let settings = chat_settings(&conn, chat_id)?;
    if is_view_banned(&conn, chat_id, auth.id)? {
        return Err(ApiError::forbidden("you are banned from this chat"));
    }
    if member_role(&conn, chat_id, auth.id)?.is_some() {
        let _ = conn.execute(
            "DELETE FROM chat_join_requests WHERE chat_id = ?1 AND user_id = ?2 AND link = ?3",
            params![chat_id, auth.id, inv.link],
        );
        let chat = chat_json(&conn, chat_id, auth.id)?;
        return Ok(Json(json!({ "ok": true, "pending": false, "alreadyMember": true, "chatId": chat_id, "chat": chat })));
    }
    let now = now_ms();
    let needs_approval = inv.request_needed || settings["joinByRequest"].as_bool().unwrap_or(false);
    if needs_approval {
        conn.execute(
            "INSERT INTO chat_join_requests (chat_id, user_id, created_at, link) VALUES (?1, ?2, ?3, ?4) \
             ON CONFLICT(chat_id, user_id) DO UPDATE SET created_at = excluded.created_at, link = excluded.link",
            params![chat_id, auth.id, now, inv.link],
        )?;
        let admins: Vec<i64> = member_ids(&conn, chat_id)?
            .into_iter()
            .filter(|uid| {
                has_admin_right(&conn, chat_id, *uid, "inviteUsers").unwrap_or(false)
                    || has_admin_right(&conn, chat_id, *uid, "banUsers").unwrap_or(false)
            })
            .collect();
        state.emit(
            admins,
            json!({ "type": "joinRequest.update", "data": { "chatId": chat_id, "userId": auth.id } }),
        );
        write_audit_log(&conn, Some(auth.id), "invite.request", &format!("{chat_id}:{}", inv.link));
        return Ok(Json(json!({ "ok": true, "pending": true, "chatId": chat_id, "chat": null })));
    }
    let joined = conn.execute(
        "INSERT OR IGNORE INTO chat_members (chat_id, user_id, role, joined_at) VALUES (?1, ?2, 'member', ?3)",
        params![chat_id, auth.id, now],
    )?;
    if joined > 0 {
        write_chat_admin_event(&conn, chat_id, auth.id, "participantJoin", json!({ "userId": auth.id, "link": inv.link }));
    }
    conn.execute(
        "INSERT INTO chat_invite_importers (chat_id, link, user_id, date, approved_by) VALUES (?1, ?2, ?3, ?4, 0) \
         ON CONFLICT(chat_id, link, user_id) DO UPDATE SET date = excluded.date, approved_by = 0",
        params![chat_id, inv.link, auth.id, now],
    )?;
    let all = member_ids(&conn, chat_id)?;
    let chat = chat_json(&conn, chat_id, auth.id)?;
    if let Some(ref c) = chat {
        state.emit(vec![auth.id], json!({ "type": "chat.new", "data": { "chat": c } }));
        state.emit(all, json!({ "type": "member.update", "data": { "chatId": chat_id } }));
    }
    write_audit_log(&conn, Some(auth.id), "invite.join", &format!("{chat_id}:{}", inv.link));
    Ok(Json(json!({ "ok": true, "pending": false, "chatId": chat_id, "chat": chat })))
}

// ---- Dialog filters (folders): persisted per account, not just local UI state. ----

#[derive(Deserialize, Default)]
#[serde(rename_all = "camelCase")]
pub struct DialogFilterInput {
    pub title: Option<String>,
    pub emoticon: Option<String>,
    pub color: Option<i64>,
    #[serde(default)]
    pub title_noanimate: bool,
    #[serde(default)]
    pub contacts: bool,
    #[serde(default)]
    pub non_contacts: bool,
    #[serde(default)]
    pub groups: bool,
    #[serde(default)]
    pub broadcasts: bool,
    #[serde(default)]
    pub bots: bool,
    #[serde(default)]
    pub exclude_muted: bool,
    #[serde(default)]
    pub exclude_read: bool,
    #[serde(default)]
    pub exclude_archived: bool,
    #[serde(default)]
    pub include_peers: Vec<i64>,
    #[serde(default)]
    pub exclude_peers: Vec<i64>,
    #[serde(default)]
    pub pinned_peers: Vec<i64>,
}

#[derive(Deserialize)]
pub struct DialogFilterOrderInput {
    #[serde(default)]
    pub order: Vec<i64>,
}

fn dialog_filter_json(row: &rusqlite::Row<'_>) -> rusqlite::Result<Value> {
    let parse_peers = |s: String| -> Vec<i64> { serde_json::from_str(&s).unwrap_or_default() };
    Ok(json!({
        "id": row.get::<_, i64>(0)?,
        "title": row.get::<_, String>(1)?,
        "emoticon": row.get::<_, Option<String>>(2)?,
        "color": row.get::<_, Option<i64>>(3)?,
        "titleNoanimate": row.get::<_, i64>(4)? != 0,
        "contacts": row.get::<_, i64>(5)? != 0,
        "nonContacts": row.get::<_, i64>(6)? != 0,
        "groups": row.get::<_, i64>(7)? != 0,
        "broadcasts": row.get::<_, i64>(8)? != 0,
        "bots": row.get::<_, i64>(9)? != 0,
        "excludeMuted": row.get::<_, i64>(10)? != 0,
        "excludeRead": row.get::<_, i64>(11)? != 0,
        "excludeArchived": row.get::<_, i64>(12)? != 0,
        "includePeers": parse_peers(row.get::<_, String>(13)?),
        "excludePeers": parse_peers(row.get::<_, String>(14)?),
        "pinnedPeers": parse_peers(row.get::<_, String>(15)?),
    }))
}

pub async fn list_dialog_filters(State(state): State<AppState>, headers: HeaderMap) -> ApiResult<Json<Value>> {
    let auth = auth_user(&state.db.lock().unwrap(), &headers, &state.secret)?;
    let conn = state.db.lock().unwrap();
    let mut stmt = conn.prepare(
        "SELECT filter_id, title, emoticon, color, title_noanimate, contacts, non_contacts, groups, broadcasts, bots, \
         exclude_muted, exclude_read, exclude_archived, include_peers, exclude_peers, pinned_peers \
         FROM dialog_filters WHERE user_id = ?1 ORDER BY position ASC, filter_id ASC",
    )?;
    let rows = stmt.query_map([auth.id], dialog_filter_json)?;
    let mut filters = Vec::new();
    for row in rows {
        filters.push(row?);
    }
    Ok(Json(json!({ "filters": filters })))
}

fn valid_filter_peers(list: Vec<i64>) -> Vec<i64> {
    let mut seen = HashSet::new();
    list.into_iter().filter(|id| *id != 0 && seen.insert(*id)).take(500).collect()
}

pub async fn save_dialog_filter(
    State(state): State<AppState>,
    headers: HeaderMap,
    Path(filter_id): Path<i64>,
    Json(req): Json<DialogFilterInput>,
) -> ApiResult<Json<Value>> {
    let auth = auth_user(&state.db.lock().unwrap(), &headers, &state.secret)?;
    if !(1..=255).contains(&filter_id) {
        return Err(ApiError::bad_request("invalid dialog filter id"));
    }
    let title = req.title.unwrap_or_default().trim().chars().take(80).collect::<String>();
    if title.is_empty() {
        return Err(ApiError::bad_request("dialog filter title is required"));
    }
    let emoticon = req.emoticon.filter(|s| !s.trim().is_empty()).map(|s| s.chars().take(16).collect::<String>());
    let color = req.color.filter(|c| (0..=0x7fff_ffff).contains(c));
    let include = valid_filter_peers(req.include_peers);
    let exclude = valid_filter_peers(req.exclude_peers);
    let pinned = valid_filter_peers(req.pinned_peers);
    let mut conn = state.db.lock().unwrap();
    let tx = conn.transaction()?;
    let exists: bool = tx
        .query_row("SELECT 1 FROM dialog_filters WHERE user_id = ?1 AND filter_id = ?2", params![auth.id, filter_id], |_| Ok(true))
        .optional()?
        .unwrap_or(false);
    if !exists {
        let count: i64 = tx.query_row("SELECT COUNT(*) FROM dialog_filters WHERE user_id = ?1", [auth.id], |r| r.get(0))?;
        if count >= 20 {
            return Err(ApiError::bad_request("too many dialog filters (maximum 20)"));
        }
    }
    let position: i64 = tx
        .query_row(
            "SELECT COALESCE((SELECT position FROM dialog_filters WHERE user_id = ?1 AND filter_id = ?2), \
             COALESCE((SELECT MAX(position) + 1 FROM dialog_filters WHERE user_id = ?1), 0))",
            params![auth.id, filter_id],
            |r| r.get(0),
        )?;
    tx.execute(
        "INSERT INTO dialog_filters (user_id, filter_id, position, title, emoticon, color, title_noanimate, contacts, non_contacts, groups, broadcasts, bots, exclude_muted, exclude_read, exclude_archived, include_peers, exclude_peers, pinned_peers, updated_at) \
         VALUES (?1, ?2, ?3, ?4, ?5, ?6, ?7, ?8, ?9, ?10, ?11, ?12, ?13, ?14, ?15, ?16, ?17, ?18, ?19) \
         ON CONFLICT(user_id, filter_id) DO UPDATE SET title = excluded.title, emoticon = excluded.emoticon, color = excluded.color, \
         title_noanimate = excluded.title_noanimate, contacts = excluded.contacts, non_contacts = excluded.non_contacts, groups = excluded.groups, \
         broadcasts = excluded.broadcasts, bots = excluded.bots, exclude_muted = excluded.exclude_muted, exclude_read = excluded.exclude_read, \
         exclude_archived = excluded.exclude_archived, include_peers = excluded.include_peers, exclude_peers = excluded.exclude_peers, \
         pinned_peers = excluded.pinned_peers, updated_at = excluded.updated_at",
        params![
            auth.id, filter_id, position, title, emoticon, color, req.title_noanimate as i64,
            req.contacts as i64, req.non_contacts as i64, req.groups as i64, req.broadcasts as i64, req.bots as i64,
            req.exclude_muted as i64, req.exclude_read as i64, req.exclude_archived as i64,
            serde_json::to_string(&include).unwrap(), serde_json::to_string(&exclude).unwrap(), serde_json::to_string(&pinned).unwrap(), now_ms()
        ],
    )?;
    tx.commit()?;
    Ok(Json(json!({ "ok": true, "id": filter_id })))
}

pub async fn delete_dialog_filter(
    State(state): State<AppState>,
    headers: HeaderMap,
    Path(filter_id): Path<i64>,
) -> ApiResult<Json<Value>> {
    let auth = auth_user(&state.db.lock().unwrap(), &headers, &state.secret)?;
    let conn = state.db.lock().unwrap();
    conn.execute("DELETE FROM dialog_filters WHERE user_id = ?1 AND filter_id = ?2", params![auth.id, filter_id])?;
    Ok(Json(json!({ "ok": true })))
}

pub async fn reorder_dialog_filters(
    State(state): State<AppState>,
    headers: HeaderMap,
    Json(req): Json<DialogFilterOrderInput>,
) -> ApiResult<Json<Value>> {
    let auth = auth_user(&state.db.lock().unwrap(), &headers, &state.secret)?;
    let mut conn = state.db.lock().unwrap();
    let tx = conn.transaction()?;
    tx.execute("UPDATE dialog_filters SET position = position + 1000 WHERE user_id = ?1", [auth.id])?;
    let mut pos = 0i64;
    for id in req.order {
        if id <= 0 {
            continue;
        }
        let changed = tx.execute(
            "UPDATE dialog_filters SET position = ?1 WHERE user_id = ?2 AND filter_id = ?3",
            params![pos, auth.id, id],
        )?;
        if changed > 0 {
            pos += 1;
        }
    }
    tx.commit()?;
    Ok(Json(json!({ "ok": true })))
}

fn privacy_allows(conn: &Connection, owner_id: i64, viewer_id: i64, key: &str) -> bool {
    if owner_id == viewer_id {
        return true;
    }
    let raw: Option<String> = match conn.query_row(
        "SELECT rules_json FROM privacy_rules WHERE user_id = ?1 AND key = ?2",
        params![owner_id, key],
        |r| r.get(0),
    ).optional() {
        Ok(v) => v,
        Err(_) => return true,
    };
    let Some(raw) = raw else { return true; };
    let rules: Vec<Value> = serde_json::from_str(&raw).unwrap_or_default();
    if rules.is_empty() {
        return true;
    }
    let mut allowed = true;
    for rule in rules {
        let kind = rule.get("type").and_then(Value::as_str).unwrap_or("");
        let listed = rule.get("users").and_then(Value::as_array)
            .map(|list| list.iter().any(|v| v.as_i64() == Some(viewer_id)))
            .unwrap_or(false);
        allowed = match kind {
            "allow_all" => true,
            "disallow_all" => false,
            "allow_contacts" | "allow_close_friends" | "allow_premium" | "allow_bots" => false,
            "disallow_contacts" | "disallow_bots" => true,
            "allow_users" | "allow_chat_participants" => listed,
            "disallow_users" | "disallow_chat_participants" => !listed,
            _ => allowed,
        };
    }
    allowed
}

// ---- Account privacy settings: stored per account and exposed as normalized rule lists. ----

#[derive(Deserialize)]
pub struct PrivacyRuleInput {
    #[serde(rename = "type")]
    pub kind: String,
    #[serde(default)]
    pub users: Vec<i64>,
}

#[derive(Deserialize)]
pub struct PrivacyPutInput {
    #[serde(default)]
    pub rules: Vec<PrivacyRuleInput>,
}

fn sanitize_privacy_rules(input: Vec<PrivacyRuleInput>) -> ApiResult<Vec<Value>> {
    if input.is_empty() || input.len() > 32 {
        return Err(ApiError::bad_request("privacy rules must contain 1-32 entries"));
    }
    let allowed = [
        "allow_all", "disallow_all", "allow_contacts", "disallow_contacts", "allow_users", "disallow_users",
        "allow_chat_participants", "disallow_chat_participants", "allow_close_friends", "allow_premium",
        "allow_bots", "disallow_bots",
    ];
    let mut out = Vec::new();
    for rule in input {
        if !allowed.contains(&rule.kind.as_str()) {
            return Err(ApiError::bad_request("unsupported privacy rule type"));
        }
        if matches!(rule.kind.as_str(), "allow_users" | "disallow_users" | "allow_chat_participants" | "disallow_chat_participants") {
            let ids: Vec<i64> = rule.users.into_iter().filter(|id| *id != 0).take(500).collect();
            if ids.is_empty() {
                continue;
            }
            out.push(json!({ "type": rule.kind, "users": ids }));
        } else {
            out.push(json!({ "type": rule.kind }));
        }
    }
    if out.is_empty() {
        return Err(ApiError::bad_request("privacy rules cannot be empty"));
    }
    Ok(out)
}

fn valid_privacy_key(key: &str) -> bool {
    !key.is_empty() && key.len() <= 64 && key.chars().all(|c| c.is_ascii_alphanumeric() || c == '_' || c == '-')
}

pub async fn get_privacy_rules(State(state): State<AppState>, headers: HeaderMap) -> ApiResult<Json<Value>> {
    let conn = state.db.lock().unwrap();
    let auth = auth_user(&conn, &headers, &state.secret)?;
    let mut stmt = conn.prepare("SELECT key, rules_json FROM privacy_rules WHERE user_id = ?1 ORDER BY key")?;
    let rows = stmt.query_map([auth.id], |r| Ok((r.get::<_, String>(0)?, r.get::<_, String>(1)?)))?;
    let mut rules = serde_json::Map::new();
    for row in rows {
        let (key, raw) = row?;
        let parsed: Value = serde_json::from_str(&raw).unwrap_or_else(|_| json!([]));
        rules.insert(key, parsed);
    }
    Ok(Json(json!({ "rules": rules })))
}

pub async fn put_privacy_rules(
    State(state): State<AppState>,
    headers: HeaderMap,
    Path(key): Path<String>,
    Json(req): Json<PrivacyPutInput>,
) -> ApiResult<Json<Value>> {
    let auth = {
        let conn = state.db.lock().unwrap();
        auth_user(&conn, &headers, &state.secret)?
    };
    if !valid_privacy_key(&key) {
        return Err(ApiError::bad_request("invalid privacy key"));
    }
    let rules = sanitize_privacy_rules(req.rules)?;
    let raw = serde_json::to_string(&rules).unwrap();
    let conn = state.db.lock().unwrap();
    conn.execute(
        "INSERT INTO privacy_rules (user_id, key, rules_json, updated_at) VALUES (?1, ?2, ?3, ?4) \
         ON CONFLICT(user_id, key) DO UPDATE SET rules_json = excluded.rules_json, updated_at = excluded.updated_at",
        params![auth.id, key, raw, now_ms()],
    )?;
    Ok(Json(json!({ "ok": true, "key": key, "rules": rules })))
}


#[derive(Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct ReportInput {
    pub peer_id: i64,
    #[serde(default)]
    pub message_ids: Vec<i64>,
    #[serde(default)]
    pub option_hex: String,
    #[serde(default)]
    pub comment: String,
}

/// Persist a user-submitted abuse report. The report is kept for moderators
/// instead of being acknowledged and discarded by the client routing layer.
pub async fn send_report(
    State(state): State<AppState>,
    headers: HeaderMap,
    Json(req): Json<ReportInput>,
) -> ApiResult<Json<Value>> {
    let auth = {
        let conn = state.db.lock().unwrap();
        auth_user(&conn, &headers, &state.secret)?
    };
    if req.peer_id == 0 {
        return Err(ApiError::bad_request("report target is required"));
    }
    if req.message_ids.len() > 100 {
        return Err(ApiError::bad_request("too many reported messages"));
    }
    let mut ids: Vec<i64> = req.message_ids.into_iter().filter(|id| *id > 0).collect();
    ids.sort_unstable();
    ids.dedup();
    if req.option_hex.len() > 256 || !req.option_hex.chars().all(|c| c.is_ascii_hexdigit()) {
        return Err(ApiError::bad_request("invalid report option"));
    }
    let comment = req.comment.trim().to_string();
    if comment.chars().count() > 1000 {
        return Err(ApiError::bad_request("report comment is too long"));
    }
    let conn = state.db.lock().unwrap();
    conn.execute(
        "INSERT INTO reports (reporter_id, peer_id, message_ids, option_hex, comment, created_at) VALUES (?1, ?2, ?3, ?4, ?5, ?6)",
        params![auth.id, req.peer_id, serde_json::to_string(&ids).unwrap(), req.option_hex, comment, now_ms()],
    )?;
    let id = conn.last_insert_rowid();
    Ok(Json(json!({ "ok": true, "id": id })))
}

#[derive(Deserialize)]
pub struct GifSearchQuery {
    #[serde(default)]
    pub q: String,
    pub offset: Option<i64>,
    pub limit: Option<i64>,
}

/// Searches the GIFs this account can already see: its own uploads, saved GIFs,
/// and GIF media present in messages of chats it belongs to. Deleted, scheduled
/// and per-user hidden messages are excluded. Matching is against the media
/// filename/MIME (captions are end-to-end encrypted and never inspected here).
pub async fn search_gifs(
    State(state): State<AppState>,
    headers: HeaderMap,
    Query(q): Query<GifSearchQuery>,
) -> ApiResult<Json<Value>> {
    let conn = state.db.lock().unwrap();
    let auth = auth_from_headers(&headers, &conn, &state.secret)?;
    let limit = q.limit.unwrap_or(50).clamp(1, 100);
    let offset = q.offset.unwrap_or(0).clamp(0, 100_000);
    let needle = q.q.trim().to_lowercase();
    let now = now_ms();
    let mut stmt = conn.prepare(
        "SELECT DISTINCT m.id FROM media m WHERE \
         (m.owner_id = ?1 OR EXISTS (SELECT 1 FROM saved_media s WHERE s.user_id = ?1 AND s.kind = 'gif' AND s.media_id = m.id) OR EXISTS (\
           SELECT 1 FROM messages msg JOIN chat_members cm ON cm.chat_id = msg.chat_id \
           WHERE cm.user_id = ?1 AND (msg.media_id = m.id OR msg.video_media_id = m.id) \
           AND msg.deleted_at IS NULL AND (msg.scheduled_at = 0 OR msg.scheduled_at <= ?4) \
           AND NOT EXISTS (SELECT 1 FROM message_hidden mh WHERE mh.message_id = msg.id AND mh.user_id = ?1))) \
         AND lower(COALESCE(m.mime, '')) IN ('image/gif', 'video/mp4', 'video/webm') \
         AND (?2 = '' OR instr(lower(COALESCE(m.filename, '')), ?2) > 0 OR lower(COALESCE(m.mime, '')) LIKE '%' || ?2 || '%') \
         ORDER BY m.id DESC LIMIT ?3 OFFSET ?5",
    )?;
    let ids: Vec<i64> = stmt
        .query_map(params![auth.id, needle, limit + 1, now, offset], |r| r.get(0))?
        .filter_map(Result::ok)
        .collect();
    let has_more = ids.len() as i64 > limit;
    let mut items = Vec::new();
    for mid in ids.into_iter().take(limit as usize) {
        let media = crate::repo::media_json(&conn, Some(mid))?;
        if !media.is_null() {
            items.push(media);
        }
    }
    Ok(Json(json!({ "media": items, "hasMore": has_more })))
}

fn saved_media_kind(kind: &str) -> ApiResult<&'static str> {
    match kind {
        "gif" => Ok("gif"),
        "recent" => Ok("recent"),
        "fav" => Ok("fav"),
        _ => Err(ApiError::bad_request("invalid saved media kind")),
    }
}

pub async fn list_saved_media(
    State(state): State<AppState>,
    headers: HeaderMap,
    Path(kind): Path<String>,
) -> ApiResult<Json<Value>> {
    let kind = saved_media_kind(&kind)?;
    let auth = {
        let conn = state.db.lock().unwrap();
        auth_user(&conn, &headers, &state.secret)?
    };
    let conn = state.db.lock().unwrap();
    let mut stmt = conn.prepare(
        "SELECT m.id FROM saved_media s JOIN media m ON m.id = s.media_id \
         WHERE s.user_id = ?1 AND s.kind = ?2 AND (m.owner_id = ?1 OR EXISTS (\
           SELECT 1 FROM messages msg JOIN chat_members cm ON cm.chat_id = msg.chat_id \
           WHERE cm.user_id = ?1 AND (msg.media_id = m.id OR msg.video_media_id = m.id))) \
         ORDER BY s.created_at DESC, m.id DESC",
    )?;
    let ids: Vec<i64> = stmt
        .query_map(params![auth.id, kind], |r| r.get(0))?
        .filter_map(Result::ok)
        .collect();
    let mut items = Vec::new();
    for mid in ids {
        let media = crate::repo::media_json(&conn, Some(mid))?;
        if !media.is_null() {
            items.push(media);
        }
    }
    Ok(Json(json!({ "media": items })))
}

pub async fn save_saved_media(
    State(state): State<AppState>,
    headers: HeaderMap,
    Path((kind, media_id)): Path<(String, i64)>,
) -> ApiResult<Json<Value>> {
    let kind = saved_media_kind(&kind)?;
    if media_id <= 0 {
        return Err(ApiError::bad_request("invalid media id"));
    }
    let conn = state.db.lock().unwrap();
    let auth = auth_user(&conn, &headers, &state.secret)?;
    let owner: Option<i64> = conn
        .query_row("SELECT owner_id FROM media WHERE id = ?1", params![media_id], |r| r.get(0))
        .ok();
    match owner {
        None => return Err(ApiError::not_found("media not found")),
        Some(owner) if owner != auth.id => {
            let shared: bool = conn.query_row(
                "SELECT EXISTS(SELECT 1 FROM messages msg JOIN chat_members cm ON cm.chat_id = msg.chat_id \
                 WHERE cm.user_id = ?1 AND (msg.media_id = ?2 OR msg.video_media_id = ?2))",
                params![auth.id, media_id], |r| r.get(0))?;
            if !shared { return Err(ApiError::forbidden("media is not accessible")); }
        }
        Some(_) => {}
    }
    conn.execute(
        "INSERT INTO saved_media (user_id, kind, media_id, created_at) VALUES (?1, ?2, ?3, ?4) \
         ON CONFLICT(user_id, kind, media_id) DO UPDATE SET created_at = excluded.created_at",
        params![auth.id, kind, media_id, now_ms()],
    )?;
    Ok(Json(json!({ "ok": true })))
}

pub async fn unsave_saved_media(
    State(state): State<AppState>,
    headers: HeaderMap,
    Path((kind, media_id)): Path<(String, i64)>,
) -> ApiResult<Json<Value>> {
    let kind = saved_media_kind(&kind)?;
    let conn = state.db.lock().unwrap();
    let auth = auth_user(&conn, &headers, &state.secret)?;
    conn.execute(
        "DELETE FROM saved_media WHERE user_id = ?1 AND kind = ?2 AND media_id = ?3",
        params![auth.id, kind, media_id],
    )?;
    Ok(Json(json!({ "ok": true })))
}

pub async fn clear_saved_media(
    State(state): State<AppState>,
    headers: HeaderMap,
    Path(kind): Path<String>,
) -> ApiResult<Json<Value>> {
    let kind = saved_media_kind(&kind)?;
    let conn = state.db.lock().unwrap();
    let auth = auth_user(&conn, &headers, &state.secret)?;
    conn.execute(
        "DELETE FROM saved_media WHERE user_id = ?1 AND kind = ?2",
        params![auth.id, kind],
    )?;
    Ok(Json(json!({ "ok": true })))
}
