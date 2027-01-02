use std::collections::HashMap;

use argon2::password_hash::rand_core::OsRng;
use argon2::password_hash::{PasswordHasher, SaltString};
use argon2::Argon2;
use axum::extract::{Path, Query, State};
use axum::http::HeaderMap;
use axum::Json;
use rusqlite::types::Value as SqlValue;
use rusqlite::{params, params_from_iter, Connection, OptionalExtension};
use serde::Deserialize;
use serde_json::{json, Value};

use crate::auth::{auth_from_headers, require_admin, require_super_admin, AuthUser};
use crate::error::{ApiError, ApiResult};
use crate::repo::{
    audit_config_json, chat_json, fetch_user, member_ids, now_ms, user_json, user_json_full, write_audit_log,
};
use crate::AppState;

fn auth(state: &AppState, headers: &HeaderMap, conn: &Connection) -> ApiResult<AuthUser> {
    auth_from_headers(headers, conn, &state.secret)
}

fn admin_json_row(_conn: &Connection, row: &rusqlite::Row<'_>) -> rusqlite::Result<Value> {
    let mut out = user_json_full(row)?;
    let id: i64 = row.get("id")?;
    out["isBanned"] = json!(row.get::<_, i64>("is_banned").unwrap_or(0) != 0);
    out["lastLoginAt"] = json!(row.get::<_, Option<i64>>("last_login_at").unwrap_or(None));
    out["chatCount"] = json!(row.get::<_, i64>("chat_count").unwrap_or(0));
    out["messageCount"] = json!(row.get::<_, i64>("message_count").unwrap_or(0));
    out["mediaCount"] = json!(row.get::<_, i64>("media_count").unwrap_or(0));
    let _ = id;
    Ok(out)
}

const USER_SELECT: &str = "SELECT u.*, \
    (SELECT COUNT(*) FROM chat_members cm WHERE cm.user_id = u.id) AS chat_count, \
    (SELECT COUNT(*) FROM messages m WHERE m.sender_id = u.id AND m.deleted_at IS NULL) AS message_count, \
    (SELECT COUNT(*) FROM media md WHERE md.owner_id = u.id) AS media_count \
    FROM users u";

pub async fn admin_users(
    State(state): State<AppState>,
    headers: HeaderMap,
    Query(q): Query<HashMap<String, String>>,
) -> ApiResult<Json<Value>> {
    let conn = state.db.lock().unwrap();
    let auth = auth(&state, &headers, &conn)?;
    require_admin(&auth)?;
    let query = q.get("q").map(|s| s.trim().to_ascii_lowercase()).unwrap_or_default();
    let like = format!("%{}%", query);
    let sql = format!(
        "{} WHERE (?1 = '' OR lower(u.username) LIKE ?2 OR lower(u.display_name) LIKE ?2 OR CAST(u.id AS TEXT) = ?1) ORDER BY u.id",
        USER_SELECT
    );
    let mut stmt = conn.prepare(&sql)?;
    let users: Vec<Value> = stmt
        .query_map(params![query, like], |r| admin_json_row(&conn, r))?
        .filter_map(|x| x.ok())
        .collect();
    Ok(Json(json!({ "users": users })))
}

#[derive(Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct PatchUserReq {
    pub is_admin: Option<bool>,
    pub is_super_admin: Option<bool>,
    pub is_banned: Option<bool>,
    pub display_name: Option<String>,
    pub password: Option<String>,
}

pub async fn patch_admin_user(
    State(state): State<AppState>,
    headers: HeaderMap,
    Path(uid): Path<i64>,
    Json(req): Json<PatchUserReq>,
) -> ApiResult<Json<Value>> {
    let conn = state.db.lock().unwrap();
    let auth = auth(&state, &headers, &conn)?;
    require_super_admin(&auth)?;
    let row: Option<(i64, String, i64, i64, i64, String)> = conn
        .query_row(
            "SELECT id, username, is_admin, is_super_admin, is_banned, password_hash FROM users WHERE id = ?1",
            params![uid],
            |r| Ok((r.get(0)?, r.get(1)?, r.get(2)?, r.get(3)?, r.get(4)?, r.get(5)?)),
        )
        .optional()?;
    let Some((_, username, old_admin, old_super, old_banned, old_hash)) = row else {
        return Err(ApiError::not_found("user not found"));
    };
    let super_count: i64 = conn.query_row("SELECT COUNT(*) FROM users WHERE is_super_admin != 0 AND is_banned = 0", [], |r| r.get(0))?;
    let mut new_admin = req.is_admin.unwrap_or(old_admin != 0);
    let mut new_super = req.is_super_admin.unwrap_or(old_super != 0);
    let new_banned = req.is_banned.unwrap_or(old_banned != 0);
    if req.is_admin == Some(false) && req.is_super_admin.is_none() {
        new_super = false;
    }
    if new_super {
        new_admin = true;
    }
    if uid == auth.id && new_banned {
        return Err(ApiError::bad_request("you cannot disable your own account"));
    }
    if old_super != 0 && !new_super && super_count <= 1 {
        return Err(ApiError::bad_request("at least one active super administrator is required"));
    }
    if old_super != 0 && new_banned && super_count <= 1 {
        return Err(ApiError::bad_request("at least one active super administrator is required"));
    }
    let display_name = match req.display_name {
        Some(v) => {
            let t = v.trim().to_string();
            if t.is_empty() || t.chars().count() > 64 {
                return Err(ApiError::bad_request("displayName must be 1-64 chars"));
            }
            t
        }
        None => conn.query_row("SELECT display_name FROM users WHERE id = ?1", params![uid], |r| r.get(0))?,
    };
    let password_changed = req.password.as_deref().map(|p| !p.is_empty()).unwrap_or(false);
    let password_hash = match req.password {
        Some(p) if !p.is_empty() => {
            if p.len() < 6 {
                return Err(ApiError::bad_request("password must be at least 6 characters"));
            }
            let salt = SaltString::generate(&mut OsRng);
            Argon2::default()
                .hash_password(p.as_bytes(), &salt)
                .map_err(|_| ApiError::internal("password hashing failed"))?
                .to_string()
        }
        _ => old_hash,
    };
    let revoke_sessions = new_banned || password_changed;
    conn.execute(
        "UPDATE users SET is_admin = ?1, is_super_admin = ?2, is_banned = ?3, display_name = ?4, password_hash = ?5, auth_version = auth_version + ?6 WHERE id = ?7",
        params![new_admin as i64, new_super as i64, new_banned as i64, display_name, password_hash, revoke_sessions as i64, uid],
    )?;
    write_audit_log(
        &conn,
        Some(auth.id),
        "user.update",
        &json!({
            "userId": uid,
            "username": username,
            "isAdmin": new_admin,
            "isSuperAdmin": new_super,
            "isBanned": new_banned,
            "passwordChanged": password_changed
        })
        .to_string(),
    );
    let mut stmt = conn.prepare(&format!("{} WHERE u.id = ?1", USER_SELECT))?;
    let user = stmt
        .query_row(params![uid], |r| admin_json_row(&conn, r))
        .optional()?
        .ok_or_else(|| ApiError::not_found("user not found"))?;
    drop(stmt);
    if revoke_sessions {
        let reason = if new_banned { "account_disabled" } else { "password_changed" };
        state.emit(vec![uid], json!({ "type": "session.revoked", "data": { "reason": reason } }));
    }
    Ok(Json(json!({ "user": user })))
}

