use std::time::Duration;

use axum::extract::ws::{CloseFrame, Message, WebSocket, WebSocketUpgrade};
use axum::extract::{Query, State};
use axum::http::HeaderMap;
use axum::response::IntoResponse;
use rusqlite::params;
use serde::Deserialize;
use serde_json::{json, Value};
use tokio::sync::broadcast::error::RecvError;

use crate::auth::auth_from_token;
use crate::repo::{member_ids, member_role, message_json, now_ms};
use crate::AppState;

#[derive(Deserialize)]
pub struct WsQuery {
    pub token: Option<String>,
}

pub async fn ws_handler(
    State(state): State<AppState>,
    headers: HeaderMap,
    Query(q): Query<WsQuery>,
    ws: WebSocketUpgrade,
) -> impl IntoResponse {
    let token = q
        .token
        .or_else(|| {
            headers
                .get(axum::http::header::AUTHORIZATION)
                .and_then(|v| v.to_str().ok())
                .and_then(|s| s.strip_prefix("Bearer "))
                .map(|s| s.trim().to_string())
        })
        .unwrap_or_default();
    let auth = {
        let conn = state.db.lock().unwrap();
        match auth_from_token(&token, &conn, &state.secret) {
            Ok(u) => u,
            Err(e) => return e.into_response(),
        }
    };
    let rx = state.tx.subscribe();
    crate::log::info("WS", format!("connected user_id={}", auth.id));
    ws.on_upgrade(move |socket| handle_socket(socket, state, auth.id, rx))
}

async fn send_json(socket: &mut WebSocket, v: Value) -> bool {
    socket.send(Message::Text(v.to_string().into())).await.is_ok()
}

/// 找到与某用户有共同会话的其他用户，用于在线状态广播
fn presence_peers(state: &AppState, uid: i64) -> Vec<i64> {
    let conn = state.db.lock().unwrap();
    let mut stmt = conn
        .prepare(
            "SELECT DISTINCT cm2.user_id FROM chat_members cm1 \
             JOIN chat_members cm2 ON cm1.chat_id = cm2.chat_id \
             WHERE cm1.user_id = ?1 AND cm2.user_id != ?1",
        )
        .ok();
    let Some(stmt) = stmt.as_mut() else { return Vec::new(); };
    let rows = stmt.query_map(params![uid], |r| r.get::<_, i64>(0));
    match rows {
        Ok(it) => it.filter_map(|x| x.ok()).collect(),
        Err(_) => Vec::new(),
    }
}

async fn handle_socket(
    mut socket: WebSocket,
    state: AppState,
    uid: i64,
    mut rx: tokio::sync::broadcast::Receiver<crate::Event>,
) {
    {
        let conn = state.db.lock().unwrap();
        let _ = conn.execute("UPDATE users SET last_seen_at = ?1 WHERE id = ?2", params![now_ms(), uid]);
    }
    let peers = presence_peers(&state, uid);
    state.emit(peers.clone(), json!({ "type": "presence", "data": { "userId": uid, "online": true } }));
    let _ = send_json(&mut socket, json!({ "type": "hello", "data": { "userId": uid, "time": now_ms() } })).await;
    // 离线补偿：把用户尚未读到的消息补发一遍（客户端会做本地去重）
    let missed_ids: Vec<i64> = {
        let conn = state.db.lock().unwrap();
        let now = now_ms();
        let mut stmt = conn
            .prepare(
                "SELECT m.id FROM messages m JOIN chat_members cm ON cm.chat_id = m.chat_id AND cm.user_id = ?1 \
                 WHERE m.id > cm.last_read_id AND m.sender_id != ?1 AND m.deleted_at IS NULL \
                 AND (m.expires_at IS NULL OR m.expires_at > ?2) AND m.created_at >= cm.joined_at \
                 ORDER BY m.id ASC LIMIT 200",
            )
            .ok();
        if let Some(stmt) = stmt.as_mut() {
            stmt.query_map(params![uid, now], |r| r.get::<_, i64>(0))
                .map(|rows| rows.filter_map(|x| x.ok()).collect())
                .unwrap_or_default()
        } else {
            Vec::new()
        }
    };
    let mut missed_events = Vec::new();
    for mid in missed_ids {
        let conn = state.db.lock().unwrap();
        let chat_id: Option<i64> = conn
            .query_row("SELECT chat_id FROM messages WHERE id = ?1", params![mid], |r| r.get(0))
            .ok();
        if let Some(cid) = chat_id {
            if let Ok(Some(msg)) = message_json(&conn, mid, false) {
                missed_events.push(json!({ "type": "message.new", "data": { "chatId": cid, "message": msg } }));
            }
        }
    }
    for ev in missed_events {
        if !send_json(&mut socket, ev).await { break; }
    }

    let mut ping = tokio::time::interval(Duration::from_secs(25));
    ping.set_missed_tick_behavior(tokio::time::MissedTickBehavior::Delay);

    loop {
        tokio::select! {
            biased;
            incoming = socket.recv() => {
                match incoming {
                    Some(Ok(Message::Text(text))) => {
                        handle_client_text(&state, uid, text.as_str(), &mut socket).await;
                    }
                    Some(Ok(Message::Ping(p))) => {
                        if socket.send(Message::Pong(p)).await.is_err() { break; }
                    }
                    Some(Ok(Message::Close(_))) | None => break,
                    Some(Ok(_)) => {}
                    Some(Err(_)) => break,
                }
            }
            ev = rx.recv() => {
                match ev {
                    Ok(ev) => {
                        if ev.to.contains(&uid) {
                            let revoked = serde_json::from_str::<Value>(&ev.payload).ok()
                                .map(|v| v.get("type").and_then(Value::as_str) == Some("session.revoked"))
                                .unwrap_or(false);
                            if revoked {
                                let _ = socket.send(Message::Text(ev.payload.into())).await;
                                let _ = socket.send(Message::Close(Some(CloseFrame {
                                    code: 4001,
                                    reason: "password_changed".into(),
                                }))).await;
                                break;
                            }
                            if socket.send(Message::Text(ev.payload.into())).await.is_err() { break; }
                        }
                    }
                    Err(RecvError::Lagged(_)) => continue,
                    Err(RecvError::Closed) => break,
                }
            }
            _ = ping.tick() => {
                if socket.send(Message::Ping(vec![1, 2, 3].into())).await.is_err() { break; }
            }
        }
    }

    crate::log::info("WS", format!("disconnected user_id={}", uid));
    state.emit(peers, json!({ "type": "presence", "data": { "userId": uid, "online": false } }));
    let conn = state.db.lock().unwrap();
    let _ = conn.execute("UPDATE users SET last_seen_at = ?1 WHERE id = ?2", params![now_ms(), uid]);
}

