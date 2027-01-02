use std::time::{SystemTime, UNIX_EPOCH};

use rusqlite::{params, Connection, OptionalExtension, Row};
use serde_json::{json, Value};

pub fn now_ms() -> i64 {
    SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .map(|d| d.as_millis() as i64)
        .unwrap_or(0)
}

pub fn init_db(conn: &Connection) -> rusqlite::Result<()> {
    conn.execute_batch(
        r#"
        PRAGMA journal_mode = WAL;
        PRAGMA foreign_keys = ON;

        CREATE TABLE IF NOT EXISTS users (
            id INTEGER PRIMARY KEY AUTOINCREMENT,
            username TEXT NOT NULL UNIQUE COLLATE NOCASE,
            email TEXT,
            display_name TEXT NOT NULL DEFAULT '',
            password_hash TEXT NOT NULL,
            auth_version INTEGER NOT NULL DEFAULT 0,
            bio TEXT NOT NULL DEFAULT '',
            avatar_media_id INTEGER,
            is_admin INTEGER NOT NULL DEFAULT 0,
            is_super_admin INTEGER NOT NULL DEFAULT 0,
            created_at INTEGER NOT NULL,
            last_seen_at INTEGER
        );

        CREATE TABLE IF NOT EXISTS chats (
            id INTEGER PRIMARY KEY AUTOINCREMENT,
            kind TEXT NOT NULL CHECK(kind IN ('dm','group','channel')),
            title TEXT NOT NULL DEFAULT '',
            username TEXT UNIQUE COLLATE NOCASE,
            about TEXT NOT NULL DEFAULT '',
            owner_id INTEGER NOT NULL REFERENCES users(id),
            created_at INTEGER NOT NULL,
            updated_at INTEGER NOT NULL,
            ttl_period INTEGER NOT NULL DEFAULT 0
        );

        CREATE TABLE IF NOT EXISTS chat_members (
            chat_id INTEGER NOT NULL REFERENCES chats(id) ON DELETE CASCADE,
            user_id INTEGER NOT NULL REFERENCES users(id) ON DELETE CASCADE,
            role TEXT NOT NULL DEFAULT 'member',
            joined_at INTEGER NOT NULL,
            last_read_id INTEGER NOT NULL DEFAULT 0,
            last_read_at INTEGER NOT NULL DEFAULT 0,
            muted INTEGER NOT NULL DEFAULT 0,
            PRIMARY KEY (chat_id, user_id)
        );
        CREATE INDEX IF NOT EXISTS idx_cm_user ON chat_members(user_id);

        CREATE TABLE IF NOT EXISTS media (
            id INTEGER PRIMARY KEY AUTOINCREMENT,
            owner_id INTEGER NOT NULL REFERENCES users(id),
            filename TEXT NOT NULL,
            mime TEXT NOT NULL,
            size INTEGER NOT NULL,
            width INTEGER NOT NULL DEFAULT 0,
            height INTEGER NOT NULL DEFAULT 0,
            path TEXT NOT NULL,
            created_at INTEGER NOT NULL,
            logical_size INTEGER NOT NULL DEFAULT 0
        );

        CREATE TABLE IF NOT EXISTS messages (
            id INTEGER PRIMARY KEY AUTOINCREMENT,
            chat_id INTEGER NOT NULL REFERENCES chats(id) ON DELETE CASCADE,
            sender_id INTEGER NOT NULL REFERENCES users(id),
            type TEXT NOT NULL DEFAULT 'text',
            text TEXT NOT NULL DEFAULT '',
            media_id INTEGER REFERENCES media(id),
            video_media_id INTEGER REFERENCES media(id),
            reply_to_id INTEGER,
            grouped_id INTEGER,
            client_msg_id TEXT,
            created_at INTEGER NOT NULL,
            edited_at INTEGER,
            deleted_at INTEGER,
            deleted_by INTEGER,
            version INTEGER NOT NULL DEFAULT 1,
            ttl_seconds INTEGER NOT NULL DEFAULT 0,
            expires_at INTEGER,
            forward_from_chat_id INTEGER,
            forward_from_message_id INTEGER,
            forward_from_name TEXT NOT NULL DEFAULT '',
            forward_date INTEGER NOT NULL DEFAULT 0,
            forward_author TEXT NOT NULL DEFAULT '',
            silent INTEGER NOT NULL DEFAULT 0,
            scheduled_at INTEGER NOT NULL DEFAULT 0
        );
        CREATE INDEX IF NOT EXISTS idx_msg_chat ON messages(chat_id, id DESC);
        CREATE UNIQUE INDEX IF NOT EXISTS idx_msg_client
            ON messages(chat_id, sender_id, client_msg_id)
            WHERE client_msg_id IS NOT NULL;

        CREATE TABLE IF NOT EXISTS message_versions (
            message_id INTEGER NOT NULL REFERENCES messages(id) ON DELETE CASCADE,
            version INTEGER NOT NULL,
            text TEXT NOT NULL,
            editor_id INTEGER,
            created_at INTEGER NOT NULL,
            PRIMARY KEY (message_id, version)
        );

        CREATE TABLE IF NOT EXISTS message_reactions (
            message_id INTEGER NOT NULL REFERENCES messages(id) ON DELETE CASCADE,
            user_id INTEGER NOT NULL REFERENCES users(id) ON DELETE CASCADE,
            reaction TEXT NOT NULL,
            created_at INTEGER NOT NULL,
            PRIMARY KEY (message_id, user_id)
        );

        CREATE TABLE IF NOT EXISTS audit_settings (
            id INTEGER PRIMARY KEY CHECK(id = 1),
            admin_view_deleted INTEGER NOT NULL DEFAULT 1,
            admin_view_dm INTEGER NOT NULL DEFAULT 1,
            admin_view_group_chats INTEGER NOT NULL DEFAULT 1,
            delete_keep_original INTEGER NOT NULL DEFAULT 1,
            edit_history_public INTEGER NOT NULL DEFAULT 0,
            updated_at INTEGER NOT NULL
        );

        CREATE TABLE IF NOT EXISTS cloud_storage (
            user_id INTEGER NOT NULL REFERENCES users(id) ON DELETE CASCADE,
            key TEXT NOT NULL,
            value TEXT NOT NULL,
            updated_at INTEGER NOT NULL,
            PRIMARY KEY (user_id, key)
        );

        CREATE TABLE IF NOT EXISTS e2ee_vault (
            user_id INTEGER PRIMARY KEY REFERENCES users(id) ON DELETE CASCADE,
            blob TEXT NOT NULL,
            revision INTEGER NOT NULL DEFAULT 1,
            updated_at INTEGER NOT NULL
        );

        CREATE TABLE IF NOT EXISTS e2ee_devices (
            user_id INTEGER NOT NULL REFERENCES users(id) ON DELETE CASCADE,
            device_id TEXT NOT NULL,
            name TEXT NOT NULL DEFAULT '',
            platform TEXT NOT NULL DEFAULT '',
            public_key TEXT NOT NULL,
            created_at INTEGER NOT NULL,
            last_seen_at INTEGER NOT NULL,
            revoked_at INTEGER NOT NULL DEFAULT 0,
            PRIMARY KEY(user_id, device_id)
        );
        CREATE INDEX IF NOT EXISTS idx_e2ee_devices_user ON e2ee_devices(user_id, revoked_at);

        CREATE TABLE IF NOT EXISTS audit_logs (
            id INTEGER PRIMARY KEY AUTOINCREMENT,
            actor_id INTEGER,
            action TEXT NOT NULL,
            detail TEXT NOT NULL DEFAULT '',
            created_at INTEGER NOT NULL
        );
        CREATE INDEX IF NOT EXISTS idx_audit_logs_created ON audit_logs(id DESC);

        CREATE TABLE IF NOT EXISTS chat_admin_log (
            id INTEGER PRIMARY KEY AUTOINCREMENT,
            chat_id INTEGER NOT NULL,
            actor_id INTEGER NOT NULL,
            action TEXT NOT NULL,
            payload TEXT NOT NULL DEFAULT '{}',
            created_at INTEGER NOT NULL
        );
        CREATE INDEX IF NOT EXISTS idx_chat_admin_log_chat ON chat_admin_log(chat_id, id DESC);

        CREATE TABLE IF NOT EXISTS user_sync_state (
            user_id INTEGER PRIMARY KEY REFERENCES users(id) ON DELETE CASCADE,
            pts INTEGER NOT NULL
        );
        CREATE TABLE IF NOT EXISTS user_updates (
            user_id INTEGER NOT NULL REFERENCES users(id) ON DELETE CASCADE,
            pts INTEGER NOT NULL,
            payload TEXT NOT NULL,
            created_at INTEGER NOT NULL,
            PRIMARY KEY(user_id, pts)
        );
        CREATE INDEX IF NOT EXISTS idx_user_updates_created ON user_updates(created_at);

        "#,
    )?;

    let has_email = conn.prepare("PRAGMA table_info(users)")?
        .query_map([], |row| row.get::<_, String>(1))?
        .filter_map(Result::ok)
        .any(|name| name == "email");
    if !has_email {
        conn.execute("ALTER TABLE users ADD COLUMN email TEXT", [])?;
    }
    let user_cols: Vec<String> = conn.prepare("PRAGMA table_info(users)")?
        .query_map([], |row| row.get::<_, String>(1))?
        .filter_map(Result::ok)
        .collect();
    if !user_cols.iter().any(|c| c == "avatar_media_id") {
        conn.execute("ALTER TABLE users ADD COLUMN avatar_media_id INTEGER", [])?;
    }
    if !user_cols.iter().any(|c| c == "phone") {
        conn.execute("ALTER TABLE users ADD COLUMN phone TEXT", [])?;
    }
    if !user_cols.iter().any(|c| c == "birthday") {
        conn.execute("ALTER TABLE users ADD COLUMN birthday TEXT", [])?;
    }
    if !user_cols.iter().any(|c| c == "is_banned") {
        conn.execute("ALTER TABLE users ADD COLUMN is_banned INTEGER NOT NULL DEFAULT 0", [])?;
    }
    if !user_cols.iter().any(|c| c == "last_login_at") {
        conn.execute("ALTER TABLE users ADD COLUMN last_login_at INTEGER", [])?;
    }
    if !user_cols.iter().any(|c| c == "public_key") {
        conn.execute("ALTER TABLE users ADD COLUMN public_key TEXT NOT NULL DEFAULT ''", [])?;
    }
    if !user_cols.iter().any(|c| c == "auth_version") {
        conn.execute("ALTER TABLE users ADD COLUMN auth_version INTEGER NOT NULL DEFAULT 0", [])?;
    }
    let media_cols: Vec<String> = conn.prepare("PRAGMA table_info(media)")?
        .query_map([], |row| row.get::<_, String>(1))?
        .filter_map(Result::ok)
        .collect();
    if !media_cols.iter().any(|c| c == "width") {
        conn.execute("ALTER TABLE media ADD COLUMN width INTEGER NOT NULL DEFAULT 0", [])?;
    }
    if !media_cols.iter().any(|c| c == "height") {
        conn.execute("ALTER TABLE media ADD COLUMN height INTEGER NOT NULL DEFAULT 0", [])?;
    }
    if !media_cols.iter().any(|c| c == "encrypted") {
        conn.execute("ALTER TABLE media ADD COLUMN encrypted INTEGER NOT NULL DEFAULT 0", [])?;
    }
    if !media_cols.iter().any(|c| c == "duration") {
        conn.execute("ALTER TABLE media ADD COLUMN duration INTEGER NOT NULL DEFAULT 0", [])?;
    }
    if !media_cols.iter().any(|c| c == "logical_size") {
        conn.execute("ALTER TABLE media ADD COLUMN logical_size INTEGER NOT NULL DEFAULT 0", [])?;
    }
    // v32: E2EE media used to store encrypted body length (plain + 4 magic + 12 nonce + 16 tag).
    // Clients need the plaintext byte length for file downloads; migrate legacy rows once.
    conn.execute(
        "UPDATE media SET size = CASE WHEN encrypted != 0 AND size > 32 THEN size - 32 ELSE size END, logical_size = 1 WHERE logical_size = 0",
        [],
    )?;
    let chat_cols: Vec<String> = conn.prepare("PRAGMA table_info(chats)")?
        .query_map([], |row| row.get::<_, String>(1))?
        .filter_map(Result::ok)
        .collect();
    if !chat_cols.iter().any(|c| c == "ttl_period") {
        conn.execute("ALTER TABLE chats ADD COLUMN ttl_period INTEGER NOT NULL DEFAULT 0", [])?;
    }
    let msg_cols: Vec<String> = conn.prepare("PRAGMA table_info(messages)")?
        .query_map([], |row| row.get::<_, String>(1))?
        .filter_map(Result::ok)
        .collect();
    if !msg_cols.iter().any(|c| c == "video_media_id") {
        conn.execute("ALTER TABLE messages ADD COLUMN video_media_id INTEGER", [])?;
    }
    if !msg_cols.iter().any(|c| c == "ttl_seconds") {
        conn.execute("ALTER TABLE messages ADD COLUMN ttl_seconds INTEGER NOT NULL DEFAULT 0", [])?;
    }
    if !msg_cols.iter().any(|c| c == "expires_at") {
        conn.execute("ALTER TABLE messages ADD COLUMN expires_at INTEGER", [])?;
    }
    if !msg_cols.iter().any(|c| c == "grouped_id") {
        conn.execute("ALTER TABLE messages ADD COLUMN grouped_id INTEGER", [])?;
    }
    if !msg_cols.iter().any(|c| c == "pinned") {
        conn.execute("ALTER TABLE messages ADD COLUMN pinned INTEGER NOT NULL DEFAULT 0", [])?;
    }
    if !msg_cols.iter().any(|c| c == "pinned_at") {
        conn.execute("ALTER TABLE messages ADD COLUMN pinned_at INTEGER", [])?;
    }
    if !msg_cols.iter().any(|c| c == "pinned_by") {
        conn.execute("ALTER TABLE messages ADD COLUMN pinned_by INTEGER", [])?;
    }
    let cm_cols: Vec<String> = conn.prepare("PRAGMA table_info(chat_members)")?
        .query_map([], |row| row.get::<_, String>(1))?
        .filter_map(Result::ok)
        .collect();
    if !cm_cols.iter().any(|c| c == "last_read_at") {
        conn.execute("ALTER TABLE chat_members ADD COLUMN last_read_at INTEGER NOT NULL DEFAULT 0", [])?;
    }
    if !chat_cols.iter().any(|c| c == "settings") {
        conn.execute("ALTER TABLE chats ADD COLUMN settings TEXT NOT NULL DEFAULT '{}'", [])?;
    }
    if !cm_cols.iter().any(|c| c == "admin_rights") {
        conn.execute("ALTER TABLE chat_members ADD COLUMN admin_rights TEXT NOT NULL DEFAULT '{}'", [])?;
    }
    if !cm_cols.iter().any(|c| c == "banned_rights") {
        conn.execute("ALTER TABLE chat_members ADD COLUMN banned_rights TEXT NOT NULL DEFAULT '{}'", [])?;
    }
    if !cm_cols.iter().any(|c| c == "ban_until") {
        conn.execute("ALTER TABLE chat_members ADD COLUMN ban_until INTEGER NOT NULL DEFAULT 0", [])?;
    }
    if !cm_cols.iter().any(|c| c == "rank") {
        conn.execute("ALTER TABLE chat_members ADD COLUMN rank TEXT NOT NULL DEFAULT ''", [])?;
    }
    conn.execute_batch(
        "CREATE TABLE IF NOT EXISTS chat_bans (
            chat_id INTEGER NOT NULL,
            user_id INTEGER NOT NULL,
            rights TEXT NOT NULL DEFAULT '{}',
            until INTEGER NOT NULL DEFAULT 0,
            banned_by INTEGER NOT NULL,
            banned_at INTEGER NOT NULL,
            PRIMARY KEY(chat_id, user_id)
        );
        CREATE TABLE IF NOT EXISTS chat_join_requests (
            chat_id INTEGER NOT NULL,
            user_id INTEGER NOT NULL,
            created_at INTEGER NOT NULL,
            link TEXT NOT NULL DEFAULT '',
            PRIMARY KEY(chat_id, user_id)
        );
        CREATE TABLE IF NOT EXISTS chat_invites (
            chat_id INTEGER NOT NULL,
            link TEXT NOT NULL,
            token TEXT NOT NULL UNIQUE,
            admin_id INTEGER NOT NULL,
            date INTEGER NOT NULL,
            start_date INTEGER NOT NULL DEFAULT 0,
            expire_date INTEGER NOT NULL DEFAULT 0,
            usage_limit INTEGER NOT NULL DEFAULT 0,
            request_needed INTEGER NOT NULL DEFAULT 0,
            title TEXT NOT NULL DEFAULT '',
            revoked INTEGER NOT NULL DEFAULT 0,
            permanent INTEGER NOT NULL DEFAULT 0,
            PRIMARY KEY(chat_id, link)
        );
        CREATE TABLE IF NOT EXISTS chat_invite_importers (
            chat_id INTEGER NOT NULL,
            link TEXT NOT NULL,
            user_id INTEGER NOT NULL,
            date INTEGER NOT NULL,
            approved_by INTEGER NOT NULL DEFAULT 0,
            about TEXT NOT NULL DEFAULT '',
            PRIMARY KEY(chat_id, link, user_id)
        );
        CREATE TABLE IF NOT EXISTS message_hidden (
            user_id INTEGER NOT NULL,
            message_id INTEGER NOT NULL,
            hidden_at INTEGER NOT NULL,
            PRIMARY KEY(user_id, message_id)
        );
        CREATE TABLE IF NOT EXISTS forum_topics (
            chat_id INTEGER NOT NULL,
            id INTEGER NOT NULL,
            title TEXT NOT NULL,
            icon_color INTEGER NOT NULL DEFAULT 0,
            icon_emoji_id INTEGER NOT NULL DEFAULT 0,
            creator_id INTEGER NOT NULL,
            created_at INTEGER NOT NULL,
            closed INTEGER NOT NULL DEFAULT 0,
            hidden INTEGER NOT NULL DEFAULT 0,
            pinned INTEGER NOT NULL DEFAULT 0,
            pin_order INTEGER NOT NULL DEFAULT 0,
            top_message_id INTEGER NOT NULL DEFAULT 0,
            PRIMARY KEY (chat_id, id)
        );
        CREATE INDEX IF NOT EXISTS idx_forum_topics_chat ON forum_topics(chat_id, pinned DESC, pin_order);
        CREATE TABLE IF NOT EXISTS privacy_rules (
            user_id INTEGER NOT NULL,
            key TEXT NOT NULL,
            rules_json TEXT NOT NULL,
            updated_at INTEGER NOT NULL,
            PRIMARY KEY(user_id, key)
        );
        CREATE TABLE IF NOT EXISTS reports (
            id INTEGER PRIMARY KEY AUTOINCREMENT,
            reporter_id INTEGER NOT NULL,
            peer_id INTEGER NOT NULL,
            message_ids TEXT NOT NULL DEFAULT '[]',
            option_hex TEXT NOT NULL DEFAULT '',
            comment TEXT NOT NULL DEFAULT '',
            status TEXT NOT NULL DEFAULT 'open',
            created_at INTEGER NOT NULL
        );
        CREATE INDEX IF NOT EXISTS idx_reports_created ON reports(created_at DESC);
        CREATE TABLE IF NOT EXISTS saved_media (
            user_id INTEGER NOT NULL,
            kind TEXT NOT NULL,
            media_id INTEGER NOT NULL,
            created_at INTEGER NOT NULL,
            PRIMARY KEY(user_id, kind, media_id)
        );
        CREATE TABLE IF NOT EXISTS user_blocks (
            blocker_id INTEGER NOT NULL,
            blocked_id INTEGER NOT NULL,
            created_at INTEGER NOT NULL,
            PRIMARY KEY(blocker_id, blocked_id)
        );
        CREATE TABLE IF NOT EXISTS dialog_filters (
            user_id INTEGER NOT NULL,
            filter_id INTEGER NOT NULL,
            position INTEGER NOT NULL,
            title TEXT NOT NULL,
            emoticon TEXT,
            color INTEGER,
            title_noanimate INTEGER NOT NULL DEFAULT 0,
            contacts INTEGER NOT NULL DEFAULT 0,
            non_contacts INTEGER NOT NULL DEFAULT 0,
            groups INTEGER NOT NULL DEFAULT 0,
            broadcasts INTEGER NOT NULL DEFAULT 0,
            bots INTEGER NOT NULL DEFAULT 0,
            exclude_muted INTEGER NOT NULL DEFAULT 0,
            exclude_read INTEGER NOT NULL DEFAULT 0,
            exclude_archived INTEGER NOT NULL DEFAULT 0,
            include_peers TEXT NOT NULL DEFAULT '[]',
            exclude_peers TEXT NOT NULL DEFAULT '[]',
            pinned_peers TEXT NOT NULL DEFAULT '[]',
            updated_at INTEGER NOT NULL,
            PRIMARY KEY(user_id, filter_id)
        );",
    )?;
    let request_cols: Vec<String> = conn.prepare("PRAGMA table_info(chat_join_requests)")?
        .query_map([], |row| row.get::<_, String>(1))?
        .filter_map(Result::ok)
        .collect();
    if !request_cols.iter().any(|c| c == "link") {
        conn.execute("ALTER TABLE chat_join_requests ADD COLUMN link TEXT NOT NULL DEFAULT ''", [])?;
    }
    let message_cols: Vec<String> = conn.prepare("PRAGMA table_info(messages)")?
        .query_map([], |row| row.get::<_, String>(1))?
        .filter_map(Result::ok)
        .collect();
    for (name, ddl) in [
        ("forward_from_chat_id", "INTEGER"),
        ("forward_from_message_id", "INTEGER"),
        ("forward_from_name", "TEXT NOT NULL DEFAULT ''"),
        ("forward_date", "INTEGER NOT NULL DEFAULT 0"),
        ("forward_author", "TEXT NOT NULL DEFAULT ''"),
        ("silent", "INTEGER NOT NULL DEFAULT 0"),
        ("scheduled_at", "INTEGER NOT NULL DEFAULT 0"),
        ("topic_id", "INTEGER NOT NULL DEFAULT 0"),
        ("topic_action", "TEXT NOT NULL DEFAULT ''"),
    ] {
        if !message_cols.iter().any(|c| c == name) {
            conn.execute(&format!("ALTER TABLE messages ADD COLUMN {name} {ddl}"), [])?;
        }
    }
    let now = now_ms();
    conn.execute(
        "INSERT OR IGNORE INTO audit_settings (id, updated_at) VALUES (1, ?1)",
        params![now],
    )?;
    Ok(())
}