fn require_audit_scope(conn: &Connection, kind: &str) -> ApiResult<()> {
    let config = audit_config_json(conn)?;
    if kind == "dm" && !config["adminViewDm"].as_bool().unwrap_or(true) {
        return Err(ApiError::forbidden("admin view of direct messages is disabled"));
    }
    if (kind == "group" || kind == "channel") && !config["adminViewGroupChats"].as_bool().unwrap_or(true) {
        return Err(ApiError::forbidden("admin view of groups/channels is disabled"));
    }
    Ok(())
}

fn chat_list(
    conn: &Connection,
    auth: &AuthUser,
    kind_filter: Option<&str>,
    query: &str,
    limit: i64,
    offset: i64,
) -> ApiResult<(Vec<Value>, i64)> {
    let config = audit_config_json(conn)?;
    let view_dm = config["adminViewDm"].as_bool().unwrap_or(true);
    let view_group = config["adminViewGroupChats"].as_bool().unwrap_or(true);
    let mut clauses = vec!["1 = 1".to_string()];
    let mut args: Vec<SqlValue> = Vec::new();
    let kind = kind_filter.unwrap_or("").trim().to_ascii_lowercase();
    if kind == "dm" || kind == "group" || kind == "channel" {
        clauses.push("c.kind = ?".into());
        args.push(SqlValue::Text(kind));
    }
    if !query.trim().is_empty() {
        let like = format!("%{}%", query.trim().to_ascii_lowercase());
        clauses.push(
            "(lower(c.title) LIKE ? OR lower(COALESCE(c.username, '')) LIKE ? OR CAST(c.id AS TEXT) = ? OR EXISTS (SELECT 1 FROM chat_members cm JOIN users u ON u.id = cm.user_id WHERE cm.chat_id = c.id AND (lower(u.username) LIKE ? OR lower(u.display_name) LIKE ?)))".into(),
        );
        for _ in 0..4 {
            args.push(SqlValue::Text(like.clone()));
        }
        args.push(SqlValue::Text(query.trim().to_string()));
    }
    if !view_dm {
        clauses.push("c.kind != 'dm'".into());
    }
    if !view_group {
        clauses.push("c.kind NOT IN ('group','channel')".into());
    }
    let where_sql = clauses.join(" AND ");
    let total: i64 = conn.query_row(
        &format!("SELECT COUNT(*) FROM chats c WHERE {}", where_sql),
        params_from_iter(args.iter()),
        |r| r.get(0),
    )?;
    let mut stmt = conn.prepare(&format!(
        "SELECT c.id FROM chats c WHERE {} ORDER BY c.updated_at DESC, c.id DESC LIMIT ? OFFSET ?",
        where_sql
    ))?;
    let mut query_args = args.clone();
    query_args.push(SqlValue::Integer(limit.clamp(1, 200)));
    query_args.push(SqlValue::Integer(offset.max(0)));
    let ids: Vec<i64> = stmt
        .query_map(params_from_iter(query_args.iter()), |r| r.get(0))?
        .filter_map(|x| x.ok())
        .collect();
    let mut chats = Vec::new();
    for cid in ids {
        let Some(mut chat) = chat_json(conn, cid, auth.id)? else { continue; };
        let total_msgs: i64 = conn.query_row("SELECT COUNT(*) FROM messages WHERE chat_id = ?1", params![cid], |r| r.get(0))?;
        let deleted: i64 = conn.query_row(
            "SELECT COUNT(*) FROM messages WHERE chat_id = ?1 AND deleted_at IS NOT NULL",
            params![cid],
            |r| r.get(0),
        )?;
        let media_count: i64 = conn.query_row(
            "SELECT COUNT(*) FROM messages WHERE chat_id = ?1 AND media_id IS NOT NULL",
            params![cid],
            |r| r.get(0),
        )?;
        chat["messageCount"] = json!(total_msgs);
        chat["deletedCount"] = json!(deleted);
        chat["mediaCount"] = json!(media_count);
        if let Some(owner_id) = chat.get("ownerId").and_then(|v| v.as_i64()) {
            chat["owner"] = fetch_user(conn, owner_id)?.map(|u| json!({
                "id": u["id"], "username": u["username"], "displayName": u["displayName"]
            })).unwrap_or(Value::Null);
        }
        let mut mstmt = conn.prepare(
            "SELECT u.id, u.username, u.display_name, cm.role FROM chat_members cm JOIN users u ON u.id = cm.user_id \
             WHERE cm.chat_id = ?1 ORDER BY CASE cm.role WHEN 'owner' THEN 0 WHEN 'admin' THEN 1 ELSE 2 END, u.id LIMIT 5",
        )?;
        let members: Vec<Value> = mstmt
            .query_map(params![cid], |r| {
                let username: String = r.get(1)?;
                let display: String = r.get(2)?;
                Ok(json!({
                    "id": r.get::<_, i64>(0)?,
                    "username": username,
                    "displayName": if display.is_empty() { r.get::<_, String>(1)? } else { display },
                    "role": r.get::<_, String>(3)?
                }))
            })?
            .filter_map(|x| x.ok())
            .collect();
        chat["memberPreview"] = json!(members);
        chats.push(chat);
    }
    Ok((chats, total))
}

