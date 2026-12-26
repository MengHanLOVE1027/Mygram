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

use crate::auth::{auth_from_headers, issue_token, AuthUser};
use crate::error::{ApiError, ApiResult};
use crate::repo::{
    chat_json, fetch_user, media_json, member_ids, member_role, message_json, now_ms, user_json,
    write_audit_log,
};
use crate::AppState;

pub async fn health() -> Json<Value> {
    Json(json!({ "ok": true, "service": "mygram-server", "time": now_ms() }))
}

fn normalize_username_value(raw: &str) -> Result<String, ApiError> {
    let username = raw.trim().trim_start_matches('@').to_ascii_lowercase();
    if username.len() < 3 || username.len() > 32 || !username.chars().all(|c| c.is_ascii_alphanumeric() || c == '_') {
        return Err(ApiError::bad_request("username must be 3-32 chars: a-z, 0-9, _"));
    }
    Ok(username)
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
    let user = fetch_user(&conn, uid)?.ok_or_else(|| ApiError::internal("user disappeared"))?;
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
    let user = fetch_user(&conn, uid)?.ok_or_else(|| ApiError::internal("user disappeared"))?;
    crate::log::info("AUTH", format!("login ok uid={} username={}", uid, user.get("username").and_then(|v| v.as_str()).unwrap_or("-")));
    let token = issue_token(&state.secret, uid, auth_version);
    Ok(Json(json!({ "user": user, "token": token })))
}

#[derive(Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct ChangePasswordReq {
    pub old_password: String,
    pub new_password: String,
    pub vault: String,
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
    validate_vault_blob(&req.vault)?;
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
    tx.execute(
        "INSERT INTO e2ee_vault (user_id, blob, revision, updated_at) VALUES (?1, ?2, 1, ?3) \
         ON CONFLICT(user_id) DO UPDATE SET blob = excluded.blob, revision = e2ee_vault.revision + 1, updated_at = excluded.updated_at",
        params![auth.id, req.vault, now],
    )?;
    tx.execute(LEGACY_E2EE_KEYS_SQL, params![auth.id])?;
    let version: i64 = tx.query_row("SELECT auth_version FROM users WHERE id = ?1", params![auth.id], |r| r.get(0))?;
    let user = fetch_user(&tx, auth.id)?.ok_or_else(|| ApiError::not_found("user not found"))?;
    write_audit_log(&tx, Some(auth.id), "user.password_change", &auth.username);
    tx.commit()?;
    drop(conn);
    // Old sockets receive this event, then websocket close code 4001; they must not auto-reconnect with the old token.
    state.emit(vec![auth.id], json!({ "type": "session.revoked", "data": { "reason": "password_changed" } }));
    crate::log::info("AUTH", format!("password changed uid={}", auth.id));
    let token = issue_token(&state.secret, auth.id, version);
    Ok(Json(json!({ "user": user, "token": token })))
}

#[derive(Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct PutKeyReq {
    pub public_key: String,
}

/// Upload the client's device-bound E2EE public key (ECDH P-256, X.509 DER base64).
pub async fn put_public_key(
    State(state): State<AppState>,
    headers: HeaderMap,
    Json(req): Json<PutKeyReq>,
) -> ApiResult<Json<Value>> {
    let conn = state.db.lock().unwrap();
    let auth = auth_from_headers(&headers, &conn, &state.secret)?;
    let pk = req.public_key.trim();
    if pk.is_empty() || pk.len() > 512 || !pk.starts_with("ec1:") {
        return Err(ApiError::bad_request("invalid public key"));
    }
    if !pk[4..].chars().all(|c| c.is_ascii_alphanumeric() || c == '+' || c == '/' || c == '=' || c == '-' || c == '_') {
        return Err(ApiError::bad_request("invalid public key encoding"));
    }
    conn.execute("UPDATE users SET public_key = ?1 WHERE id = ?2", params![pk, auth.id])?;
    Ok(Json(json!({ "ok": true, "publicKey": pk })))
}

