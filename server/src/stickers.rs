use axum::extract::{Path, Query, State};
use axum::http::HeaderMap;
use axum::Json;
use rusqlite::{params, Connection, OptionalExtension};
use serde::Deserialize;
use serde_json::{json, Value};

use crate::error::{ApiError, ApiResult};
use crate::handlers::auth_user;
use crate::repo::now_ms;
use crate::AppState;

pub fn init_schema(conn: &Connection) -> rusqlite::Result<()> {
    conn.execute_batch(
        "CREATE TABLE IF NOT EXISTS sticker_sets (
            id INTEGER PRIMARY KEY AUTOINCREMENT,
            title TEXT NOT NULL,
            short_name TEXT NOT NULL UNIQUE,
            creator_id INTEGER NOT NULL,
            created_at INTEGER NOT NULL,
            hash INTEGER NOT NULL DEFAULT 0
        );
        CREATE TABLE IF NOT EXISTS sticker_items (
            set_id INTEGER NOT NULL,
            media_id INTEGER NOT NULL,
            emoticon TEXT NOT NULL DEFAULT '🙂',
            sort INTEGER NOT NULL DEFAULT 0,
            PRIMARY KEY (set_id, media_id)
        );
        CREATE TABLE IF NOT EXISTS sticker_installs (
            user_id INTEGER NOT NULL,
            set_id INTEGER NOT NULL,
            installed_at INTEGER NOT NULL,
            PRIMARY KEY (user_id, set_id)
        );",
    )
}

fn set_hash(id: i64, count: i64) -> i64 {
    (id.wrapping_mul(31).wrapping_add(count.wrapping_mul(7)) & 0x7fff_ffff) as i64
}

fn default_short_name(conn: &Connection, id: i64) -> String {
    let base = format!("mygram_{id}");
    let mut candidate = base.clone();
    let mut n = 1;
    while conn
        .query_row("SELECT 1 FROM sticker_sets WHERE short_name = ?1", params![candidate], |_| Ok(()))
        .optional()
        .ok()
        .flatten()
        .is_some()
    {
        candidate = format!("{base}_{n}");
        n += 1;
    }
    candidate
}

fn set_exists(conn: &Connection, id: i64) -> ApiResult<()> {
    let exists: Option<i64> = conn
        .query_row("SELECT 1 FROM sticker_sets WHERE id = ?1", params![id], |r| r.get(0))
        .optional()?;
    if exists.is_some() {
        Ok(())
    } else {
        Err(ApiError::not_found("sticker set not found"))
    }
}

fn set_summary(conn: &Connection, id: i64, user_id: i64) -> ApiResult<Value> {
    let row: Option<(i64, String, String, i64, i64)> = conn
        .query_row(
            "SELECT id, title, short_name, creator_id, created_at FROM sticker_sets WHERE id = ?1",
            params![id],
            |r| Ok((r.get(0)?, r.get(1)?, r.get(2)?, r.get(3)?, r.get(4)?)),
        )
        .optional()?;
    let Some((id, title, short_name, creator_id, created_at)) = row else {
        return Err(ApiError::not_found("sticker set not found"));
    };
    let count: i64 = conn.query_row("SELECT COUNT(*) FROM sticker_items WHERE set_id = ?1", params![id], |r| r.get(0))?;
    let installed = conn
        .query_row(
            "SELECT 1 FROM sticker_installs WHERE user_id = ?1 AND set_id = ?2",
            params![user_id, id],
            |_| Ok(()),
        )
        .optional()?
        .is_some();
    Ok(json!({
        "id": id,
        "title": title,
        "short_name": short_name,
        "creator_id": creator_id,
        "created_at": created_at,
        "count": count,
        "hash": set_hash(id, count),
        "installed": installed
    }))
}