/// Starting PTS for each account's private update stream. Starting above legacy
/// placeholder states (which used pts=1) lets existing installs detect a gap and
/// catch up once, without any per-user migration step.
pub const SYNC_BASE_PTS: i64 = 1000;

pub fn ensure_sync_state(conn: &Connection, user_id: i64) -> rusqlite::Result<i64> {
    conn.execute(
        "INSERT OR IGNORE INTO user_sync_state (user_id, pts) VALUES (?1, ?2)",
        params![user_id, SYNC_BASE_PTS],
    )?;
    conn.query_row(
        "SELECT pts FROM user_sync_state WHERE user_id = ?1",
        params![user_id],
        |r| r.get(0),
    )
}

/// Public representation used in member lists, user lookups, chats and invite data.
/// Private contact/profile fields are deliberately omitted here.
pub fn user_json(row: &Row<'_>) -> rusqlite::Result<Value> {
    let mut out = user_json_full(row)?;
    if let Some(obj) = out.as_object_mut() {
        obj.remove("email");
        obj.remove("phone");
        obj.remove("birthday");
    }
    Ok(out)
}

/// Full representation, only for the authenticated user's own session/profile endpoints.
pub fn user_json_full(row: &Row<'_>) -> rusqlite::Result<Value> {
    let id: i64 = row.get("id")?;
    let username: String = row.get("username")?;
    let email: Option<String> = row.get("email")?;
    let display_name: String = row.get("display_name")?;
    let bio: String = row.get("bio")?;
    let is_admin: i64 = row.get("is_admin")?;
    let is_super_admin: i64 = row.get("is_super_admin")?;
    let created_at: i64 = row.get("created_at")?;
    let avatar_media_id: Option<i64> = row.get("avatar_media_id").unwrap_or(None);
    let phone: Option<String> = row.get("phone").unwrap_or(None);
    let birthday: Option<String> = row.get("birthday").unwrap_or(None);
    let last_seen_at: Option<i64> = row.get("last_seen_at").unwrap_or(None);
    let public_key: String = row.get::<_, Option<String>>("public_key").unwrap_or(None).unwrap_or_default();
    Ok(json!({
        "id": id,
        "username": username,
        "email": email,
        "phone": phone,
        "birthday": birthday,
        "displayName": if display_name.is_empty() { username_clone(row)? } else { display_name },
        "bio": bio,
        "avatarMediaId": avatar_media_id,
        "isAdmin": is_admin != 0,
        "isSuperAdmin": is_super_admin != 0,
        "createdAt": created_at,
        "lastSeenAt": last_seen_at,
        "publicKey": public_key
    }))
}

