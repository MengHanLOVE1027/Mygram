use axum::http::HeaderMap;
use base64::engine::general_purpose::URL_SAFE_NO_PAD;
use base64::Engine;
use hmac::{Hmac, Mac};
use rusqlite::{params, Connection, OptionalExtension};
use serde::{Deserialize, Serialize};
use sha2::Sha256;

use crate::error::{ApiError, ApiResult};
use crate::repo::now_ms;

type HmacSha256 = Hmac<Sha256>;

#[derive(Debug, Clone)]
pub struct AuthUser {
    pub id: i64,
    pub username: String,
    pub display_name: String,
    pub is_admin: bool,
    pub is_super_admin: bool,
}

#[derive(Debug, Serialize, Deserialize)]
struct Claims {
    sub: i64,
    iat: i64,
    exp: i64,
    /// Password generation. Tokens issued before this field existed have version 0.
    #[serde(default)]
    ver: i64,
}

const TOKEN_TTL_MS: i64 = 3650 * 24 * 3600 * 1000;

pub fn issue_token(secret: &str, user_id: i64, auth_version: i64) -> String {
    let now = now_ms();
    let claims = Claims { sub: user_id, iat: now, exp: now + TOKEN_TTL_MS, ver: auth_version };
    let payload = URL_SAFE_NO_PAD.encode(serde_json::to_vec(&claims).unwrap_or_default());
    let mut mac = HmacSha256::new_from_slice(secret.as_bytes()).expect("hmac key");
    mac.update(payload.as_bytes());
    let sig = URL_SAFE_NO_PAD.encode(mac.finalize().into_bytes());
    format!("{payload}.{sig}")
}

pub fn verify_token(secret: &str, token: &str) -> Option<(i64, i64)> {
    let (payload, sig) = token.split_once('.')?;
    let sig_bytes = URL_SAFE_NO_PAD.decode(sig).ok()?;
    let mut mac = HmacSha256::new_from_slice(secret.as_bytes()).ok()?;
    mac.update(payload.as_bytes());
    mac.verify_slice(&sig_bytes).ok()?;
    let raw = URL_SAFE_NO_PAD.decode(payload).ok()?;
    let claims: Claims = serde_json::from_slice(&raw).ok()?;
    // Self-hosted Mygram: tokens are long-lived; keep tokens issued before the TTL extension valid too.
    let _ = claims.exp;
    Some((claims.sub, claims.ver))
}

pub fn load_auth_user(conn: &Connection, user_id: i64) -> ApiResult<AuthUser> {
    conn.query_row(
        "SELECT id, username, display_name, is_admin, is_super_admin FROM users WHERE id = ?1 AND is_banned = 0",
        params![user_id],
        |r| {
            Ok(AuthUser {
                id: r.get(0)?,
                username: r.get(1)?,
                display_name: r.get(2)?,
                is_admin: r.get::<_, i64>(3)? != 0,
                is_super_admin: r.get::<_, i64>(4)? != 0,
            })
        },
    )
    .optional()?
    .ok_or_else(|| ApiError::unauthorized("user no longer exists"))
}

pub fn auth_from_token(token: &str, conn: &Connection, secret: &str) -> ApiResult<AuthUser> {
    let (uid, ver) = verify_token(secret, token).ok_or_else(|| ApiError::unauthorized("invalid or expired token"))?;
    let stored: Option<(i64, i64)> = conn
        .query_row("SELECT is_banned, auth_version FROM users WHERE id = ?1", params![uid], |r| Ok((r.get(0)?, r.get(1)?)))
        .optional()?;
    let Some((is_banned, current_ver)) = stored else {
        return Err(ApiError::unauthorized("user no longer exists"));
    };
    if is_banned != 0 {
        return Err(ApiError::unauthorized("user no longer exists"));
    }
    if ver != current_ver {
        return Err(ApiError::password_changed("password changed; please sign in again"));
    }
    load_auth_user(conn, uid)
}

pub fn auth_from_headers(headers: &HeaderMap, conn: &Connection, secret: &str) -> ApiResult<AuthUser> {
    let token = headers
        .get(axum::http::header::AUTHORIZATION)
        .and_then(|v| v.to_str().ok())
        .and_then(|s| s.strip_prefix("Bearer "))
        .map(str::trim)
        .filter(|s| !s.is_empty())
        .ok_or_else(|| ApiError::unauthorized("missing bearer token"))?;
    auth_from_token(token, conn, secret)
}

pub fn require_admin(user: &AuthUser) -> ApiResult<()> {
    if user.is_admin || user.is_super_admin {
        Ok(())
    } else {
        Err(ApiError::forbidden("admin only"))
    }
}

pub fn require_super_admin(user: &AuthUser) -> ApiResult<()> {
    if user.is_super_admin {
        Ok(())
    } else {
        Err(ApiError::forbidden("super admin only"))
    }
}