#[derive(Deserialize)]
pub struct ListQuery {
    pub kind: Option<String>,
    pub q: Option<String>,
    pub limit: Option<i64>,
    pub offset: Option<i64>,
}

pub async fn admin_chats(
    State(state): State<AppState>,
    headers: HeaderMap,
    Query(q): Query<ListQuery>,
) -> ApiResult<Json<Value>> {
    let conn = state.db.lock().unwrap();
    let auth = auth(&state, &headers, &conn)?;
    require_admin(&auth)?;
    let limit = q.limit.unwrap_or(50).clamp(1, 200);
    let offset = q.offset.unwrap_or(0).max(0);
    let query = q.q.unwrap_or_default();
    let (chats, total) = chat_list(&conn, &auth, q.kind.as_deref(), &query, limit, offset)?;
    Ok(Json(json!({
        "chats": chats,
        "total": total,
        "limit": limit,
        "offset": offset,
        "config": audit_config_json(&conn)?
    })))
}

pub async fn admin_chat_detail(
    State(state): State<AppState>,
    headers: HeaderMap,
    Path(id): Path<i64>,
) -> ApiResult<Json<Value>> {
    let conn = state.db.lock().unwrap();
    let auth = auth(&state, &headers, &conn)?;
    require_admin(&auth)?;
    let kind: Option<String> = conn
        .query_row("SELECT kind FROM chats WHERE id = ?1", params![id], |r| r.get(0))
        .optional()?;
    let Some(kind) = kind else { return Err(ApiError::not_found("chat not found")); };
    require_audit_scope(&conn, &kind)?;
    let Some(mut chat) = chat_json(&conn, id, auth.id)? else {
        return Err(ApiError::not_found("chat not found"));
    };
    let mut stmt = conn.prepare(
        "SELECT u.*, cm.role, cm.joined_at, cm.last_read_id, cm.last_read_at \
         FROM chat_members cm JOIN users u ON u.id = cm.user_id WHERE cm.chat_id = ?1 \
         ORDER BY CASE cm.role WHEN 'owner' THEN 0 WHEN 'admin' THEN 1 ELSE 2 END, u.id",
    )?;
    let members: Vec<Value> = stmt
        .query_map(params![id], |r| {
            let mut u = user_json(r)?;
            u["isBanned"] = json!(r.get::<_, i64>("is_banned").unwrap_or(0) != 0);
            Ok(json!({
                "user": u,
                "role": r.get::<_, String>("role")?,
                "joinedAt": r.get::<_, i64>("joined_at")?,
                "lastReadId": r.get::<_, i64>("last_read_id")?,
                "lastReadAt": r.get::<_, i64>("last_read_at").unwrap_or(0)
            }))
        })?
        .filter_map(|x| x.ok())
        .collect();
    chat["members"] = json!(members);
    chat["messageCount"] = json!(conn.query_row("SELECT COUNT(*) FROM messages WHERE chat_id = ?1", params![id], |r| r.get::<_, i64>(0))?);
    chat["deletedCount"] = json!(conn.query_row(
        "SELECT COUNT(*) FROM messages WHERE chat_id = ?1 AND deleted_at IS NOT NULL",
        params![id],
        |r| r.get::<_, i64>(0)
    )?);
    Ok(Json(json!({ "chat": chat, "config": audit_config_json(&conn)? })))
}

#[derive(Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct AdminPatchChatReq {
    pub title: Option<String>,
    pub about: Option<String>,
    pub username: Option<String>,
    pub ttl_period: Option<i64>,
}

pub async fn patch_admin_chat(
    State(state): State<AppState>,
    headers: HeaderMap,
    Path(id): Path<i64>,
    Json(req): Json<AdminPatchChatReq>,
) -> ApiResult<Json<Value>> {
    let conn = state.db.lock().unwrap();
    let auth = auth(&state, &headers, &conn)?;
    require_super_admin(&auth)?;
    let row: Option<(String, String, String, Option<String>, i64)> = conn
        .query_row(
            "SELECT kind, title, about, username, ttl_period FROM chats WHERE id = ?1",
            params![id],
            |r| Ok((r.get(0)?, r.get(1)?, r.get(2)?, r.get(3)?, r.get(4)?)),
        )
        .optional()?;
    let Some((kind, old_title, old_about, old_username, old_ttl)) = row else {
        return Err(ApiError::not_found("chat not found"));
    };
    if kind == "dm" {
        return Err(ApiError::bad_request("direct messages cannot be edited"));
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
            } else if trimmed.len() < 3 || trimmed.len() > 32 || !trimmed.chars().all(|c| c.is_ascii_alphanumeric() || c == '_') {
                return Err(ApiError::bad_request("username must be 3-32 chars: a-z, 0-9, _"));
            } else {
                Some(trimmed)
            }
        }
        None => old_username,
    };
    let ttl = req.ttl_period.unwrap_or(old_ttl).clamp(0, 366 * 24 * 3600);
    conn.execute(
        "UPDATE chats SET title = ?1, about = ?2, username = ?3, ttl_period = ?4, updated_at = ?5 WHERE id = ?6",
        params![title, about, username, ttl, now_ms(), id],
    )
    .map_err(|e| {
        if e.to_string().contains("UNIQUE") {
            ApiError::conflict("channel username already taken")
        } else {
            ApiError::from(e)
        }
    })?;
    write_audit_log(&conn, Some(auth.id), "admin.chat.update", &format!("{kind}:{id}:{title}"));
    let members = member_ids(&conn, id)?;
    for uid in &members {
        if let Some(c) = chat_json(&conn, id, *uid)? {
            state.emit(vec![*uid], json!({ "type": "chat.update", "data": { "chat": c } }));
        }
    }
    let chat = chat_json(&conn, id, auth.id)?.ok_or_else(|| ApiError::internal("chat disappeared"))?;
    Ok(Json(json!({ "chat": chat })))
}

