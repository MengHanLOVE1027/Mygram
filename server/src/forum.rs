use axum::extract::{Path, Query, State};
use axum::http::HeaderMap;
use axum::Json;
use rusqlite::{params, Connection, OptionalExtension};
use serde::Deserialize;
use serde_json::{json, Value};
use std::collections::HashSet;

use crate::auth::auth_from_headers;
use crate::error::{ApiError, ApiResult};
use crate::handlers::ensure_member_can_view;
use crate::repo::{
    chat_json, chat_settings, has_admin_right, member_ids, message_json, now_ms, write_audit_log,
};
use crate::AppState;

const GENERAL_TOPIC_ID: i64 = 1;
const GENERAL_ICON_COLOR: i64 = 0x6FB9F0;

fn forum_enabled(conn: &Connection, chat_id: i64) -> rusqlite::Result<bool> {
    Ok(chat_settings(conn, chat_id)?
        .get("forum")
        .and_then(Value::as_bool)
        .unwrap_or(false))
}

fn require_forum(conn: &Connection, chat_id: i64) -> ApiResult<()> {
    let kind: String = conn.query_row(
        "SELECT kind FROM chats WHERE id = ?1",
        params![chat_id],
        |r| r.get(0),
    )?;
    if kind != "group" {
        return Err(ApiError::bad_request("forum topics are only available in groups"));
    }
    if !forum_enabled(conn, chat_id)? {
        return Err(ApiError::bad_request("this group is not a forum"));
    }
    Ok(())
}

fn can_manage_topics(conn: &Connection, chat_id: i64, user_id: i64, creator_id: i64) -> ApiResult<bool> {
    if creator_id == user_id {
        return Ok(true);
    }
    Ok(has_admin_right(conn, chat_id, user_id, "manageTopics")?)
}

fn latest_id(conn: &Connection, chat_id: i64, topic_id: i64, now: i64) -> rusqlite::Result<Option<i64>> {
    conn.query_row(
        "SELECT MAX(m.id) FROM messages m WHERE m.chat_id = ?1 AND m.topic_id = ?2 \
         AND m.deleted_at IS NULL AND m.scheduled_at = 0 \
         AND (m.expires_at IS NULL OR m.expires_at > ?3)",
        params![chat_id, topic_id, now],
        |r| r.get::<_, Option<i64>>(0),
    )
}

fn general_topic_json(
    conn: &Connection,
    chat_id: i64,
    owner_id: i64,
    created_at: i64,
    now: i64,
) -> rusqlite::Result<Value> {
    let latest = latest_id(conn, chat_id, 0, now)?;
    Ok(json!({
        "id": GENERAL_TOPIC_ID,
        "title": "General",
        "iconColor": GENERAL_ICON_COLOR,
        "iconEmojiId": 0,
        "creatorId": owner_id,
        "createdAt": created_at,
        "closed": false,
        "pinned": false,
        "hidden": false,
        "pinnedOrder": 0,
        "topMessageId": latest.unwrap_or(GENERAL_TOPIC_ID),
        "isShort": latest.is_none()
    }))
}

fn topic_from_row(row: &rusqlite::Row<'_>) -> rusqlite::Result<Value> {
    Ok(json!({
        "id": row.get::<_, i64>("id")?,
        "title": row.get::<_, String>("title")?,
        "iconColor": row.get::<_, i64>("icon_color")?,
        "iconEmojiId": row.get::<_, i64>("icon_emoji_id")?,
        "creatorId": row.get::<_, i64>("creator_id")?,
        "createdAt": row.get::<_, i64>("created_at")?,
        "closed": row.get::<_, i64>("closed")? != 0,
        "pinned": row.get::<_, i64>("pinned")? != 0,
        "hidden": row.get::<_, i64>("hidden")? != 0,
        "pinnedOrder": row.get::<_, i64>("pin_order")?,
        "topMessageId": row.get::<_, i64>("latest_id")?,
        "isShort": false
    }))
}