fn username_clone(row: &Row<'_>) -> rusqlite::Result<String> {
    row.get("username")
}

pub fn fetch_user(conn: &Connection, id: i64) -> rusqlite::Result<Option<Value>> {
    let mut stmt = conn.prepare("SELECT * FROM users WHERE id = ?1")?;
    let mut rows = stmt.query(params![id])?;
    match rows.next()? {
        Some(row) => Ok(Some(user_json(row)?)),
        None => Ok(None),
    }
}

pub fn fetch_self_user(conn: &Connection, id: i64) -> rusqlite::Result<Option<Value>> {
    let mut stmt = conn.prepare("SELECT * FROM users WHERE id = ?1")?;
    let mut rows = stmt.query(params![id])?;
    match rows.next()? {
        Some(row) => Ok(Some(user_json_full(row)?)),
        None => Ok(None),
    }
}

pub fn member_ids(conn: &Connection, chat_id: i64) -> rusqlite::Result<Vec<i64>> {
    let mut stmt = conn.prepare("SELECT user_id FROM chat_members WHERE chat_id = ?1 ORDER BY user_id")?;
    let rows = stmt.query_map(params![chat_id], |r| r.get::<_, i64>(0))?;
    rows.collect()
}

pub fn member_role(conn: &Connection, chat_id: i64, user_id: i64) -> rusqlite::Result<Option<String>> {
    conn.query_row(
        "SELECT role FROM chat_members WHERE chat_id = ?1 AND user_id = ?2",
        params![chat_id, user_id],
        |r| r.get(0),
    )
    .optional()
}