fn set_detail(conn: &Connection, id: i64, user_id: i64) -> ApiResult<Value> {
    let mut value = set_summary(conn, id, user_id)?;
    let mut stmt = conn.prepare(
        "SELECT si.media_id, si.emoticon FROM sticker_items si JOIN media m ON m.id = si.media_id
         WHERE si.set_id = ?1 ORDER BY si.sort, si.media_id",
    )?;
    let items = stmt
        .query_map(params![id], |r| {
            let media_id: i64 = r.get(0)?;
            let emoticon: String = r.get(1)?;
            Ok(json!({
                "media": crate::repo::media_json(conn, Some(media_id))?,
                "emoticon": emoticon
            }))
        })?
        .collect::<Result<Vec<_>, _>>()?;
    value["items"] = Value::Array(items);
    Ok(value)
}

#[derive(Deserialize)]
pub struct ListQuery {
    pub q: Option<String>,
}

pub async fn list_sticker_sets(
    State(state): State<AppState>,
    headers: HeaderMap,
    Query(query): Query<ListQuery>,
) -> ApiResult<Json<Value>> {
    let conn = state.db.lock().unwrap();
    let auth = auth_user(&conn, &headers, &state.secret)?;
    let q = query.q.unwrap_or_default().trim().to_lowercase();
    let pattern = format!("%{}%", q.replace('\\', "\\\\").replace('%', "\\%").replace('_', "\\_"));
    let ids: Vec<i64> = {
        let mut stmt = conn.prepare(
            "SELECT id FROM sticker_sets WHERE ?1 = '' OR lower(title) LIKE ?2 ESCAPE '\\' OR lower(short_name) LIKE ?2 ESCAPE '\\' ORDER BY id DESC LIMIT 100",
        )?;
        let rows = stmt.query_map(params![q, pattern], |r| r.get(0))?;
        rows.collect::<Result<Vec<_>, _>>()?
    };
    let mut sets = Vec::with_capacity(ids.len());
    for id in ids {
        sets.push(set_summary(&conn, id, auth.id)?);
    }
    Ok(Json(json!({ "sets": sets })))
}

#[derive(Deserialize)]
pub struct CreateReq {
    pub title: String,
    #[serde(rename = "shortName")]
    pub short_name: Option<String>,
    #[serde(rename = "mediaIds")]
    pub media_ids: Vec<i64>,
    pub emoticons: Option<Vec<String>>,
}

pub async fn create_sticker_set(
    State(state): State<AppState>,
    headers: HeaderMap,
    Json(req): Json<CreateReq>,
) -> ApiResult<Json<Value>> {
    let mut conn = state.db.lock().unwrap();
    let auth = auth_user(&conn, &headers, &state.secret)?;
    let title = req.title.trim().to_string();
    if title.is_empty() || title.chars().count() > 64 {
        return Err(ApiError::bad_request("sticker set title must be 1-64 characters"));
    }
    if req.media_ids.is_empty() || req.media_ids.len() > 120 {
        return Err(ApiError::bad_request("sticker set needs 1-120 media items"));
    }
    let mut seen = std::collections::HashSet::new();
    for media_id in &req.media_ids {
        if !seen.insert(*media_id) {
            return Err(ApiError::bad_request("duplicate media in sticker set"));
        }
        let owner: Option<i64> = conn
            .query_row("SELECT owner_id FROM media WHERE id = ?1", params![media_id], |r| r.get(0))
            .optional()?;
        if owner != Some(auth.id) {
            return Err(ApiError::forbidden("sticker media must belong to you"));
        }
    }
    let supplied = req.short_name.unwrap_or_default().trim().to_lowercase();
    if !supplied.is_empty()
        && (supplied.len() > 64
            || !supplied.chars().all(|c| c.is_ascii_lowercase() || c.is_ascii_digit() || c == '_'))
    {
        return Err(ApiError::bad_request("short name may contain a-z, 0-9 and _ only"));
    }
    if !supplied.is_empty() {
        let taken: Option<i64> = conn
            .query_row("SELECT 1 FROM sticker_sets WHERE short_name = ?1", params![supplied], |r| r.get(0))
            .optional()?;
        if taken.is_some() {
            return Err(ApiError::conflict("sticker set short name already exists"));
        }
    }
    let now = now_ms();
    let tx = conn.transaction()?;
    let placeholder = if supplied.is_empty() {
        format!("pending_{}_{}", now, auth.id)
    } else {
        supplied
    };
    tx.execute(
        "INSERT INTO sticker_sets (title, short_name, creator_id, created_at) VALUES (?1, ?2, ?3, ?4)",
        params![title, placeholder, auth.id, now],
    )?;
    let id = tx.last_insert_rowid();
    if placeholder.starts_with("pending_") {
        let short = default_short_name(&tx, id);
        tx.execute("UPDATE sticker_sets SET short_name = ?1 WHERE id = ?2", params![short, id])?;
    }
    for (index, media_id) in req.media_ids.iter().enumerate() {
        let emoticon = req
            .emoticons
            .as_ref()
            .and_then(|items| items.get(index))
            .cloned()
            .unwrap_or_else(|| "🙂".to_string());
        tx.execute(
            "INSERT INTO sticker_items (set_id, media_id, emoticon, sort) VALUES (?1, ?2, ?3, ?4)",
            params![id, media_id, emoticon, index as i64],
        )?;
    }
    let count: i64 = tx.query_row("SELECT COUNT(*) FROM sticker_items WHERE set_id = ?1", params![id], |r| r.get(0))?;
    tx.execute("UPDATE sticker_sets SET hash = ?1 WHERE id = ?2", params![set_hash(id, count), id])?;
    tx.commit()?;
    let set = set_detail(&conn, id, auth.id)?;
    Ok(Json(json!({ "set": set })))
}