fn fetch_topic(conn: &Connection, chat_id: i64, topic_id: i64, now: i64) -> rusqlite::Result<Option<Value>> {
    conn.query_row(
        "SELECT t.*, COALESCE((SELECT MAX(m.id) FROM messages m WHERE m.chat_id = t.chat_id \
          AND m.topic_id = t.id AND m.deleted_at IS NULL AND m.scheduled_at = 0 \
          AND (m.expires_at IS NULL OR m.expires_at > ?3)), t.id) AS latest_id \
         FROM forum_topics t WHERE t.chat_id = ?1 AND t.id = ?2 AND t.hidden = 0",
        params![chat_id, topic_id, now],
        topic_from_row,
    )
    .optional()
}

fn fetch_general(conn: &Connection, chat_id: i64, now: i64) -> rusqlite::Result<Option<Value>> {
    let row = conn
        .query_row(
            "SELECT owner_id, created_at FROM chats WHERE id = ?1",
            params![chat_id],
            |r| Ok((r.get::<_, i64>(0)?, r.get::<_, i64>(1)?)),
        )
        .optional()?;
    match row {
        Some((owner, created)) => Ok(Some(general_topic_json(conn, chat_id, owner, created, now)?)),
        None => Ok(None),
    }
}

fn add_top_message(conn: &Connection, topic: &Value, out: &mut Vec<Value>, seen: &mut HashSet<i64>) -> rusqlite::Result<()> {
    let mid = topic.get("topMessageId").and_then(Value::as_i64).unwrap_or(0);
    if mid <= 0 || !seen.insert(mid) {
        return Ok(());
    }
    if let Some(message) = message_json(conn, mid, false)? {
        out.push(message);
    }
    Ok(())
}

#[derive(Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct ForumTopicsQuery {
    pub q: Option<String>,
    pub closed: Option<bool>,
    pub icon_emoji_id: Option<i64>,
    pub limit: Option<i64>,
    pub offset_topic: Option<i64>,
}

/// List topics from newest activity to oldest, with pinned topics first. The
/// General topic is a synthetic registry entry backed by the normal chat history.
pub async fn list_topics(
    State(state): State<AppState>,
    headers: HeaderMap,
    Path(chat_id): Path<i64>,
    Query(q): Query<ForumTopicsQuery>,
) -> ApiResult<Json<Value>> {
    let conn = state.db.lock().unwrap();
    let auth = auth_from_headers(&headers, &conn, &state.secret)?;
    ensure_member_can_view(&conn, chat_id, auth.id)?;
    require_forum(&conn, chat_id)?;
    let now = now_ms();
    let query = q.q.unwrap_or_default().trim().to_lowercase();
    let offset_topic = q.offset_topic.unwrap_or(0).max(0);
    let limit = q.limit.unwrap_or(50).clamp(1, 100);

    let mut all: Vec<Value> = Vec::new();
    if offset_topic == 0 && q.icon_emoji_id.unwrap_or(0) == 0 {
        if let Some(general) = fetch_general(&conn, chat_id, now)? {
            let title_ok = query.is_empty() || "general".contains(&query);
            let closed_ok = q.closed.map(|c| c == general["closed"].as_bool().unwrap_or(false)).unwrap_or(true);
            if title_ok && closed_ok {
                all.push(general);
            }
        }
    }
    {
        let mut stmt = conn.prepare(
            "SELECT t.*, COALESCE((SELECT MAX(m.id) FROM messages m WHERE m.chat_id = t.chat_id \
              AND m.topic_id = t.id AND m.deleted_at IS NULL AND m.scheduled_at = 0 \
              AND (m.expires_at IS NULL OR m.expires_at > ?2)), t.id) AS latest_id \
             FROM forum_topics t WHERE t.chat_id = ?1 AND t.hidden = 0 \
             ORDER BY t.pinned DESC, CASE WHEN t.pinned = 1 THEN t.pin_order ELSE 0 END ASC, latest_id DESC, t.id DESC",
        )?;
        let rows = stmt.query_map(params![chat_id, now], topic_from_row)?;
        for row in rows {
            let topic = row?;
            if offset_topic > 0 && topic["id"].as_i64().unwrap_or(0) >= offset_topic {
                continue;
            }
            if !query.is_empty() && !topic["title"].as_str().unwrap_or("").to_lowercase().contains(&query) {
                continue;
            }
            if let Some(closed) = q.closed {
                if topic["closed"].as_bool().unwrap_or(false) != closed {
                    continue;
                }
            }
            if let Some(icon) = q.icon_emoji_id {
                if topic["iconEmojiId"].as_i64().unwrap_or(0) != icon {
                    continue;
                }
            }
            all.push(topic);
        }
    }
    let count = all.len() as i64;
    let topics: Vec<Value> = all.into_iter().take(limit as usize).collect();
    let mut messages = Vec::new();
    let mut seen = HashSet::new();
    for topic in &topics {
        add_top_message(&conn, topic, &mut messages, &mut seen)?;
    }
    Ok(Json(json!({ "count": count, "topics": topics, "messages": messages })))
}