pub const ADMIN_RIGHT_KEYS: &[&str] = &[
    "changeInfo", "postMessages", "editMessages", "deleteMessages", "banUsers",
    "inviteUsers", "pinMessages", "addAdmins", "anonymous", "manageCall", "other",
    "manageTopics", "postStories", "editStories", "deleteStories",
    "manageDirectMessages", "manageRanks", "manageLinkedPeers", "manageWelcomeMessages",
];

pub const BANNED_RIGHT_KEYS: &[&str] = &[
    "viewMessages", "sendMessages", "sendMedia", "sendStickers", "sendGifs",
    "sendGames", "sendInline", "embedLinks", "sendPolls", "changeInfo",
    "inviteUsers", "pinMessages", "manageTopics", "sendPhotos", "sendVideos",
    "sendRoundvideos", "sendAudios", "sendVoices", "sendDocs", "sendPlain",
    "editRank", "sendReactions", "manageLinkedPeers",
];

pub fn default_chat_settings() -> Value {
    json!({
        "slowMode": 0,
        "participantsHidden": false,
        "joinToSend": false,
        "joinByRequest": false,
        "signatures": false,
        "noForwards": false,
        "reactionsMode": "all",
        "availableReactions": [],
        "defaultBannedRights": {},
        "wallpaper": Value::Null,
        "forum": false,
        "color": 0,
        "emojiStatusDocumentId": 0,
        "emojiStatusUntil": 0,
        "usernameActive": true,
        "discussionChatId": 0,
        "location": ""
    })
}