pub async fn get_sticker_set(
    State(state): State<AppState>,
    headers: HeaderMap,
    Path(id): Path<i64>,
) -> ApiResult<Json<Value>> {
    let conn = state.db.lock().unwrap();
    let auth = auth_user(&conn, &headers, &state.secret)?;
    Ok(Json(json!({ "set": set_detail(&conn, id, auth.id)? })))
}

pub async fn install_sticker_set(
    State(state): State<AppState>,
    headers: HeaderMap,
    Path(id): Path<i64>,
) -> ApiResult<Json<Value>> {
    let conn = state.db.lock().unwrap();
    let auth = auth_user(&conn, &headers, &state.secret)?;
    set_exists(&conn, id)?;
    conn.execute(
        "INSERT OR IGNORE INTO sticker_installs (user_id, set_id, installed_at) VALUES (?1, ?2, ?3)",
        params![auth.id, id, now_ms()],
    )?;
    Ok(Json(json!({ "ok": true, "set": set_summary(&conn, id, auth.id)? })))
}

pub async fn uninstall_sticker_set(
    State(state): State<AppState>,
    headers: HeaderMap,
    Path(id): Path<i64>,
) -> ApiResult<Json<Value>> {
    let conn = state.db.lock().unwrap();
    let auth = auth_user(&conn, &headers, &state.secret)?;
    set_exists(&conn, id)?;
    conn.execute(
        "DELETE FROM sticker_installs WHERE user_id = ?1 AND set_id = ?2",
        params![auth.id, id],
    )?;
    Ok(Json(json!({ "ok": true, "set": set_summary(&conn, id, auth.id)? })))
}

fn require_owner(conn: &Connection, id: i64, user_id: i64) -> ApiResult<()> {
    let creator: Option<i64> = conn
        .query_row("SELECT creator_id FROM sticker_sets WHERE id = ?1", params![id], |r| r.get(0))
        .optional()?;
    match creator {
        None => Err(ApiError::not_found("sticker set not found")),
        Some(owner) if owner != user_id => Err(ApiError::forbidden("only the pack creator can edit it")),
        Some(_) => Ok(()),
    }
}

#[derive(Deserialize)]
pub struct AddItemReq {
    #[serde(rename = "mediaId")]
    pub media_id: i64,
    pub emoticon: Option<String>,
}