pub async fn delete_admin_chat(
    State(state): State<AppState>,
    headers: HeaderMap,
    Path(id): Path<i64>,
) -> ApiResult<Json<Value>> {
    let conn = state.db.lock().unwrap();
    let auth = auth(&state, &headers, &conn)?;
    require_super_admin(&auth)?;
    let kind: Option<String> = conn.query_row("SELECT kind FROM chats WHERE id = ?1", params![id], |r| r.get(0)).optional()?;
    let Some(kind) = kind else { return Err(ApiError::not_found("chat not found")); };
    let members = member_ids(&conn, id)?;
    conn.execute("DELETE FROM chats WHERE id = ?1", params![id])?;
    write_audit_log(&conn, Some(auth.id), "admin.chat.delete", &format!("{kind}:{id}"));
    drop(conn);
    state.emit(members, json!({ "type": "chat.deleted", "data": { "chatId": id } }));
    Ok(Json(json!({ "ok": true })))
}

#[derive(Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct AddMemberReq {
    pub user_id: i64,
}

pub async fn add_chat_member(
    State(state): State<AppState>,
    headers: HeaderMap,
    Path(id): Path<i64>,
    Json(req): Json<AddMemberReq>,
) -> ApiResult<Json<Value>> {
    let conn = state.db.lock().unwrap();
    let auth = auth(&state, &headers, &conn)?;
    require_admin(&auth)?;
    let kind: Option<String> = conn.query_row("SELECT kind FROM chats WHERE id = ?1", params![id], |r| r.get(0)).optional()?;
    let Some(kind) = kind else { return Err(ApiError::not_found("chat not found")); };
    if kind == "dm" {
        return Err(ApiError::bad_request("cannot add members to a direct chat"));
    }
    if fetch_user(&conn, req.user_id)?.is_none() {
        return Err(ApiError::not_found("user not found"));
    }
    let existing = member_ids(&conn, id)?;
    conn.execute(
        "INSERT OR IGNORE INTO chat_members (chat_id, user_id, role, joined_at) VALUES (?1, ?2, 'member', ?3)",
        params![id, req.user_id, now_ms()],
    )?;
    write_audit_log(&conn, Some(auth.id), "admin.chat.member.add", &format!("chat:{id} user:{}", req.user_id));
    if let Some(chat) = chat_json(&conn, id, req.user_id)? {
        state.emit(vec![req.user_id], json!({ "type": "chat.new", "data": { "chat": chat } }));
    }
    // Existing participants (including an idempotently re-added user) need to
    // see the updated member list immediately instead of waiting for a reload.
    for uid in existing.into_iter().filter(|uid| *uid != req.user_id) {
        if let Some(chat) = chat_json(&conn, id, uid)? {
            state.emit(vec![uid], json!({ "type": "chat.update", "data": { "chat": chat } }));
        }
    }
    Ok(Json(json!({ "ok": true })))
}

pub async fn remove_chat_member(
    State(state): State<AppState>,
    headers: HeaderMap,
    Path((id, uid)): Path<(i64, i64)>,
) -> ApiResult<Json<Value>> {
    let conn = state.db.lock().unwrap();
    let auth = auth(&state, &headers, &conn)?;
    require_super_admin(&auth)?;
    let role: Option<String> = conn
        .query_row("SELECT role FROM chat_members WHERE chat_id = ?1 AND user_id = ?2", params![id, uid], |r| r.get(0))
        .optional()?;
    let Some(role) = role else { return Err(ApiError::not_found("member not found")); };
    if role == "owner" {
        return Err(ApiError::bad_request("transfer ownership before removing the owner"));
    }
    conn.execute("DELETE FROM chat_members WHERE chat_id = ?1 AND user_id = ?2", params![id, uid])?;
    write_audit_log(&conn, Some(auth.id), "admin.chat.member.remove", &format!("chat:{id} user:{uid}"));
    let remaining = member_ids(&conn, id)?;
    let mut updates = Vec::new();
    for other in remaining {
        if let Some(chat) = chat_json(&conn, id, other)? {
            updates.push((other, chat));
        }
    }
    drop(conn);
    for (other, chat) in updates {
        state.emit(vec![other], json!({ "type": "chat.update", "data": { "chat": chat } }));
    }
    state.emit(vec![uid], json!({ "type": "chat.deleted", "data": { "chatId": id } }));
    Ok(Json(json!({ "ok": true })))
}

#[derive(Deserialize)]
pub struct MemberRoleReq {
    pub role: String,
}

pub async fn patch_chat_member(
    State(state): State<AppState>,
    headers: HeaderMap,
    Path((id, uid)): Path<(i64, i64)>,
    Json(req): Json<MemberRoleReq>,
) -> ApiResult<Json<Value>> {
    let conn = state.db.lock().unwrap();
    let auth = auth(&state, &headers, &conn)?;
    require_super_admin(&auth)?;
    let role = req.role.trim().to_ascii_lowercase();
    if role != "admin" && role != "member" {
        return Err(ApiError::bad_request("role must be admin or member"));
    }
    let old: Option<String> = conn
        .query_row("SELECT role FROM chat_members WHERE chat_id = ?1 AND user_id = ?2", params![id, uid], |r| r.get(0))
        .optional()?;
    let Some(old) = old else { return Err(ApiError::not_found("member not found")); };
    if old == "owner" {
        return Err(ApiError::bad_request("owner role cannot be changed here"));
    }
    conn.execute("UPDATE chat_members SET role = ?1 WHERE chat_id = ?2 AND user_id = ?3", params![role, id, uid])?;
    write_audit_log(&conn, Some(auth.id), "admin.chat.member.role", &format!("chat:{id} user:{uid} role:{role}"));
    let all = member_ids(&conn, id)?;
    state.emit(all, json!({ "type": "member.update", "data": { "chatId": id, "admin": uid, "role": role } }));
    Ok(Json(json!({ "ok": true, "role": role })))
}

// ===== Audit / message history =====

pub async fn get_audit_config(
    State(state): State<AppState>,
    headers: HeaderMap,
) -> ApiResult<Json<Value>> {
    let conn = state.db.lock().unwrap();
    let auth = auth(&state, &headers, &conn)?;
    require_admin(&auth)?;
    Ok(Json(audit_config_json(&conn)?))
}

#[derive(Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct UpdateConfigReq {
    pub admin_view_deleted: Option<bool>,
    pub admin_view_dm: Option<bool>,
    pub admin_view_group_chats: Option<bool>,
    pub delete_keep_original: Option<bool>,
    pub edit_history_public: Option<bool>,
}