pub fn chat_settings(conn: &Connection, chat_id: i64) -> rusqlite::Result<Value> {
    let raw: Option<String> = conn
        .query_row("SELECT settings FROM chats WHERE id = ?1", params![chat_id], |r| r.get(0))
        .optional()?;
    let mut out = default_chat_settings();
    if let Some(obj) = raw.and_then(|s| serde_json::from_str::<Value>(&s).ok()).and_then(|v| v.as_object().cloned()) {
        for (k, v) in obj {
            out[k] = v;
        }
    }
    Ok(out)
}

pub fn save_chat_settings(conn: &Connection, chat_id: i64, settings: &Value) -> rusqlite::Result<()> {
    conn.execute(
        "UPDATE chats SET settings = ?1, updated_at = ?2 WHERE id = ?3",
        params![settings.to_string(), now_ms(), chat_id],
    )?;
    Ok(())
}

pub fn clean_rights(value: Option<&Value>, keys: &[&str]) -> Value {
    let mut out = serde_json::Map::new();
    if let Some(obj) = value.and_then(|v| v.as_object()) {
        for key in keys {
            if obj.get(*key).and_then(|v| v.as_bool()).unwrap_or(false) {
                out.insert((*key).to_string(), Value::Bool(true));
            }
        }
    }
    Value::Object(out)
}

pub fn parse_rights(raw: &str) -> Value {
    serde_json::from_str::<Value>(raw).unwrap_or_else(|_| json!({}))
}

pub fn default_admin_rights() -> Value {
    let mut obj = serde_json::Map::new();
    for key in ["changeInfo", "postMessages", "editMessages", "deleteMessages", "banUsers", "inviteUsers", "pinMessages", "manageTopics"] {
        obj.insert(key.to_string(), Value::Bool(true));
    }
    Value::Object(obj)
}

pub fn effective_admin_rights(conn: &Connection, chat_id: i64, user_id: i64) -> rusqlite::Result<Value> {
    let role: Option<String> = conn
        .query_row(
            "SELECT role FROM chat_members WHERE chat_id = ?1 AND user_id = ?2",
            params![chat_id, user_id],
            |r| r.get(0),
        )
        .optional()?;
    match role.as_deref() {
        Some("owner") => {
            let mut obj = serde_json::Map::new();
            for key in ADMIN_RIGHT_KEYS {
                obj.insert((*key).to_string(), Value::Bool(true));
            }
            Ok(Value::Object(obj))
        }
        Some("admin") => {
            let raw: String = conn
                .query_row(
                    "SELECT admin_rights FROM chat_members WHERE chat_id = ?1 AND user_id = ?2",
                    params![chat_id, user_id],
                    |r| r.get(0),
                )
                .optional()?
                .unwrap_or_else(|| "{}".to_string());
            Ok(clean_rights(Some(&parse_rights(&raw)), ADMIN_RIGHT_KEYS))
        }
        _ => Ok(json!({})),
    }
}