pub async fn add_sticker_item(
    State(state): State<AppState>,
    headers: HeaderMap,
    Path(id): Path<i64>,
    Json(req): Json<AddItemReq>,
) -> ApiResult<Json<Value>> {
    let mut conn = state.db.lock().unwrap();
    let auth = auth_user(&conn, &headers, &state.secret)?;
    require_owner(&conn, id, auth.id)?;
    let owner: Option<i64> = conn
        .query_row("SELECT owner_id FROM media WHERE id = ?1", params![req.media_id], |r| r.get(0))
        .optional()?;
    if owner != Some(auth.id) {
        return Err(ApiError::forbidden("sticker media must belong to you"));
    }
    let tx = conn.transaction()?;
    let count: i64 = tx.query_row("SELECT COUNT(*) FROM sticker_items WHERE set_id = ?1", params![id], |r| r.get(0))?;
    if count >= 120 {
        return Err(ApiError::bad_request("a sticker set can hold at most 120 items"));
    }
    let exists: Option<i64> = tx
        .query_row(
            "SELECT 1 FROM sticker_items WHERE set_id = ?1 AND media_id = ?2",
            params![id, req.media_id],
            |r| r.get(0),
        )
        .optional()?;
    if exists.is_some() {
        return Err(ApiError::conflict("sticker is already in this set"));
    }
    let next: i64 = tx.query_row(
        "SELECT COALESCE(MAX(sort), -1) + 1 FROM sticker_items WHERE set_id = ?1",
        params![id],
        |r| r.get(0),
    )?;
    let emoticon = req.emoticon.unwrap_or_default().trim().to_string();
    tx.execute(
        "INSERT INTO sticker_items (set_id, media_id, emoticon, sort) VALUES (?1, ?2, ?3, ?4)",
        params![id, req.media_id, if emoticon.is_empty() { "🙂".to_string() } else { emoticon }, next],
    )?;
    sync_hash(&tx, id)?;
    tx.commit()?;
    Ok(Json(json!({ "set": set_detail(&conn, id, auth.id)? })))
}

fn sync_hash(conn: &Connection, id: i64) -> rusqlite::Result<()> {
    let count: i64 = conn.query_row("SELECT COUNT(*) FROM sticker_items WHERE set_id = ?1", params![id], |r| r.get(0))?;
    conn.execute("UPDATE sticker_sets SET hash = ?1 WHERE id = ?2", params![set_hash(id, count), id])?;
    Ok(())
}

#[derive(Deserialize)]
pub struct PatchItemReq {
    pub emoticon: Option<String>,
    pub position: Option<i64>,
}

pub async fn patch_sticker_item(
    State(state): State<AppState>,
    headers: HeaderMap,
    Path((id, media_id)): Path<(i64, i64)>,
    Json(req): Json<PatchItemReq>,
) -> ApiResult<Json<Value>> {
    let mut conn = state.db.lock().unwrap();
    let auth = auth_user(&conn, &headers, &state.secret)?;
    require_owner(&conn, id, auth.id)?;
    let exists: Option<i64> = conn
        .query_row(
            "SELECT 1 FROM sticker_items WHERE set_id = ?1 AND media_id = ?2",
            params![id, media_id],
            |r| r.get(0),
        )
        .optional()?;
    if exists.is_none() {
        return Err(ApiError::not_found("sticker is not in this set"));
    }
    let tx = conn.transaction()?;
    if let Some(emoticon) = req.emoticon {
        let emoticon = emoticon.trim();
        if emoticon.is_empty() || emoticon.chars().count() > 16 {
            return Err(ApiError::bad_request("emoticon must be 1-16 characters"));
        }
        tx.execute(
            "UPDATE sticker_items SET emoticon = ?1 WHERE set_id = ?2 AND media_id = ?3",
            params![emoticon, id, media_id],
        )?;
    }
    if let Some(position) = req.position {
        let mut ids: Vec<i64> = {
            let mut stmt = tx.prepare("SELECT media_id FROM sticker_items WHERE set_id = ?1 ORDER BY sort, media_id")?;
            let rows = stmt.query_map(params![id], |r| r.get(0))?;
            rows.collect::<Result<Vec<_>, _>>()?
        };
        if let Some(current) = ids.iter().position(|item| *item == media_id) {
            ids.remove(current);
            let target = position.clamp(0, ids.len() as i64) as usize;
            ids.insert(target, media_id);
            for (index, item_id) in ids.iter().enumerate() {
                tx.execute(
                    "UPDATE sticker_items SET sort = ?1 WHERE set_id = ?2 AND media_id = ?3",
                    params![index as i64, id, item_id],
                )?;
            }
        }
    }
    tx.commit()?;
    Ok(Json(json!({ "set": set_detail(&conn, id, auth.id)? })))
}