#[derive(Deserialize)]
pub struct TopicIdsQuery {
    pub ids: Option<String>,
}

pub async fn topics_by_id(
    State(state): State<AppState>,
    headers: HeaderMap,
    Path(chat_id): Path<i64>,
    Query(q): Query<TopicIdsQuery>,
) -> ApiResult<Json<Value>> {
    let conn = state.db.lock().unwrap();
    let auth = auth_from_headers(&headers, &conn, &state.secret)?;
    ensure_member_can_view(&conn, chat_id, auth.id)?;
    require_forum(&conn, chat_id)?;
    let now = now_ms();
    let requested: Vec<i64> = q
        .ids
        .unwrap_or_default()
        .split(',')
        .filter_map(|v| v.trim().parse::<i64>().ok())
        .collect();
    let mut topics = Vec::new();
    let mut messages = Vec::new();
    let mut seen = HashSet::new();
    for id in requested {
        let topic = if id == GENERAL_TOPIC_ID {
            fetch_general(&conn, chat_id, now)?
        } else {
            fetch_topic(&conn, chat_id, id, now)?
        };
        if let Some(topic) = topic {
            add_top_message(&conn, &topic, &mut messages, &mut seen)?;
            topics.push(topic);
        }
    }
    Ok(Json(json!({ "count": topics.len(), "topics": topics, "messages": messages })))
}

#[derive(Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct CreateTopicReq {
    pub title: String,
    pub icon_color: Option<i64>,
    pub icon_emoji_id: Option<i64>,
    pub client_msg_id: Option<String>,
}

fn valid_title(raw: &str) -> ApiResult<String> {
    let title = raw.trim();
    if title.is_empty() {
        return Err(ApiError::bad_request("topic title is required"));
    }
    if title.chars().count() > 128 {
        return Err(ApiError::bad_request("topic title is too long"));
    }
    Ok(title.to_string())
}