pub fn has_admin_right(conn: &Connection, chat_id: i64, user_id: i64, right: &str) -> rusqlite::Result<bool> {
    let role = member_role(conn, chat_id, user_id)?;
    if role.as_deref() == Some("owner") {
        return Ok(true);
    }
    if role.as_deref() != Some("admin") {
        return Ok(false);
    }
    Ok(effective_admin_rights(conn, chat_id, user_id)?
        .get(right)
        .and_then(|v| v.as_bool())
        .unwrap_or(false))
}

/// Restrictions that apply to `user_id` right now: chat-wide default banned rights
/// merged with the member's personal restrictions (ignored when expired).
pub fn effective_banned_rights(conn: &Connection, chat_id: i64, user_id: i64) -> rusqlite::Result<Value> {
    let role = member_role(conn, chat_id, user_id)?;
    if role.as_deref() == Some("owner") || role.as_deref() == Some("admin") {
        return Ok(json!({}));
    }
    let settings = chat_settings(conn, chat_id)?;
    let mut out = serde_json::Map::new();
    if let Some(default) = settings.get("defaultBannedRights").and_then(|v| v.as_object()) {
        for key in BANNED_RIGHT_KEYS {
            if default.get(*key).and_then(|v| v.as_bool()).unwrap_or(false) {
                out.insert((*key).to_string(), Value::Bool(true));
            }
        }
    }
    let personal: Option<(String, i64)> = conn
        .query_row(
            "SELECT banned_rights, ban_until FROM chat_members WHERE chat_id = ?1 AND user_id = ?2",
            params![chat_id, user_id],
            |r| Ok((r.get(0)?, r.get(1)?)),
        )
        .optional()?;
    if let Some((raw, until)) = personal {
        if until == 0 || until > now_ms() {
            let value = clean_rights(Some(&parse_rights(&raw)), BANNED_RIGHT_KEYS);
            if let Some(obj) = value.as_object() {
                for (k, v) in obj {
                    if v.as_bool().unwrap_or(false) {
                        out.insert(k.clone(), Value::Bool(true));
                    }
                }
            }
        }
    }
    Ok(Value::Object(out))
}

pub fn media_json(conn: &Connection, media_id: Option<i64>) -> rusqlite::Result<Value> {
    let Some(mid) = media_id else { return Ok(Value::Null); };
    let mut stmt = conn.prepare("SELECT id, filename, mime, size, width, height, duration, encrypted FROM media WHERE id = ?1")?;
    let mut rows = stmt.query(params![mid])?;
    if let Some(r) = rows.next()? {
        Ok(json!({
            "id": r.get::<_, i64>(0)?,
            "filename": r.get::<_, String>(1)?,
            "mime": r.get::<_, String>(2)?,
            "size": r.get::<_, i64>(3)?,
            "width": r.get::<_, i64>(4)?,
            "height": r.get::<_, i64>(5)?,
            "duration": r.get::<_, i64>(6)?,
            "encrypted": r.get::<_, i64>(7).unwrap_or(0) != 0,
            "url": format!("/api/v1/media/{}", mid)
        }))
    } else {
        Ok(Value::Null)
    }
}

pub fn reactions_json(conn: &Connection, message_id: i64) -> rusqlite::Result<Vec<Value>> {
    let mut stmt = conn.prepare(
        "SELECT reaction, COUNT(*) AS c, GROUP_CONCAT(user_id) AS u, MIN(created_at) AS first_at \
         FROM message_reactions WHERE message_id = ?1 GROUP BY reaction ORDER BY first_at, reaction",
    )?;
    let rows = stmt.query_map(params![message_id], |r| {
        let reaction: String = r.get(0)?;
        let count: i64 = r.get(1)?;
        let users_raw: String = r.get(2)?;
        let user_ids: Vec<i64> = users_raw
            .split(',')
            .filter_map(|x| x.parse::<i64>().ok())
            .collect();
        Ok(json!({ "reaction": reaction, "count": count, "userIds": user_ids }))
    })?;
    Ok(rows.filter_map(|x| x.ok()).collect())
}