async fn handle_client_text(state: &AppState, uid: i64, text: &str, socket: &mut WebSocket) {
    let Ok(v) = serde_json::from_str::<Value>(text) else {
        let _ = send_json(socket, json!({ "type": "error", "data": { "message": "invalid json" } })).await;
        return;
    };
    let typ = v["type"].as_str().unwrap_or("");
    let data = &v["data"];
    match typ {
        "ping" => {
            let _ = send_json(socket, json!({ "type": "pong", "data": { "time": now_ms() } })).await;
        }
        "typing" => {
            let Some(cid) = data["chatId"].as_i64() else { return; };
            let (members, name) = {
                let conn = state.db.lock().unwrap();
                if member_role(&conn, cid, uid).ok().flatten().is_none() {
                    return;
                }
                let ids: Vec<i64> = member_ids(&conn, cid).unwrap_or_default().into_iter().filter(|u| *u != uid).collect();
                let name: String = conn
                    .query_row("SELECT display_name FROM users WHERE id = ?1", params![uid], |r| r.get(0))
                    .unwrap_or_default();
                (ids, name)
            };
            state.emit(members, json!({ "type": "typing", "data": { "chatId": cid, "userId": uid, "displayName": name } }));
        }
        "read" => {
            let Some(cid) = data["chatId"].as_i64() else { return; };
            let conn = state.db.lock().unwrap();
            if member_role(&conn, cid, uid).ok().flatten().is_none() {
                return;
            }
            let max_id: i64 = conn
                .query_row("SELECT COALESCE(MAX(id), 0) FROM messages WHERE chat_id = ?1", params![cid], |r| r.get(0))
                .unwrap_or(0);
            let target = data["lastReadId"].as_i64().unwrap_or(max_id).clamp(0, max_id);
            let read_at = now_ms();
            let _ = conn.execute(
                "UPDATE chat_members SET last_read_id = MAX(last_read_id, ?1), \
                 last_read_at = CASE WHEN ?1 > last_read_id THEN ?4 \
                                     WHEN last_read_at = 0 AND ?1 > 0 THEN ?4 \
                                     ELSE last_read_at END \
                 WHERE chat_id = ?2 AND user_id = ?3",
                params![target, cid, uid, read_at],
            );
            let members = member_ids(&conn, cid).unwrap_or_default();
            drop(conn);
            state.emit(
                members,
                json!({ "type": "read.update", "data": { "chatId": cid, "userId": uid, "lastReadId": target, "readAt": read_at } }),
            );
        }
        _ => {
            let _ = send_json(socket, json!({ "type": "error", "data": { "message": format!("unknown ws message type: {typ}") } })).await;
        }
    }
}