pub async fn create_topic(
    State(state): State<AppState>,
    headers: HeaderMap,
    Path(chat_id): Path<i64>,
    Json(req): Json<CreateTopicReq>,
) -> ApiResult<Json<Value>> {
    let conn = state.db.lock().unwrap();
    let auth = auth_from_headers(&headers, &conn, &state.secret)?;
    let role = ensure_member_can_view(&conn, chat_id, auth.id)?;
    require_forum(&conn, chat_id)?;
    if role == "member" {
        let banned = crate::repo::effective_banned_rights(&conn, chat_id, auth.id)?;
        if banned.get("sendMessages").and_then(Value::as_bool).unwrap_or(false) {
            return Err(ApiError::forbidden("you are not allowed to create topics in this group"));
        }
    }
    let title = valid_title(&req.title)?;
    if let Some(cid) = req.client_msg_id.as_deref() {
        let existing: Option<i64> = conn
            .query_row(
                "SELECT id FROM forum_topics WHERE chat_id = ?1 AND title = ?2 AND creator_id = ?3 AND created_at >= ?4 LIMIT 1",
                params![chat_id, title, auth.id, now_ms() - 5000],
                |r| r.get(0),
            )
            .optional()?;
        if let Some(id) = existing {
            let topic = fetch_topic(&conn, chat_id, id, now_ms())?.ok_or_else(|| ApiError::internal("topic disappeared"))?;
            let msg = message_json(&conn, id, false)?.ok_or_else(|| ApiError::internal("topic root disappeared"))?;
            return Ok(Json(json!({ "topic": topic, "message": msg })));
        }
        let _ = cid;
    }
    let now = now_ms();
    let icon_color = req.icon_color.unwrap_or(GENERAL_ICON_COLOR).clamp(0, 0xFFFFFF);
    let icon_emoji_id = req.icon_emoji_id.unwrap_or(0).max(0);
    let action = json!({
        "kind": "topic_create", "title": title, "iconColor": icon_color, "iconEmojiId": icon_emoji_id
    })
    .to_string();
    // A topic id is the id of its root message. The General topic reserves id 1
    // (and Telegram also reserves top_msg_id 1), so the first real topic in a
    // fresh database must skip 1 even though sqlite would otherwise allocate it.
    let topic_id: i64 = conn
        .query_row("SELECT MAX(id) FROM messages", [], |r| r.get::<_, Option<i64>>(0))?
        .unwrap_or(0)
        .max(1)
        + 1;
    conn.execute(
        "INSERT INTO messages (id, chat_id, sender_id, type, text, created_at, topic_id, topic_action) VALUES (?1, ?2, ?3, 'service', '', ?4, ?1, ?5)",
        params![topic_id, chat_id, auth.id, now, action],
    )?;
    conn.execute(
        "INSERT INTO forum_topics (chat_id, id, title, icon_color, icon_emoji_id, creator_id, created_at, top_message_id) \
         VALUES (?1, ?2, ?3, ?4, ?5, ?6, ?7, ?2)",
        params![chat_id, topic_id, title, icon_color, icon_emoji_id, auth.id, now],
    )?;
    write_audit_log(&conn, Some(auth.id), "forum.topic.create", &format!("chat={chat_id} topic={topic_id} title={title}"));
    let topic = fetch_topic(&conn, chat_id, topic_id, now)?.ok_or_else(|| ApiError::internal("topic disappeared"))?;
    let message = message_json(&conn, topic_id, false)?.ok_or_else(|| ApiError::internal("topic root disappeared"))?;
    let members = member_ids(&conn, chat_id)?;
    state.emit(members, json!({ "type": "message.new", "data": { "chatId": chat_id, "message": message } }));
    Ok(Json(json!({ "topic": topic, "message": message })))
}

#[derive(Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct EditTopicReq {
    pub title: Option<String>,
    pub icon_color: Option<i64>,
    pub icon_emoji_id: Option<i64>,
    pub closed: Option<bool>,
    pub hidden: Option<bool>,
}

fn hide_topic(conn: &Connection, chat_id: i64, topic_id: i64, now: i64) -> ApiResult<()> {
    conn.execute(
        "UPDATE forum_topics SET hidden = 1, closed = 1 WHERE chat_id = ?1 AND id = ?2",
        params![chat_id, topic_id],
    )?;
    conn.execute(
        "UPDATE messages SET deleted_at = COALESCE(deleted_at, ?3) WHERE chat_id = ?1 AND topic_id = ?2",
        params![chat_id, topic_id, now],
    )?;
    Ok(())
}

