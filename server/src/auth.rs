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
    /// Set for tokens issued to a registered E2EE device. Legacy account-wide
    /// tokens (issued by login/register before device registration) have no
    /// device and remain valid for the auth/device-registration endpoints.
    pub device_id: Option<String>,
}

#[derive(Debug, Serialize, Deserialize)]
struct Claims {
    sub: i64,
    iat: i64,
    exp: i64,
    /// Password generation. Tokens issued before this field existed have version 0.
    #[serde(default)]
    ver: i64,
    /// Device id for device-bound tokens. Older clients omit it.
    #[serde(default, skip_serializing_if = "Option::is_none")]
    did: Option<String>,
}

const TOKEN_TTL_MS: i64 = 90 * 24 * 3600 * 1000;

pub fn issue_token(secret: &str, user_id: i64, auth_version: i64) -> String {
    issue_token_for_device(secret, user_id, auth_version, None)
}

pub fn issue_device_token(secret: &str, user_id: i64, auth_version: i64, device_id: &str) -> String {
    issue_token_for_device(secret, user_id, auth_version, Some(device_id))
}

fn issue_token_for_device(secret: &str, user_id: i64, auth_version: i64, did: Option<&str>) -> String {
    let now = now_ms();
    let claims = Claims {
        sub: user_id,
        iat: now,
        exp: now + TOKEN_TTL_MS,
        ver: auth_version,
        did: did.map(str::to_string),
    };
    sign_claims(secret, &claims)
}

fn sign_claims(secret: &str, claims: &Claims) -> String {
    let payload = URL_SAFE_NO_PAD.encode(serde_json::to_vec(claims).unwrap_or_default());
    let mut mac = HmacSha256::new_from_slice(secret.as_bytes()).expect("hmac key");
    mac.update(payload.as_bytes());
    let sig = URL_SAFE_NO_PAD.encode(mac.finalize().into_bytes());
    format!("{payload}.{sig}")
}

pub fn verify_token(secret: &str, token: &str) -> Option<(i64, i64, Option<String>)> {
    let (payload, sig) = token.split_once('.')?;
    let sig_bytes = URL_SAFE_NO_PAD.decode(sig).ok()?;
    let mut mac = HmacSha256::new_from_slice(secret.as_bytes()).ok()?;
    mac.update(payload.as_bytes());
    mac.verify_slice(&sig_bytes).ok()?;
    let raw = URL_SAFE_NO_PAD.decode(payload).ok()?;
    let claims: Claims = serde_json::from_slice(&raw).ok()?;
    if now_ms() >= claims.exp {
        return None;
    }
    Some((claims.sub, claims.ver, claims.did))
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
                device_id: None,
            })
        },
    )
    .optional()?
    .ok_or_else(|| ApiError::unauthorized("user no longer exists"))
}

pub fn auth_from_token(token: &str, conn: &Connection, secret: &str) -> ApiResult<AuthUser> {
    let (uid, ver, did) = verify_token(secret, token).ok_or_else(|| ApiError::unauthorized("invalid or expired token"))?;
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
    if let Some(ref device_id) = did {
        let active: Option<i64> = conn
            .query_row(
                "SELECT 1 FROM e2ee_devices WHERE user_id = ?1 AND device_id = ?2 AND revoked_at = 0",
                params![uid, device_id],
                |r| r.get(0),
            )
            .optional()?;
        if active.is_none() {
            return Err(ApiError::device_revoked("this device has been removed; please sign in again"));
        }
    }
    let mut user = load_auth_user(conn, uid)?;
    user.device_id = did;
    Ok(user)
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


#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn signed_tokens_are_bound_to_secret_and_expiry() {
        let token = issue_token("unit-secret", 7, 3);
        assert_eq!(verify_token("unit-secret", &token), Some((7, 3, None)));
        assert!(verify_token("another-secret", &token).is_none());

        let now = now_ms();
        let expired = sign_claims("unit-secret", &Claims { sub: 7, iat: now - 2_000, exp: now - 1_000, ver: 3, did: None });
        assert!(verify_token("unit-secret", &expired).is_none());
    }
}