pub async fn update_audit_config(
    State(state): State<AppState>,
    headers: HeaderMap,
    Json(req): Json<UpdateConfigReq>,
) -> ApiResult<Json<Value>> {
    let conn = state.db.lock().unwrap();
    let auth = auth(&state, &headers, &conn)?;
    require_super_admin(&auth)?;
    let current = audit_config_json(&conn)?;
    let pick = |next: Option<bool>, key: &str| -> i64 {
        next.unwrap_or_else(|| current[key].as_bool().unwrap_or(true)) as i64
    };
    conn.execute(
        "UPDATE audit_settings SET admin_view_deleted = ?1, admin_view_dm = ?2, admin_view_group_chats = ?3, \
         delete_keep_original = ?4, edit_history_public = ?5, updated_at = ?6 WHERE id = 1",
        params![
            pick(req.admin_view_deleted, "adminViewDeleted"),
            pick(req.admin_view_dm, "adminViewDm"),
            pick(req.admin_view_group_chats, "adminViewGroupChats"),
            pick(req.delete_keep_original, "deleteKeepOriginal"),
            pick(req.edit_history_public, "editHistoryPublic"),
            now_ms()
        ],
    )?;
    let updated = audit_config_json(&conn)?;
    write_audit_log(&conn, Some(auth.id), "audit.config.update", &updated.to_string());
    Ok(Json(updated))
}

pub async fn audit_chats(
    State(state): State<AppState>,
    headers: HeaderMap,
) -> ApiResult<Json<Value>> {
    let conn = state.db.lock().unwrap();
    let auth = auth(&state, &headers, &conn)?;
    require_admin(&auth)?;
    let config = audit_config_json(&conn)?;
    let (chats, total) = chat_list(&conn, &auth, None, "", 200, 0)?;
    let _ = total;
    Ok(Json(json!({ "chats": chats, "config": config })))
}

#[derive(Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct AuditMessagesQuery {
    pub before_id: Option<i64>,
    pub limit: Option<i64>,
    pub q: Option<String>,
}

pub async fn audit_chat_messages(
    State(state): State<AppState>,
    headers: HeaderMap,
    Path(cid): Path<i64>,
    Query(q): Query<AuditMessagesQuery>,
) -> ApiResult<Json<Value>> {
    let conn = state.db.lock().unwrap();
    let auth = auth(&state, &headers, &conn)?;
    require_admin(&auth)?;
    let config = audit_config_json(&conn)?;
    let kind: Option<String> = conn
        .query_row("SELECT kind FROM chats WHERE id = ?1", params![cid], |r| r.get(0))
        .optional()?;
    let Some(kind) = kind else { return Err(ApiError::not_found("chat not found")); };
    require_audit_scope(&conn, &kind)?;
    let show_deleted = config["adminViewDeleted"].as_bool().unwrap_or(true);
    let limit = q.limit.unwrap_or(100).clamp(1, 200);
    let before = q.before_id.unwrap_or(i64::MAX);
    let search = q.q.unwrap_or_default().trim().to_string();
    let mut clauses = vec!["m.chat_id = ?1".to_string(), "m.id < ?2".to_string()];
    let mut args: Vec<SqlValue> = vec![SqlValue::Integer(cid), SqlValue::Integer(before)];
    if !show_deleted {
        clauses.push("m.deleted_at IS NULL".into());
    }
    if !search.is_empty() {
        clauses.push("(lower(m.text) LIKE ? OR CAST(m.id AS TEXT) = ?)".into());
        let like = format!("%{}%", search.to_ascii_lowercase());
        args.push(SqlValue::Text(like.clone()));
        args.push(SqlValue::Text(search));
    }
    let where_sql = clauses.join(" AND ");
    let mut stmt = conn.prepare(&format!(
        "SELECT m.id FROM messages m WHERE {} ORDER BY m.id DESC LIMIT ?",
        where_sql
    ))?;
    let mut query_args = args.clone();
    query_args.push(SqlValue::Integer(limit + 1));
    let mut ids: Vec<i64> = stmt
        .query_map(params_from_iter(query_args.iter()), |r| r.get(0))?
        .filter_map(|x| x.ok())
        .collect();
    let has_more = ids.len() as i64 > limit;
    if has_more {
        ids.truncate(limit as usize);
    }
    ids.reverse();
    let mut messages = Vec::new();
    for mid in ids {
        if let Some(m) = crate::repo::message_json(&conn, mid, true)? {
            messages.push(m);
        }
    }
    let total: i64 = conn.query_row(
        &format!("SELECT COUNT(*) FROM messages m WHERE {}", where_sql),
        params_from_iter(args.iter()),
        |r| r.get(0),
    )?;
    let chat = chat_json(&conn, cid, auth.id)?;
    Ok(Json(json!({
        "chat": chat,
        "messages": messages,
        "config": config,
        "hasMore": has_more,
        "total": total,
        "limit": limit
    })))
}

#[derive(Deserialize)]
pub struct DeleteMessageQuery {
    pub purge: Option<bool>,
}