pub async fn edit_topic(
    State(state): State<AppState>,
    headers: HeaderMap,
    Path((chat_id, topic_id)): Path<(i64, i64)>,
    Json(req): Json<EditTopicReq>,
) -> ApiResult<Json<Value>> {
    let conn = state.db.lock().unwrap();
    let auth = auth_from_headers(&headers, &conn, &state.secret)?;
    ensure_member_can_view(&conn, chat_id, auth.id)?;
    require_forum(&conn, chat_id)?;
    if topic_id == GENERAL_TOPIC_ID {
        return Err(ApiError::bad_request("the General topic cannot be edited"));
    }
    let existing = fetch_topic(&conn, chat_id, topic_id, now_ms())?.ok_or_else(|| ApiError::not_found("topic not found"))?;
    let creator = existing["creatorId"].as_i64().unwrap_or(0);
    if !can_manage_topics(&conn, chat_id, auth.id, creator)? {
        return Err(ApiError::forbidden("you do not have permission to manage this topic"));
    }
    let now = now_ms();
    if let Some(title) = &req.title {
        let title = valid_title(title)?;
        conn.execute("UPDATE forum_topics SET title = ?1 WHERE chat_id = ?2 AND id = ?3", params![title, chat_id, topic_id])?;
    }
    if let Some(color) = req.icon_color {
        conn.execute("UPDATE forum_topics SET icon_color = ?1 WHERE chat_id = ?2 AND id = ?3", params![color.clamp(0, 0xFFFFFF), chat_id, topic_id])?;
    }
    if let Some(emoji) = req.icon_emoji_id {
        conn.execute("UPDATE forum_topics SET icon_emoji_id = ?1 WHERE chat_id = ?2 AND id = ?3", params![emoji.max(0), chat_id, topic_id])?;
    }
    if let Some(closed) = req.closed {
        conn.execute("UPDATE forum_topics SET closed = ?1 WHERE chat_id = ?2 AND id = ?3", params![if closed { 1 } else { 0 }, chat_id, topic_id])?;
    }
    if req.hidden == Some(true) {
        hide_topic(&conn, chat_id, topic_id, now)?;
        write_audit_log(&conn, Some(auth.id), "forum.topic.hide", &format!("chat={chat_id} topic={topic_id}"));
        return Ok(Json(json!({ "hidden": true, "topicId": topic_id })));
    }
    let topic = fetch_topic(&conn, chat_id, topic_id, now)?.ok_or_else(|| ApiError::not_found("topic not found"))?;
    let action = json!({
        "kind": "topic_edit",
        "title": req.title.as_ref().map(|t| t.trim().to_string()),
        "iconColor": req.icon_color,
        "iconEmojiId": req.icon_emoji_id,
        "closed": req.closed
    })
    .to_string();
    conn.execute(
        "INSERT INTO messages (chat_id, sender_id, type, text, created_at, topic_id, topic_action) VALUES (?1, ?2, 'service', '', ?3, ?4, ?5)",
        params![chat_id, auth.id, now, topic_id, action],
    )?;
    let mid = conn.last_insert_rowid();
    let message = message_json(&conn, mid, false)?.ok_or_else(|| ApiError::internal("topic action disappeared"))?;
    write_audit_log(&conn, Some(auth.id), "forum.topic.edit", &format!("chat={chat_id} topic={topic_id}"));
    let members = member_ids(&conn, chat_id)?;
    state.emit(members.clone(), json!({ "type": "message.new", "data": { "chatId": chat_id, "message": message } }));
    Ok(Json(json!({ "topic": topic, "message": message })))
}

pub async fn delete_topic(
    State(state): State<AppState>,
    headers: HeaderMap,
    Path((chat_id, topic_id)): Path<(i64, i64)>,
) -> ApiResult<Json<Value>> {
    let conn = state.db.lock().unwrap();
    let auth = auth_from_headers(&headers, &conn, &state.secret)?;
    ensure_member_can_view(&conn, chat_id, auth.id)?;
    require_forum(&conn, chat_id)?;
    if topic_id == GENERAL_TOPIC_ID {
        return Err(ApiError::bad_request("the General topic cannot be deleted"));
    }
    let existing = fetch_topic(&conn, chat_id, topic_id, now_ms())?.ok_or_else(|| ApiError::not_found("topic not found"))?;
    let creator = existing["creatorId"].as_i64().unwrap_or(0);
    if !can_manage_topics(&conn, chat_id, auth.id, creator)? {
        return Err(ApiError::forbidden("you do not have permission to delete this topic"));
    }
    let count: i64 = conn.query_row("SELECT COUNT(*) FROM messages WHERE chat_id = ?1 AND topic_id = ?2", params![chat_id, topic_id], |r| r.get(0))?;
    hide_topic(&conn, chat_id, topic_id, now_ms())?;
    write_audit_log(&conn, Some(auth.id), "forum.topic.delete", &format!("chat={chat_id} topic={topic_id}"));
    Ok(Json(json!({ "offset": 0, "count": count })))
}