pub async fn remove_sticker_item(
    State(state): State<AppState>,
    headers: HeaderMap,
    Path((id, media_id)): Path<(i64, i64)>,
) -> ApiResult<Json<Value>> {
    let mut conn = state.db.lock().unwrap();
    let auth = auth_user(&conn, &headers, &state.secret)?;
    require_owner(&conn, id, auth.id)?;
    let tx = conn.transaction()?;
    let changed = tx.execute(
        "DELETE FROM sticker_items WHERE set_id = ?1 AND media_id = ?2",
        params![id, media_id],
    )?;
    if changed == 0 {
        return Err(ApiError::not_found("sticker is not in this set"));
    }
    let ids: Vec<i64> = {
        let mut stmt = tx.prepare("SELECT media_id FROM sticker_items WHERE set_id = ?1 ORDER BY sort, media_id")?;
        let rows = stmt.query_map(params![id], |r| r.get(0))?;
        rows.collect::<Result<Vec<_>, _>>()?
    };
    for (index, item_id) in ids.iter().enumerate() {
        tx.execute(
            "UPDATE sticker_items SET sort = ?1 WHERE set_id = ?2 AND media_id = ?3",
            params![index as i64, id, item_id],
        )?;
    }
    sync_hash(&tx, id)?;
    tx.commit()?;
    Ok(Json(json!({ "set": set_detail(&conn, id, auth.id)? })))
}

#[derive(Deserialize)]
pub struct RenameReq {
    pub title: Option<String>,
    #[serde(rename = "shortName")]
    pub short_name: Option<String>,
}

pub async fn rename_sticker_set(
    State(state): State<AppState>,
    headers: HeaderMap,
    Path(id): Path<i64>,
    Json(req): Json<RenameReq>,
) -> ApiResult<Json<Value>> {
    let conn = state.db.lock().unwrap();
    let auth = auth_user(&conn, &headers, &state.secret)?;
    require_owner(&conn, id, auth.id)?;
    if let Some(title) = req.title {
        let title = title.trim();
        if title.is_empty() || title.chars().count() > 64 {
            return Err(ApiError::bad_request("sticker set title must be 1-64 characters"));
        }
        conn.execute("UPDATE sticker_sets SET title = ?1 WHERE id = ?2", params![title, id])?;
    }
    if let Some(name) = req.short_name {
        let name = name.trim().to_lowercase();
        if name.is_empty()
            || name.len() > 64
            || !name.chars().all(|c| c.is_ascii_lowercase() || c.is_ascii_digit() || c == '_')
        {
            return Err(ApiError::bad_request("short name may contain a-z, 0-9 and _ only"));
        }
        let taken: Option<i64> = conn
            .query_row(
                "SELECT 1 FROM sticker_sets WHERE short_name = ?1 AND id <> ?2",
                params![name, id],
                |r| r.get(0),
            )
            .optional()?;
        if taken.is_some() {
            return Err(ApiError::conflict("sticker set short name already exists"));
        }
        conn.execute("UPDATE sticker_sets SET short_name = ?1 WHERE id = ?2", params![name, id])?;
    }
    Ok(Json(json!({ "set": set_detail(&conn, id, auth.id)? })))
}