pub fn message_json(conn: &Connection, message_id: i64, include_versions: bool) -> rusqlite::Result<Option<Value>> {
    let mut stmt = conn.prepare(
        "SELECT m.*, u.username AS sender_username, u.display_name AS sender_display_name, u.avatar_media_id AS sender_avatar_media_id, u.public_key AS sender_public_key \
         FROM messages m JOIN users u ON u.id = m.sender_id WHERE m.id = ?1",
    )?;
    let mut rows = stmt.query(params![message_id])?;
    let Some(r) = rows.next()? else { return Ok(None); };
    let id: i64 = r.get("id")?;
    let chat_id: i64 = r.get("chat_id")?;
    let sender_id: i64 = r.get("sender_id")?;
    let msg_type: String = r.get("type")?;
    let text: String = r.get("text")?;
    let media_id: Option<i64> = r.get("media_id")?;
    let video_media_id: Option<i64> = r.get("video_media_id").unwrap_or(None);
    let reply_to_id: Option<i64> = r.get("reply_to_id")?;
    let grouped_id: Option<i64> = r.get("grouped_id").unwrap_or(None);
    let client_msg_id: Option<String> = r.get("client_msg_id")?;
    let created_at: i64 = r.get("created_at")?;
    let edited_at: Option<i64> = r.get("edited_at")?;
    let deleted_at: Option<i64> = r.get("deleted_at")?;
    let deleted_by: Option<i64> = r.get("deleted_by")?;
    let version: i64 = r.get("version")?;
    let ttl_stored: i64 = r.get("ttl_seconds").unwrap_or(0);
    let expires_at: Option<i64> = r.get("expires_at").unwrap_or(None);
    let now_ts = now_ms();
    if let Some(exp) = expires_at {
        if exp <= now_ts {
            return Ok(None);
        }
    }
    let ttl_remaining = match expires_at {
        Some(exp) => ((exp - now_ts + 999) / 1000).max(0),
        None => 0,
    };
    let sender_username: String = r.get("sender_username")?;
    let sender_display_name: String = r.get("sender_display_name")?;
    let sender_name = if sender_display_name.is_empty() { sender_username.clone() } else { sender_display_name };
    let media = media_json(conn, media_id)?;
    let video_media = media_json(conn, video_media_id)?;
    let is_deleted = deleted_at.is_some();
    let mut out = json!({
        "id": id,
        "chatId": chat_id,
        "senderId": sender_id,
        "sender": {
            "id": sender_id,
            "username": sender_username,
            "displayName": sender_name.clone(),
            "avatarMediaId": r.get::<_, Option<i64>>("sender_avatar_media_id")?,
            "publicKey": r.get::<_, Option<String>>("sender_public_key").unwrap_or(None).unwrap_or_default()
        },
        "type": msg_type,
        "text": if is_deleted && !include_versions { Value::Null } else { json!(text) },
        "media": if is_deleted && !include_versions { Value::Null } else { media },
        "videoMediaId": video_media_id,
        "videoMedia": if is_deleted && !include_versions { Value::Null } else { video_media },
        "replyToId": reply_to_id,
        "groupedId": grouped_id,
        "clientMsgId": client_msg_id,
        "createdAt": created_at,
        "ttlSeconds": if expires_at.is_some() { ttl_remaining } else { ttl_stored },
        "ttlPeriod": ttl_stored,
        "expiresAt": expires_at,
        "editedAt": edited_at,
        "deletedAt": deleted_at,
        "deletedBy": deleted_by,
        "isDeleted": is_deleted,
        "version": version,
        "pinned": r.get::<_, i64>("pinned").unwrap_or(0) != 0,
        "pinnedAt": r.get::<_, Option<i64>>("pinned_at").unwrap_or(None),
        "forwardFromChatId": r.get::<_, Option<i64>>("forward_from_chat_id").unwrap_or(None),
        "forwardFromMessageId": r.get::<_, Option<i64>>("forward_from_message_id").unwrap_or(None),
        "forwardFromName": r.get::<_, String>("forward_from_name").unwrap_or_default(),
        "forwardDate": r.get::<_, i64>("forward_date").unwrap_or(0),
        "forwardAuthor": r.get::<_, String>("forward_author").unwrap_or_default(),
        "silent": r.get::<_, i64>("silent").unwrap_or(0) != 0,
        "scheduledAt": r.get::<_, i64>("scheduled_at").unwrap_or(0),
        "topicId": r.get::<_, i64>("topic_id").unwrap_or(0),
        "topicAction": r.get::<_, String>("topic_action").unwrap_or_default(),
        "reactions": reactions_json(conn, id)?
    });
    if let Ok(kind) = conn.query_row("SELECT kind FROM chats WHERE id = ?1", params![chat_id], |r| r.get::<_, String>(0)) {
        if kind != "dm" {
            let settings = chat_settings(conn, chat_id)?;
            if settings["signatures"].as_bool().unwrap_or(false) {
                out["postAuthor"] = json!(sender_name);
            }
            if settings["noForwards"].as_bool().unwrap_or(false) {
                out["noForwards"] = json!(true);
            }
        }
    }
    if include_versions {
        let mut vs = conn.prepare(
            "SELECT v.version, v.text, v.editor_id, v.created_at, COALESCE(u.public_key, '') \
             FROM message_versions v LEFT JOIN users u ON u.id = v.editor_id \
             WHERE v.message_id = ?1 ORDER BY v.version",
        )?;
        let list: Vec<Value> = vs
            .query_map(params![message_id], |vr| {
                Ok(json!({
                    "version": vr.get::<_, i64>(0)?,
                    "text": vr.get::<_, String>(1)?,
                    "editorId": vr.get::<_, Option<i64>>(2)?,
                    "createdAt": vr.get::<_, i64>(3)?,
                    "publicKey": vr.get::<_, String>(4)?
                }))
            })?
            .filter_map(|x| x.ok())
            .collect();
        out["versions"] = Value::Array(list);
        out["originalText"] = json!(text);
    }
    Ok(Some(out))
}