#[derive(Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct PinTopicReq {
    pub topic_id: i64,
    pub pinned: bool,
}

pub async fn set_pinned(
    State(state): State<AppState>,
    headers: HeaderMap,
    Path(chat_id): Path<i64>,
    Json(req): Json<PinTopicReq>,
) -> ApiResult<Json<Value>> {
    let conn = state.db.lock().unwrap();
    let auth = auth_from_headers(&headers, &conn, &state.secret)?;
    ensure_member_can_view(&conn, chat_id, auth.id)?;
    require_forum(&conn, chat_id)?;
    if req.topic_id == GENERAL_TOPIC_ID || fetch_topic(&conn, chat_id, req.topic_id, now_ms())?.is_none() {
        return Err(ApiError::not_found("topic not found"));
    }
    if !has_admin_right(&conn, chat_id, auth.id, "manageTopics")? {
        return Err(ApiError::forbidden("you do not have permission to pin topics"));
    }
    if req.pinned {
        let next: i64 = conn.query_row("SELECT COALESCE(MAX(pin_order), 0) + 1 FROM forum_topics WHERE chat_id = ?1 AND pinned = 1", params![chat_id], |r| r.get(0))?;
        conn.execute("UPDATE forum_topics SET pinned = 1, pin_order = ?1 WHERE chat_id = ?2 AND id = ?3", params![next, chat_id, req.topic_id])?;
    } else {
        conn.execute("UPDATE forum_topics SET pinned = 0, pin_order = 0 WHERE chat_id = ?1 AND id = ?2", params![chat_id, req.topic_id])?;
    }
    Ok(Json(json!({ "ok": true })))
}

#[derive(Deserialize)]
pub struct ReorderTopicsReq {
    pub order: Vec<i64>,
    #[serde(default)]
    pub force: bool,
}

pub async fn reorder_topics(
    State(state): State<AppState>,
    headers: HeaderMap,
    Path(chat_id): Path<i64>,
    Json(req): Json<ReorderTopicsReq>,
) -> ApiResult<Json<Value>> {
    let conn = state.db.lock().unwrap();
    let auth = auth_from_headers(&headers, &conn, &state.secret)?;
    ensure_member_can_view(&conn, chat_id, auth.id)?;
    require_forum(&conn, chat_id)?;
    if !has_admin_right(&conn, chat_id, auth.id, "manageTopics")? {
        return Err(ApiError::forbidden("you do not have permission to reorder pinned topics"));
    }
    let mut order: Vec<i64> = req.order.into_iter().filter(|id| *id != GENERAL_TOPIC_ID).collect();
    order.sort_unstable();
    order.dedup();
    for (index, id) in order.iter().enumerate() {
        conn.execute("UPDATE forum_topics SET pinned = 1, pin_order = ?1 WHERE chat_id = ?2 AND id = ?3", params![(index + 1) as i64, chat_id, id])?;
    }
    Ok(Json(json!({ "ok": true })))
}

#[derive(Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct RepliesQuery {
    #[serde(alias = "msg_id")]
    pub msg_id: Option<i64>,
    pub id: Option<i64>,
    pub limit: Option<i64>,
    #[serde(alias = "offset_id")]
    pub offset_id: Option<i64>,
    #[serde(alias = "add_offset")]
    pub add_offset: Option<i64>,
}