pub async fn admin_delete_message(
    State(state): State<AppState>,
    headers: HeaderMap,
    Path(mid): Path<i64>,
    Query(q): Query<DeleteMessageQuery>,
) -> ApiResult<Json<Value>> {
    let conn = state.db.lock().unwrap();
    let auth = auth(&state, &headers, &conn)?;
    require_admin(&auth)?;
    let row: Option<(i64, Option<i64>)> = conn
        .query_row("SELECT chat_id, deleted_at FROM messages WHERE id = ?1", params![mid], |r| Ok((r.get(0)?, r.get(1)?)))
        .optional()?;
    let Some((chat_id, deleted_at)) = row else { return Err(ApiError::not_found("message not found")); };
    if deleted_at.is_some() {
        return Ok(Json(json!({ "ok": true, "alreadyDeleted": true })));
    }
    let keep: i64 = conn.query_row("SELECT delete_keep_original FROM audit_settings WHERE id = 1", [], |r| r.get(0))?;
    let purge = q.purge.unwrap_or(false) && auth.is_super_admin;
    let now = now_ms();
    if purge || keep == 0 {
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
    write_audit_log(&conn, Some(auth.id), "admin.message.delete", &format!("chat:{chat_id} msg:{mid} purge:{purge}"));
    let members = member_ids(&conn, chat_id)?;
    state.emit(members, json!({ "type": "message.delete", "data": { "chatId": chat_id, "messageId": mid, "deletedBy": auth.id, "deletedAt": now } }));
    Ok(Json(json!({ "ok": true, "messageId": mid, "deletedAt": now, "purged": purge || keep == 0 })))
}

pub async fn admin_restore_message(
    State(state): State<AppState>,
    headers: HeaderMap,
    Path(mid): Path<i64>,
) -> ApiResult<Json<Value>> {
    let conn = state.db.lock().unwrap();
    let auth = auth(&state, &headers, &conn)?;
    require_super_admin(&auth)?;
    let row: Option<(i64, Option<i64>, String, Option<i64>)> = conn
        .query_row("SELECT chat_id, deleted_at, text, media_id FROM messages WHERE id = ?1", params![mid], |r| {
            Ok((r.get(0)?, r.get(1)?, r.get(2)?, r.get(3)?))
        })
        .optional()?;
    let Some((chat_id, deleted_at, text, media_id)) = row else { return Err(ApiError::not_found("message not found")); };
    if deleted_at.is_none() {
        return Ok(Json(json!({ "ok": true, "alreadyActive": true })));
    }
    if text.is_empty() && media_id.is_none() {
        return Err(ApiError::bad_request("original message content was purged and cannot be restored"));
    }
    conn.execute("UPDATE messages SET deleted_at = NULL, deleted_by = NULL WHERE id = ?1", params![mid])?;
    write_audit_log(&conn, Some(auth.id), "admin.message.restore", &format!("chat:{chat_id} msg:{mid}"));
    let members = member_ids(&conn, chat_id)?;
    if let Some(msg) = crate::repo::message_json(&conn, mid, false)? {
        state.emit(members, json!({ "type": "message.edit", "data": { "chatId": chat_id, "messageId": mid, "message": msg } }));
    }
    let msg = crate::repo::message_json(&conn, mid, true)?;
    Ok(Json(json!({ "ok": true, "message": msg })))
}

#[derive(Deserialize)]
pub struct LogsQuery {
    pub limit: Option<i64>,
    pub offset: Option<i64>,
    pub action: Option<String>,
}

pub async fn audit_logs(
    State(state): State<AppState>,
    headers: HeaderMap,
    Query(q): Query<LogsQuery>,
) -> ApiResult<Json<Value>> {
    let conn = state.db.lock().unwrap();
    let auth = auth(&state, &headers, &conn)?;
    require_admin(&auth)?;
    let limit = q.limit.unwrap_or(100).clamp(1, 1000);
    let offset = q.offset.unwrap_or(0).max(0);
    let action_filter = q.action.as_deref().unwrap_or("").trim().to_string();
    let mut stmt = conn.prepare(
        "SELECT l.id, l.actor_id, u.username, l.action, l.detail, l.created_at \
         FROM audit_logs l LEFT JOIN users u ON u.id = l.actor_id \
         WHERE (?1 = '' OR l.action LIKE '%' || ?1 || '%') ORDER BY l.id DESC LIMIT ?2 OFFSET ?3",
    )?;
    let logs: Vec<Value> = stmt
        .query_map(params![action_filter, limit, offset], |r| {
            Ok(json!({
                "id": r.get::<_, i64>(0)?,
                "actorId": r.get::<_, Option<i64>>(1)?,
                "actorUsername": r.get::<_, Option<String>>(2)?,
                "action": r.get::<_, String>(3)?,
                "detail": r.get::<_, String>(4)?,
                "createdAt": r.get::<_, i64>(5)?
            }))
        })?
        .filter_map(|x| x.ok())
        .collect();
    let total: i64 = conn.query_row(
        "SELECT COUNT(*) FROM audit_logs WHERE (?1 = '' OR action LIKE '%' || ?1 || '%')",
        params![action_filter],
        |r| r.get(0),
    )?;
    Ok(Json(json!({ "logs": logs, "total": total, "limit": limit, "offset": offset })))
}

// ===== Media library =====

pub async fn admin_media_list(
    State(state): State<AppState>,
    headers: HeaderMap,
    Query(q): Query<ListQuery>,
) -> ApiResult<Json<Value>> {
    let conn = state.db.lock().unwrap();
    let auth = auth(&state, &headers, &conn)?;
    require_admin(&auth)?;
    let limit = q.limit.unwrap_or(60).clamp(1, 200);
    let offset = q.offset.unwrap_or(0).max(0);
    let search = q.q.unwrap_or_default().trim().to_string();
    let kind = q.kind.unwrap_or_default().trim().to_ascii_lowercase();
    let config = audit_config_json(&conn)?;
    let mut clauses = vec!["1 = 1".to_string()];
    let mut args: Vec<SqlValue> = Vec::new();
    if !search.is_empty() {
        clauses.push("(lower(m.filename) LIKE ? OR lower(u.username) LIKE ? OR lower(u.display_name) LIKE ?)".into());
        let like = format!("%{}%", search.to_ascii_lowercase());
        args.push(SqlValue::Text(like.clone()));
        args.push(SqlValue::Text(like.clone()));
        args.push(SqlValue::Text(like));
    }
    match kind.as_str() {
        "image" => clauses.push("m.mime LIKE 'image/%'".into()),
        "video" => clauses.push("m.mime LIKE 'video/%'".into()),
        "audio" => clauses.push("(m.mime LIKE 'audio/%' OR m.mime LIKE 'application/ogg')".into()),
        "apk" => clauses.push("(m.mime LIKE '%android.package%' OR lower(m.filename) LIKE '%.apk')".into()),
        "file" => clauses.push("m.mime NOT LIKE 'image/%' AND m.mime NOT LIKE 'video/%' AND m.mime NOT LIKE 'audio/%' AND m.mime NOT LIKE '%android.package%' AND lower(m.filename) NOT LIKE '%.apk'".into()),
        _ => {}
    }
    if !config["adminViewDm"].as_bool().unwrap_or(true) {
        clauses.push("NOT EXISTS (SELECT 1 FROM messages mm JOIN chats cc ON cc.id = mm.chat_id WHERE (mm.media_id = m.id OR mm.video_media_id = m.id) AND cc.kind = 'dm')".into());
    }
    if !config["adminViewGroupChats"].as_bool().unwrap_or(true) {
        clauses.push("NOT EXISTS (SELECT 1 FROM messages mm JOIN chats cc ON cc.id = mm.chat_id WHERE (mm.media_id = m.id OR mm.video_media_id = m.id) AND cc.kind IN ('group','channel'))".into());
    }
    let where_sql = clauses.join(" AND ");
    let total: i64 = conn.query_row(
        &format!("SELECT COUNT(*) FROM media m JOIN users u ON u.id = m.owner_id WHERE {}", where_sql),
        params_from_iter(args.iter()),
        |r| r.get(0),
    )?;
    let mut qargs = args.clone();
    qargs.push(SqlValue::Integer(limit));
    qargs.push(SqlValue::Integer(offset));
    let mut stmt = conn.prepare(&format!(
        "SELECT m.id, m.filename, m.mime, m.size, m.width, m.height, m.duration, m.created_at, m.owner_id, \
                u.username, u.display_name, m.encrypted FROM media m JOIN users u ON u.id = m.owner_id \
         WHERE {} ORDER BY m.id DESC LIMIT ? OFFSET ?",
        where_sql
    ))?;
    let rows: Vec<Value> = stmt
        .query_map(params_from_iter(qargs.iter()), |r| {
            let id: i64 = r.get(0)?;
            let owner_id: i64 = r.get(8)?;
            let username: String = r.get(9)?;
            let display_name: String = r.get(10)?;
            Ok(json!({
                "id": id,
                "filename": r.get::<_, String>(1)?,
                "mime": r.get::<_, String>(2)?,
                "size": r.get::<_, i64>(3)?,
                "width": r.get::<_, i64>(4).unwrap_or(0),
                "height": r.get::<_, i64>(5).unwrap_or(0),
                "duration": r.get::<_, i64>(6).unwrap_or(0),
                "createdAt": r.get::<_, i64>(7)?,
                "encrypted": r.get::<_, i64>(11).unwrap_or(0) != 0,
                "url": format!("/api/v1/media/{}", id),
                "owner": {
                    "id": owner_id,
                    "username": username,
                    "displayName": if display_name.is_empty() { username } else { display_name }
                }
            }))
        })?
        .filter_map(|x| x.ok())
        .collect();
    let mut media = Vec::new();
    for mut m in rows {
        let id = m["id"].as_i64().unwrap_or(0);
        let (count, preview): (i64, Option<(i64, i64)>) = conn
            .query_row(
                "SELECT COUNT(*), MIN(m.id), MIN(m.chat_id) FROM messages m WHERE m.media_id = ?1",
                params![id],
                |r| Ok((r.get(0)?, (r.get(1).ok(), r.get(2).ok()))),
            )
            .map(|(c, p)| (c, p.0.zip(p.1)))
            .unwrap_or((0, None));
        m["messageCount"] = json!(count);
        if let Some((mid, cid)) = preview {
            let kind: Option<String> = conn.query_row("SELECT kind FROM chats WHERE id = ?1", params![cid], |r| r.get(0)).optional()?;
            m["linkedMessage"] = json!({ "messageId": mid, "chatId": cid, "chatKind": kind });
        }
        media.push(m);
    }
    Ok(Json(json!({ "media": media, "total": total, "limit": limit, "offset": offset })))
}

pub async fn admin_delete_media(
    State(state): State<AppState>,
    headers: HeaderMap,
    Path(id): Path<i64>,
) -> ApiResult<Json<Value>> {
    let conn = state.db.lock().unwrap();
    let auth = auth(&state, &headers, &conn)?;
    require_super_admin(&auth)?;
    let row: Option<(String, String, String, i64)> = conn
        .query_row("SELECT filename, mime, path, size FROM media WHERE id = ?1", params![id], |r| {
            Ok((r.get(0)?, r.get(1)?, r.get(2)?, r.get(3)?))
        })
        .optional()?;
    let Some((filename, mime, path, size)) = row else { return Err(ApiError::not_found("media not found")); };
    conn.execute("UPDATE messages SET media_id = NULL WHERE media_id = ?1", params![id])?;
    conn.execute("UPDATE messages SET video_media_id = NULL WHERE video_media_id = ?1", params![id])?;
    conn.execute("UPDATE users SET avatar_media_id = NULL WHERE avatar_media_id = ?1", params![id])?;
    conn.execute("DELETE FROM media WHERE id = ?1", params![id])?;
    let _ = std::fs::remove_file(&path);
    write_audit_log(&conn, Some(auth.id), "admin.media.delete", &format!("media:{id} name:{filename} bytes:{size} mime:{mime}"));
    Ok(Json(json!({ "ok": true })))
}

// ===== Overview =====

pub async fn admin_stats(
    State(state): State<AppState>,
    headers: HeaderMap,
) -> ApiResult<Json<Value>> {
    let conn = state.db.lock().unwrap();
    let auth = auth(&state, &headers, &conn)?;
    require_admin(&auth)?;
    let count = |sql: &str| -> rusqlite::Result<i64> { conn.query_row(sql, [], |r| r.get(0)) };
    Ok(Json(json!({
        "users": count("SELECT COUNT(*) FROM users")?,
        "chats": count("SELECT COUNT(*) FROM chats")?,
        "messages": count("SELECT COUNT(*) FROM messages")?,
        "deletedMessages": count("SELECT COUNT(*) FROM messages WHERE deleted_at IS NOT NULL")?,
        "media": count("SELECT COUNT(*) FROM media")?,
        "auditConfig": audit_config_json(&conn)?,
        "time": now_ms()
    })))
}

pub async fn admin_overview(
    State(state): State<AppState>,
    headers: HeaderMap,
) -> ApiResult<Json<Value>> {
    let conn = state.db.lock().unwrap();
    let auth = auth(&state, &headers, &conn)?;
    require_admin(&auth)?;
    let count = |sql: &str| -> rusqlite::Result<i64> { conn.query_row(sql, [], |r| r.get(0)) };
    let users = count("SELECT COUNT(*) FROM users")?;
    let admins = count("SELECT COUNT(*) FROM users WHERE is_admin != 0 OR is_super_admin != 0")?;
    let banned_users = count("SELECT COUNT(*) FROM users WHERE is_banned != 0")?;
    let chats = count("SELECT COUNT(*) FROM chats")?;
    let groups = count("SELECT COUNT(*) FROM chats WHERE kind = 'group'")?;
    let channels = count("SELECT COUNT(*) FROM chats WHERE kind = 'channel'")?;
    let dms = count("SELECT COUNT(*) FROM chats WHERE kind = 'dm'")?;
    let messages = count("SELECT COUNT(*) FROM messages")?;
    let deleted = count("SELECT COUNT(*) FROM messages WHERE deleted_at IS NOT NULL")?;
    let media = count("SELECT COUNT(*) FROM media")?;
    let media_bytes: i64 = conn.query_row("SELECT COALESCE(SUM(size), 0) FROM media", [], |r| r.get(0))?;

    let mut daily: Vec<Value> = Vec::new();
    {
        let mut stmt = conn.prepare(
            "WITH RECURSIVE d(day) AS (SELECT date('now', 'localtime', '-13 days') UNION ALL SELECT date(day, '+1 day') FROM d WHERE day < date('now', 'localtime')) \
             SELECT d.day, COALESCE(COUNT(m.id), 0) AS total FROM d \
             LEFT JOIN messages m ON date(m.created_at / 1000, 'unixepoch', 'localtime') = d.day \
             GROUP BY d.day ORDER BY d.day",
        )?;
        let rows = stmt.query_map([], |r| Ok(json!({ "day": r.get::<_, String>(0)?, "count": r.get::<_, i64>(1)? })))?;
        for x in rows.flatten() { daily.push(x); }
    }

    let mut top_chats: Vec<Value> = Vec::new();
    {
        let mut stmt = conn.prepare(
            "SELECT c.id, c.kind, COUNT(m.id) AS total FROM chats c LEFT JOIN messages m ON m.chat_id = c.id \
             GROUP BY c.id ORDER BY total DESC, c.updated_at DESC LIMIT 6",
        )?;
        let rows: Vec<(i64, String, i64)> = stmt
            .query_map([], |r| Ok((r.get(0)?, r.get(1)?, r.get(2)?)))?
            .filter_map(|x| x.ok())
            .collect();
        for (cid, kind, total) in rows {
            let title = chat_json(&conn, cid, auth.id)?
                .and_then(|c| c.get("title").and_then(|v| v.as_str()).map(|s| s.to_string()))
                .unwrap_or_else(|| format!("#{cid}"));
            top_chats.push(json!({ "id": cid, "kind": kind, "title": title, "messageCount": total }));
        }
    }

    let recent_logs: Vec<Value> = {
        let mut stmt = conn.prepare(
            "SELECT l.id, l.actor_id, u.username, l.action, l.detail, l.created_at FROM audit_logs l \
             LEFT JOIN users u ON u.id = l.actor_id ORDER BY l.id DESC LIMIT 8",
        )?;
        let rows = stmt.query_map([], |r| Ok(json!({
            "id": r.get::<_, i64>(0)?,
            "actorId": r.get::<_, Option<i64>>(1)?,
            "actorUsername": r.get::<_, Option<String>>(2)?,
            "action": r.get::<_, String>(3)?,
            "detail": r.get::<_, String>(4)?,
            "createdAt": r.get::<_, i64>(5)?
        })))?;
        rows.filter_map(|x| x.ok()).collect()
    };

    let active_tokens_online: i64 = conn.query_row(
        "SELECT COUNT(*) FROM users WHERE last_seen_at IS NOT NULL AND last_seen_at > ?1",
        params![now_ms() - 5 * 60 * 1000],
        |r| r.get(0),
    ).unwrap_or(0);

    let mut kind_counts = serde_json::Map::new();
    kind_counts.insert("dm".into(), json!(dms));
    kind_counts.insert("group".into(), json!(groups));
    kind_counts.insert("channel".into(), json!(channels));

    Ok(Json(json!({
        "users": users,
        "admins": admins,
        "bannedUsers": banned_users,
        "chats": chats,
        "groups": groups,
        "channels": channels,
        "directMessages": dms,
        "messages": messages,
        "deletedMessages": deleted,
        "media": media,
        "mediaBytes": media_bytes,
        "onlineNow": active_tokens_online,
        "kindCounts": kind_counts,
        "dailyMessages": daily,
        "topChats": top_chats,
        "recentLogs": recent_logs,
        "config": audit_config_json(&conn)?,
        "server": {
            "version": env!("CARGO_PKG_VERSION"),
            "dbPath": std::env::var("DATABASE_PATH").unwrap_or_else(|_| "data/nekogram-private.db".into()),
            "uploadDir": state.upload_dir.to_string_lossy(),
            "tls": std::env::var("MYGRAM_TLS").map(|v| v == "1").unwrap_or(false)
        },
        "time": now_ms()
    })))
}

/// Moderator inbox for persisted user reports. Kept separate from the audit
/// log so reports cannot be silently acknowledged and forgotten by clients.
pub async fn admin_reports(
    State(state): State<AppState>,
    headers: HeaderMap,
) -> ApiResult<Json<Value>> {
    let conn = state.db.lock().unwrap();
    let auth = auth(&state, &headers, &conn)?;
    require_admin(&auth)?;
    let mut stmt = conn.prepare(
        "SELECT r.id, r.reporter_id, u.username, r.peer_id, r.message_ids, r.option_hex, r.comment, r.status, r.created_at          FROM reports r LEFT JOIN users u ON u.id = r.reporter_id ORDER BY r.id DESC LIMIT 500",
    )?;
    let reports: Vec<Value> = stmt.query_map([], |r| {
        let ids_raw: String = r.get(4)?;
        let ids: Value = serde_json::from_str(&ids_raw).unwrap_or_else(|_| json!([]));
        Ok(json!({
            "id": r.get::<_, i64>(0)?,
            "reporterId": r.get::<_, i64>(1)?,
            "reporterUsername": r.get::<_, Option<String>>(2)?,
            "peerId": r.get::<_, i64>(3)?,
            "messageIds": ids,
            "optionHex": r.get::<_, String>(5)?,
            "comment": r.get::<_, String>(6)?,
            "status": r.get::<_, String>(7)?,
            "createdAt": r.get::<_, i64>(8)?
        }))
    })?.filter_map(|x| x.ok()).collect();
    Ok(Json(json!({ "reports": reports })))
}