pub fn chat_json(conn: &Connection, chat_id: i64, viewer_id: i64) -> rusqlite::Result<Option<Value>> {
    let now_ts = now_ms();
    let _ = conn.execute("DELETE FROM messages WHERE expires_at IS NOT NULL AND expires_at <= ?1", params![now_ts]);
    let mut stmt = conn.prepare("SELECT * FROM chats WHERE id = ?1")?;
    let mut rows = stmt.query(params![chat_id])?;
    let Some(r) = rows.next()? else { return Ok(None); };
    let id: i64 = r.get("id")?;
    let kind: String = r.get("kind")?;
    let title: String = r.get("title")?;
    let username: Option<String> = r.get("username")?;
    let about: String = r.get("about")?;
    let owner_id: i64 = r.get("owner_id")?;
    let created_at: i64 = r.get("created_at")?;
    let updated_at: i64 = r.get("updated_at")?;
    let ttl_period: i64 = r.get("ttl_period").unwrap_or(0);
    let settings = chat_settings(conn, id)?;

    let member_count: i64 = conn.query_row(
        "SELECT COUNT(*) FROM chat_members WHERE chat_id = ?1",
        params![id],
        |x| x.get(0),
    )?;
    let role: Option<String> = conn
        .query_row(
            "SELECT role FROM chat_members WHERE chat_id = ?1 AND user_id = ?2",
            params![id, viewer_id],
            |x| x.get(0),
        )
        .optional()?;
    let last_read_id: i64 = conn
        .query_row(
            "SELECT last_read_id FROM chat_members WHERE chat_id = ?1 AND user_id = ?2",
            params![id, viewer_id],
            |x| x.get(0),
        )
        .optional()?
        .unwrap_or(0);
    let unread: i64 = if role.is_some() {
        conn.query_row(
            "SELECT COUNT(*) FROM messages WHERE chat_id = ?1 AND deleted_at IS NULL AND id > ?2 AND sender_id != ?3 AND (expires_at IS NULL OR expires_at > ?4) AND (scheduled_at = 0 OR scheduled_at <= ?4)",
            params![id, last_read_id, viewer_id, now_ts],
            |x| x.get(0),
        )?
    } else {
        0
    };
    let my_rights = if role.is_some() { effective_admin_rights(conn, id, viewer_id)? } else { json!({}) };
    let my_banned = if role.is_some() { effective_banned_rights(conn, id, viewer_id)? } else { json!({}) };
    let peer_last_read_id: Option<i64> = conn
        .query_row(
            "SELECT MIN(last_read_id) FROM chat_members WHERE chat_id = ?1 AND user_id != ?2",
            params![id, viewer_id],
            |x| x.get::<_, Option<i64>>(0),
        )
        .optional()?
        .flatten();
    let peer_last_read_at: i64 = conn
        .query_row(
            "SELECT COALESCE(MAX(last_read_at), 0) FROM chat_members WHERE chat_id = ?1 AND user_id != ?2",
            params![id, viewer_id],
            |x| x.get::<_, Option<i64>>(0),
        )
        .optional()?
        .flatten()
        .unwrap_or(0);
    let last_message_id: Option<i64> = conn
        .query_row(
            "SELECT id FROM messages WHERE chat_id = ?1 AND deleted_at IS NULL AND (expires_at IS NULL OR expires_at > ?2) AND (scheduled_at = 0 OR scheduled_at <= ?2) ORDER BY id DESC LIMIT 1",
            params![id, now_ts],
            |x| x.get(0),
        )
        .optional()?;
    let last_message = match last_message_id {
        Some(mid) => message_json(conn, mid, false)?.unwrap_or(Value::Null),
        None => Value::Null,
    };

    let mut display_title = title.clone();
    let mut dm_peer: Option<Value> = None;
    if kind == "dm" {
        let other: Option<Value> = conn
            .query_row(
                "SELECT u.* FROM chat_members cm JOIN users u ON u.id = cm.user_id \
                 WHERE cm.chat_id = ?1 AND cm.user_id != ?2 LIMIT 1",
                params![id, viewer_id],
                |ur| user_json(ur),
            )
            .optional()?;
        dm_peer = match other {
            Some(u) => Some(u),
            None => conn
                .query_row(
                    "SELECT * FROM users WHERE id = ?1",
                    params![viewer_id],
                    |ur| user_json(ur),
                )
                .optional()?,
        };
        if let Some(u) = &dm_peer {
            display_title = u["displayName"].as_str().unwrap_or("").to_string();
        }
    }
    let mut out = json!({
        "id": id,
        "kind": kind,
        "title": display_title,
        "rawTitle": title,
        "username": username,
        "about": about,
        "ownerId": owner_id,
        "createdAt": created_at,
        "updatedAt": updated_at,
        "ttlPeriod": ttl_period,
        "slowMode": settings["slowMode"],
        "participantsHidden": settings["participantsHidden"],
        "joinToSend": settings["joinToSend"],
        "joinByRequest": settings["joinByRequest"],
        "signatures": settings["signatures"],
        "noForwards": settings["noForwards"],
        "reactionsMode": settings["reactionsMode"],
        "availableReactions": settings["availableReactions"],
        "defaultBannedRights": settings["defaultBannedRights"],
        "wallpaper": settings["wallpaper"],
        "forum": settings["forum"],
        "color": settings["color"],
        "emojiStatusDocumentId": settings["emojiStatusDocumentId"],
        "emojiStatusUntil": settings["emojiStatusUntil"],
        "usernameActive": settings["usernameActive"],
        "discussionChatId": settings["discussionChatId"],
        "location": settings["location"],
        "settings": settings,
        "memberCount": member_count,
        "myRole": role,
        "myRights": my_rights,
        "myBannedRights": my_banned,
        "lastReadId": last_read_id,
        "peerLastReadId": peer_last_read_id.unwrap_or(last_message_id.unwrap_or(0)),
        "peerLastReadAt": peer_last_read_at,
        "unreadCount": unread,
        "lastMessage": last_message
    });
    if kind == "dm" {
        out["peer"] = dm_peer.unwrap_or(Value::Null);
    }
    Ok(Some(out))
}

/// Strip member-only fields from a chat record that is being returned to a
/// non-member (public channel preview/search). Admin serializers intentionally
/// keep using the full chat record after passing their own authorisation.
pub fn redact_public_chat(mut out: Value) -> Value {
    out["lastMessage"] = Value::Null;
    out["myRights"] = json!({});
    out["myBannedRights"] = json!({});
    out["lastReadId"] = json!(0);
    out["peerLastReadId"] = json!(0);
    out["peerLastReadAt"] = json!(0);
    out["unreadCount"] = json!(0);
    if let Some(obj) = out.as_object_mut() {
        for key in ["settings", "defaultBannedRights", "wallpaper", "discussionChatId"] {
            obj.remove(key);
        }
    }
    out
}

pub fn write_audit_log(conn: &Connection, actor_id: Option<i64>, action: &str, detail: &str) {
    let actor = actor_id.map(|v| v.to_string()).unwrap_or_else(|| "-".to_string());
    crate::log::info("AUDIT", format!("actor={} action={} detail={}", actor, action, detail));
    let _ = conn.execute(
        "INSERT INTO audit_logs (actor_id, action, detail, created_at) VALUES (?1, ?2, ?3, ?4)",
        params![actor_id, action, detail, now_ms()],
    );
}

/// Append a structured, chat-scoped administrator event for channels and supergroups.
/// The detail is intentionally JSON so the protocol adapter can build typed TL events.
pub fn write_chat_admin_event(conn: &Connection, chat_id: i64, actor_id: i64, action: &str, payload: Value) {
    let _ = conn.execute(
        "INSERT INTO chat_admin_log (chat_id, actor_id, action, payload, created_at) VALUES (?1, ?2, ?3, ?4, ?5)",
        params![chat_id, actor_id, action, payload.to_string(), now_ms()],
    );
}

pub fn audit_config_json(conn: &Connection) -> rusqlite::Result<Value> {
    conn.query_row(
        "SELECT admin_view_deleted, admin_view_dm, admin_view_group_chats, delete_keep_original, edit_history_public, updated_at \
         FROM audit_settings WHERE id = 1",
        [],
        |r| {
            Ok(json!({
                "adminViewDeleted": r.get::<_, i64>(0)? != 0,
                "adminViewDm": r.get::<_, i64>(1)? != 0,
                "adminViewGroupChats": r.get::<_, i64>(2)? != 0,
                "deleteKeepOriginal": r.get::<_, i64>(3)? != 0,
                "editHistoryPublic": r.get::<_, i64>(4)? != 0,
                "updatedAt": r.get::<_, i64>(5)?
            }))
        },
    )
}