/// Thread history for both forum topics and regular comment/reply threads.
/// Results are returned oldest-first like messages.getHistory.
pub async fn list_replies(
    State(state): State<AppState>,
    headers: HeaderMap,
    Path(chat_id): Path<i64>,
    Query(q): Query<RepliesQuery>,
) -> ApiResult<Json<Value>> {
    let conn = state.db.lock().unwrap();
    let auth = auth_from_headers(&headers, &conn, &state.secret)?;
    ensure_member_can_view(&conn, chat_id, auth.id)?;
    let msg_id = q.msg_id.or(q.id).unwrap_or(0);
    if msg_id <= 0 {
        return Err(ApiError::bad_request("msgId is required"));
    }
    let now = now_ms();
    let limit = q.limit.unwrap_or(50).clamp(1, 100);
    let offset_id = q.offset_id.unwrap_or(0);
    let add_offset = q.add_offset.unwrap_or(0).max(0);
    let is_forum = forum_enabled(&conn, chat_id)?;
    enum Scope { General, Topic(i64), Replies(i64) }
    let scope = if is_forum && msg_id == GENERAL_TOPIC_ID {
        Scope::General
    } else if is_forum && fetch_topic(&conn, chat_id, msg_id, now)?.is_some() {
        Scope::Topic(msg_id)
    } else {
        let root: Option<i64> = conn
            .query_row("SELECT id FROM messages WHERE id = ?1 AND chat_id = ?2 AND deleted_at IS NULL AND scheduled_at = 0", params![msg_id, chat_id], |r| r.get(0))
            .optional()?;
        if root.is_none() {
            return Err(ApiError::not_found("thread root not found"));
        }
        Scope::Replies(msg_id)
    };
    let (filter_sql, bind_id): (&str, i64) = match scope {
        Scope::General => ("m.chat_id = ?1 AND m.topic_id = 0", 0),
        Scope::Topic(tid) => ("m.chat_id = ?1 AND m.topic_id = ?2", tid),
        Scope::Replies(root) => ("m.chat_id = ?1 AND (m.id = ?2 OR m.reply_to_id = ?2)", root),
    };
    let total: i64 = conn.query_row(
        &format!("SELECT COUNT(*) FROM messages m WHERE {filter_sql} AND m.deleted_at IS NULL AND m.scheduled_at = 0 AND (m.expires_at IS NULL OR m.expires_at > ?3)"),
        params![chat_id, bind_id, now],
        |r| r.get(0),
    )?;
    let offset = if offset_id > 0 {
        conn.query_row(
            &format!("SELECT COUNT(*) FROM messages m WHERE {filter_sql} AND m.id >= ?4 AND m.deleted_at IS NULL AND m.scheduled_at = 0 AND (m.expires_at IS NULL OR m.expires_at > ?3)"),
            params![chat_id, bind_id, now, offset_id],
            |r| r.get::<_, i64>(0),
        )?
    } else {
        0
    };
    let skip = (offset + add_offset).max(0);
    let mut stmt = conn.prepare(&format!(
        "SELECT m.id FROM messages m WHERE {filter_sql} AND m.deleted_at IS NULL AND m.scheduled_at = 0 \
         AND (m.expires_at IS NULL OR m.expires_at > ?3) ORDER BY m.id DESC LIMIT ?4 OFFSET ?5"
    ))?;
    let mut ids: Vec<i64> = stmt
        .query_map(params![chat_id, bind_id, now, limit + 1, skip], |r| r.get(0))?
        .filter_map(|v| v.ok())
        .collect();
    let has_more = ids.len() as i64 > limit;
    ids.truncate(limit as usize);
    ids.reverse();
    let mut messages = Vec::new();
    for id in ids {
        if let Some(message) = message_json(&conn, id, false)? {
            messages.push(message);
        }
    }
    Ok(Json(json!({ "messages": messages, "total": total, "hasMore": has_more })))
}