pub async fn get_me(State(state): State<AppState>, headers: HeaderMap) -> ApiResult<Json<Value>> {
    let conn = state.db.lock().unwrap();
    let auth = auth_from_headers(&headers, &conn, &state.secret)?;
    let user = fetch_user(&conn, auth.id)?.ok_or_else(|| ApiError::not_found("user not found"))?;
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
    let conn = state.db.lock().unwrap();
    let auth = auth_from_headers(&headers, &conn, &state.secret)?;
    if let Some(raw) = req.username.as_deref() {
        let username = normalize_username_value(raw)?;
        let taken: Option<i64> = conn
            .query_row(
                "SELECT id FROM users WHERE username = ?1 COLLATE NOCASE AND id <> ?2",
                params![username, auth.id],
                |r| r.get(0),
            )
            .optional()?;
        if taken.is_some() {
            return Err(ApiError::conflict("username already taken"));
        }
        conn.execute("UPDATE users SET username = ?1 WHERE id = ?2", params![username, auth.id])?;
    }
    if let Some(name) = req.display_name.as_deref() {
        let name = name.trim();
        if name.len() > 64 {
            return Err(ApiError::bad_request("displayName too long"));
        }
        let current_username: String = conn
            .query_row("SELECT username FROM users WHERE id = ?1", params![auth.id], |r| r.get(0))
            .unwrap_or_else(|_| auth.username.clone());
        let final_name = if name.is_empty() { current_username } else { name.to_string() };
        conn.execute("UPDATE users SET display_name = ?1 WHERE id = ?2", params![final_name, auth.id])?;
    }
    if let Some(bio) = req.bio.as_deref() {
        if bio.len() > 255 {
            return Err(ApiError::bad_request("bio too long"));
        }
        conn.execute("UPDATE users SET bio = ?1 WHERE id = ?2", params![bio.trim(), auth.id])?;
    }
    if let Some(media_id) = req.avatar_media_id {
        if media_id <= 0 {
            conn.execute("UPDATE users SET avatar_media_id = NULL WHERE id = ?1", params![auth.id])?;
        } else {
            let exists: Option<i64> = conn
                .query_row("SELECT id FROM media WHERE id = ?1", params![media_id], |r| r.get(0))
                .optional()?;
            if exists.is_none() {
                return Err(ApiError::not_found("media not found"));
            }
            conn.execute("UPDATE users SET avatar_media_id = ?1 WHERE id = ?2", params![media_id, auth.id])?;
        }
    }
    if let Some(raw) = req.email.as_deref() {
        let email = normalize_email_value(raw)?;
        if let Some(ref value) = email {
            let dup: Option<i64> = conn
                .query_row(
                    "SELECT id FROM users WHERE lower(email) = ?1 AND id <> ?2",
                    params![value, auth.id],
                    |r| r.get(0),
                )
                .optional()?;
            if dup.is_some() {
                return Err(ApiError::conflict("email already registered"));
            }
            conn.execute("UPDATE users SET email = ?1 WHERE id = ?2", params![value, auth.id])?;
        } else {
            conn.execute("UPDATE users SET email = NULL WHERE id = ?1", params![auth.id])?;
        }
    }
    if let Some(raw) = req.phone.as_deref() {
        let phone = normalize_phone_value(raw)?;
        if let Some(ref value) = phone {
            let dup: Option<i64> = conn
                .query_row(
                    "SELECT id FROM users WHERE phone = ?1 AND id <> ?2",
                    params![value, auth.id],
                    |r| r.get(0),
                )
                .optional()?;
            if dup.is_some() {
                return Err(ApiError::conflict("phone already registered"));
            }
            conn.execute("UPDATE users SET phone = ?1 WHERE id = ?2", params![value, auth.id])?;
        } else {
            conn.execute("UPDATE users SET phone = NULL WHERE id = ?1", params![auth.id])?;
        }
    }
    if let Some(raw) = req.birthday.as_deref() {
        let birthday = normalize_birthday_value(raw)?;
        if let Some(ref value) = birthday {
            conn.execute("UPDATE users SET birthday = ?1 WHERE id = ?2", params![value, auth.id])?;
        } else {
            conn.execute("UPDATE users SET birthday = NULL WHERE id = ?1", params![auth.id])?;
        }
    }
    let user = fetch_user(&conn, auth.id)?.ok_or_else(|| ApiError::not_found("user not found"))?;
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
    let pattern = format!("%{}%", q.replace('%', "").replace('_', ""));
    let mut stmt = conn.prepare(
        "SELECT * FROM users WHERE username LIKE ?1 OR display_name LIKE ?1 ORDER BY username LIMIT 30",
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
    if role.is_none() && !(kind == "channel" && username.as_deref().unwrap_or("").len() > 0) {
        return Err(ApiError::forbidden("not a member of this chat"));
    }
    let chat = chat_json(&conn, id, auth.id)?.ok_or_else(|| ApiError::not_found("chat not found"))?;
    let mut stmt = conn.prepare(
        "SELECT u.*, cm.role AS member_role, cm.joined_at AS member_joined_at, cm.last_read_id AS member_last_read_id \
         FROM chat_members cm JOIN users u ON u.id = cm.user_id WHERE cm.chat_id = ?1 ORDER BY cm.joined_at",
    )?;
    let members: Vec<Value> = stmt
        .query_map(params![id], |r| {
            let user = user_json(r)?;
            Ok(json!({
                "user": user,
                "role": r.get::<_, String>("member_role")?,
                "joinedAt": r.get::<_, i64>("member_joined_at")?,
                "lastReadId": r.get::<_, i64>("member_last_read_id")?
            }))
        })?
        .filter_map(|x| x.ok())
        .collect();
    Ok(Json(json!({ "chat": chat, "members": members })))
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
        "INSERT INTO chats (kind, title, username, about, owner_id, created_at, updated_at) VALUES (?1, ?2, ?3, ?4, ?5, ?6, ?6)",
        params![kind, title, username, about, auth.id, now],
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
    let role = member_role(&conn, id, auth.id)?.ok_or_else(|| ApiError::forbidden("not a member"))?;
    if role != "owner" && role != "admin" {
        return Err(ApiError::forbidden("only owner/admin can add members"));
    }
    let now = now_ms();
    let mut added = Vec::new();
    for uid in req.user_ids {
        if fetch_user(&conn, uid)?.is_none() {
            continue;
        }
        let changed = conn.execute(
            "INSERT OR IGNORE INTO chat_members (chat_id, user_id, role, joined_at) VALUES (?1, ?2, 'member', ?3)",
            params![id, uid, now],
        )?;
        if changed > 0 {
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
    if uid != auth.id && my_role != "owner" && my_role != "admin" {
        return Err(ApiError::forbidden("only owner/admin can remove other members"));
    }
    if uid == auth.id && my_role == "owner" {
        return Err(ApiError::bad_request("owner cannot leave before transferring ownership"));
    }
    let old_members = member_ids(&conn, id)?;
    conn.execute("DELETE FROM chat_members WHERE chat_id = ?1 AND user_id = ?2", params![id, uid])?;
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
    let cid: Option<i64> = conn
        .query_row(
            "SELECT id FROM chats WHERE kind = 'channel' AND username = ?1",
            params![username],
            |r| r.get(0),
        )
        .optional()?;
    let Some(cid) = cid else { return Err(ApiError::not_found("channel not found")); };
    conn.execute(
        "INSERT OR IGNORE INTO chat_members (chat_id, user_id, role, joined_at) VALUES (?1, ?2, 'member', ?3)",
        params![cid, auth.id, now_ms()],
    )?;
    let all = member_ids(&conn, cid)?;
    let chat = chat_json(&conn, cid, auth.id)?;
    if let Some(ref c) = chat {
        state.emit(vec![auth.id], json!({ "type": "chat.new", "data": { "chat": c } }));
        state.emit(all, json!({ "type": "member.update", "data": { "chatId": cid } }));
    }
    Ok(Json(json!({ "ok": true, "chatId": cid, "chat": chat })))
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
    let role = member_role(&conn, id, auth.id)?.ok_or_else(|| ApiError::forbidden("not a member"))?;
    if role != "owner" && role != "admin" {
        return Err(ApiError::forbidden("only owner/admin can edit chat info"));
    }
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
    write_audit_log(&conn, Some(auth.id), "chat.update", &format!("{kind}:{id}:{title}"));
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
    if my_role != "owner" {
        return Err(ApiError::forbidden("only owner can manage admins"));
    }
    let target_role = member_role(&conn, id, uid)?.ok_or_else(|| ApiError::not_found("member not found"))?;
    if target_role == "owner" || uid == auth.id {
        return Err(ApiError::bad_request("owner role cannot be changed"));
    }
    let make_admin = req.admin.unwrap_or_else(|| req.role.as_deref() == Some("admin"));
    let new_role = if make_admin { "admin" } else { "member" };
    conn.execute(
        "UPDATE chat_members SET role = ?1 WHERE chat_id = ?2 AND user_id = ?3",
        params![new_role, id, uid],
    )?;
    write_audit_log(&conn, Some(auth.id), "chat.admin", &format!("{id}:{uid}:{new_role}"));
    let all = member_ids(&conn, id)?;
    state.emit(all, json!({ "type": "member.update", "data": { "chatId": id, "admin": uid, "role": new_role } }));
    Ok(Json(json!({ "ok": true, "role": new_role })))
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
        if let Some(c) = chat_json(&conn, cid, auth.id)? {
            chats.push(c);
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
    let members = member_ids(&conn, id)?;
    state.emit(
        members,
        json!({ "type": "read.update", "data": { "chatId": id, "userId": auth.id, "lastReadId": target } }),
    );
    Ok(Json(json!({ "ok": true, "lastReadId": target })))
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
    member_role(&conn, id, auth.id)?.ok_or_else(|| ApiError::forbidden("not a member"))?;
    let limit = q.limit.unwrap_or(50).clamp(1, 100);
    let _ = conn.execute("DELETE FROM messages WHERE expires_at IS NOT NULL AND expires_at <= ?1", params![now_ms()]);
    let total: i64 = conn.query_row(
        "SELECT COUNT(*) FROM messages WHERE chat_id = ?1 AND deleted_at IS NULL",
        params![id],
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
                "SELECT COUNT(*) FROM messages WHERE chat_id = ?1 AND deleted_at IS NULL AND id >= ?2",
                params![id, offset_id],
                |r| r.get(0),
            )?
        } else {
            0
        };
        let skip = (base + add_offset).max(0);
        let mut stmt = conn.prepare(
            "SELECT id FROM messages WHERE chat_id = ?1 AND deleted_at IS NULL ORDER BY id DESC LIMIT ?2 OFFSET ?3",
        )?;
        let ids: Vec<i64> = stmt
            .query_map(params![id, limit + 1, skip], |r| r.get(0))?
            .filter_map(|x| x.ok())
            .collect();
        has_more = ids.len() as i64 > limit;
        take = ids.into_iter().take(limit as usize).collect();
    } else {
        let before = q.before_id.unwrap_or(i64::MAX);
        let mut stmt = conn.prepare(
            "SELECT id FROM messages WHERE chat_id = ?1 AND deleted_at IS NULL AND id < ?2 ORDER BY id DESC LIMIT ?3",
        )?;
        let ids: Vec<i64> = stmt
            .query_map(params![id, before, limit + 1], |r| r.get(0))?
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
}

pub async fn send_message(
    State(state): State<AppState>,
    headers: HeaderMap,
    Path(id): Path<i64>,
    Json(req): Json<SendMessageReq>,
) -> ApiResult<(StatusCode, Json<Value>)> {
    let conn = state.db.lock().unwrap();
    let auth = auth_from_headers(&headers, &conn, &state.secret)?;
    let role = member_role(&conn, id, auth.id)?.ok_or_else(|| ApiError::forbidden("not a member"))?;
    let kind: String = conn.query_row("SELECT kind FROM chats WHERE id = ?1", params![id], |r| r.get(0))?;
    if kind == "channel" && role != "owner" && role != "admin" {
        return Err(ApiError::forbidden("only channel admins can post"));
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
    if let Some(mid) = req.reply_to_id {
        let exists: Option<i64> = conn
            .query_row("SELECT id FROM messages WHERE id = ?1 AND chat_id = ?2", params![mid, id], |r| r.get(0))
            .optional()?;
        if exists.is_none() {
            return Err(ApiError::bad_request("replyToId not found in this chat"));
        }
    }
    if let Some(mid) = req.media_id {
        let exists: Option<i64> = conn.query_row("SELECT id FROM media WHERE id = ?1", params![mid], |r| r.get(0)).optional()?;
        if exists.is_none() {
            return Err(ApiError::bad_request("mediaId not found"));
        }
    }
    if let Some(mid) = req.video_media_id {
        let exists: Option<i64> = conn.query_row("SELECT id FROM media WHERE id = ?1", params![mid], |r| r.get(0)).optional()?;
        if exists.is_none() {
            return Err(ApiError::bad_request("videoMediaId not found"));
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
    let now = now_ms();
    let chat_ttl: i64 = conn.query_row("SELECT ttl_period FROM chats WHERE id = ?1", params![id], |r| r.get(0)).unwrap_or(0);
    let ttl_seconds = req.ttl_seconds.unwrap_or(0).max(0);
    let effective_ttl = if ttl_seconds > 0 { ttl_seconds } else { chat_ttl.max(0) };
    let expires_at: Option<i64> = if effective_ttl > 0 { Some(now + effective_ttl * 1000) } else { None };
    conn.execute(
        "INSERT INTO messages (chat_id, sender_id, type, text, media_id, video_media_id, reply_to_id, grouped_id, client_msg_id, created_at, ttl_seconds, expires_at) \
         VALUES (?1, ?2, ?3, ?4, ?5, ?6, ?7, ?8, ?9, ?10, ?11, ?12)",
        params![id, auth.id, msg_type, text, req.media_id, req.video_media_id, req.reply_to_id, req.grouped_id, req.client_msg_id, now, effective_ttl, expires_at],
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
    conn.execute("UPDATE chats SET updated_at = ?1 WHERE id = ?2", params![now, id])?;
    let msg = message_json(&conn, mid, false)?.ok_or_else(|| ApiError::internal("message disappeared"))?;
    let members = member_ids(&conn, id)?;
    let payload = json!({ "type": "message.new", "data": { "chatId": id, "message": msg } });
    state.emit(members.clone(), payload);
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
    member_role(&conn, id, auth.id)?.ok_or_else(|| ApiError::forbidden("not a member"))?;
    let period = req.period.clamp(0, 366 * 24 * 3600);
    conn.execute("UPDATE chats SET ttl_period = ?1, updated_at = ?2 WHERE id = ?3", params![period, now_ms(), id])?;
    let chat = chat_json(&conn, id, auth.id)?.ok_or_else(|| ApiError::not_found("chat not found"))?;
    Ok(Json(chat))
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
    if member_role(&conn, chat_id, auth.id)?.is_none() {
        return Err(ApiError::forbidden("not a member"));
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
    let row: Option<(i64, i64, Option<i64>, i64)> = conn
        .query_row(
            "SELECT chat_id, sender_id, deleted_at, version FROM messages WHERE id = ?1",
            params![mid],
            |r| Ok((r.get(0)?, r.get(1)?, r.get(2)?, r.get(3)?)),
        )
        .optional()?;
    let Some((chat_id, sender_id, deleted_at, version)) = row else {
        return Err(ApiError::not_found("message not found"));
    };
    if deleted_at.is_some() {
        return Err(ApiError::bad_request("message was deleted"));
    }
    if sender_id != auth.id {
        return Err(ApiError::forbidden("only the sender can edit"));
    }
    let text = req.text;
    if text.trim().is_empty() || text.len() > 100_000 {
        return Err(ApiError::bad_request("invalid text"));
    }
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
    let members = member_ids(&conn, chat_id)?;
    state.emit(members, json!({ "type": "message.edit", "data": { "chatId": chat_id, "message": msg } }));
    Ok(Json(msg))
}

pub async fn delete_message(
    State(state): State<AppState>,
    headers: HeaderMap,
    Path(mid): Path<i64>,
) -> ApiResult<Json<Value>> {
    let conn = state.db.lock().unwrap();
    let auth = auth_from_headers(&headers, &conn, &state.secret)?;
    let row: Option<(i64, i64, Option<i64>)> = conn
        .query_row(
            "SELECT chat_id, sender_id, deleted_at FROM messages WHERE id = ?1",
            params![mid],
            |r| Ok((r.get(0)?, r.get(1)?, r.get(2)?)),
        )
        .optional()?;
    let Some((chat_id, sender_id, deleted_at)) = row else {
        return Err(ApiError::not_found("message not found"));
    };
    if deleted_at.is_some() {
        return Ok(Json(json!({ "ok": true })));
    }
    let role = member_role(&conn, chat_id, auth.id)?.ok_or_else(|| ApiError::forbidden("not a member"))?;
    if sender_id != auth.id && role != "owner" && role != "admin" {
        return Err(ApiError::forbidden("cannot delete this message"));
    }
    let keep: i64 = conn.query_row("SELECT delete_keep_original FROM audit_settings WHERE id = 1", [], |r| r.get(0))?;
    let now = now_ms();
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
    write_audit_log(&conn, Some(auth.id), "message.delete", &format!("chat:{chat_id} msg:{mid} keep:{keep}"));
    let members = member_ids(&conn, chat_id)?;
    state.emit(
        members,
        json!({ "type": "message.delete", "data": { "chatId": chat_id, "messageId": mid, "deletedBy": auth.id, "deletedAt": now } }),
    );
    Ok(Json(json!({ "ok": true, "messageId": mid, "deletedAt": now })))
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
    Path(id): Path<i64>,
) -> ApiResult<Response> {
    let (filename, mime, path): (String, String, String) = {
        let conn = state.db.lock().unwrap();
        conn.query_row(
            "SELECT filename, mime, path FROM media WHERE id = ?1",
            params![id],
            |r| Ok((r.get(0)?, r.get(1)?, r.get(2)?)),
        )
        .optional()?
        .ok_or_else(|| ApiError::not_found("media not found"))?
    };
    let data = std::fs::read(&path).map_err(|_| ApiError::not_found("media file missing"))?;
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
    let row: Option<(i64, Option<i64>)> = conn
        .query_row(
            "SELECT chat_id, deleted_at FROM messages WHERE id = ?1",
            params![mid],
            |r| Ok((r.get(0)?, r.get(1)?)),
        )
        .optional()?;
    let Some((chat_id, deleted_at)) = row else {
        return Err(ApiError::not_found("message not found"));
    };
    if deleted_at.is_some() {
        return Err(ApiError::bad_request("message was deleted"));
    }
    member_role(&conn, chat_id, auth.id)?.ok_or_else(|| ApiError::forbidden("not a member"))?;
    let reaction = req.reaction.unwrap_or_default().trim().to_string();
    if reaction.chars().count() > 32 {
        return Err(ApiError::bad_request("reaction too long"));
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
    let row: Option<(i64, Option<i64>)> = conn
        .query_row(
            "SELECT chat_id, deleted_at FROM messages WHERE id = ?1",
            params![mid],
            |r| Ok((r.get(0)?, r.get(1)?)),
        )
        .optional()?;
    let Some((chat_id, deleted_at)) = row else {
        return Err(ApiError::not_found("message not found"));
    };
    if deleted_at.is_some() {
        return Err(ApiError::bad_request("message was deleted"));
    }
    let role = member_role(&conn, chat_id, auth.id)?.ok_or_else(|| ApiError::forbidden("not a member"))?;
    let kind: String = conn.query_row("SELECT kind FROM chats WHERE id = ?1", params![chat_id], |r| r.get(0))?;
    if kind != "dm" && role != "owner" && role != "admin" {
        return Err(ApiError::forbidden("only owner/admin can pin messages"));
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
    let members = member_ids(&conn, chat_id)?;
    state.emit(
        members,
        json!({ "type": "message.pin", "data": { "chatId": chat_id, "messageId": mid, "pinned": req.pinned, "message": msg } }),
    );
    Ok(Json(msg))
}
