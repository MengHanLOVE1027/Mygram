use axum::extract::{Path, Query, State};
use axum::http::{header, HeaderMap, HeaderValue};
use axum::response::{IntoResponse, Response};
use axum::Json;
use rusqlite::{params, OptionalExtension};
use serde::Deserialize;
use serde_json::{json, Value};
use sha2::{Digest, Sha256};

use crate::auth::{auth_from_headers, require_admin, require_super_admin};
use crate::error::{ApiError, ApiResult};
use crate::repo::{now_ms, write_audit_log};
use crate::AppState;

fn version_json(_conn: &rusqlite::Connection, row: &rusqlite::Row<'_>) -> rusqlite::Result<Value> {
    let id: i64 = row.get("id")?;
    let media_id: Option<i64> = row.get("media_id")?;
    Ok(json!({
        "id": id,
        "versionCode": row.get::<_, i64>("version_code")?,
        "versionName": row.get::<_, String>("version_name")?,
        "changelog": row.get::<_, String>("changelog")?,
        "mandatory": row.get::<_, i64>("mandatory")? != 0,
        "mediaId": media_id,
        "size": row.get::<_, i64>("size")?,
        "sha256": row.get::<_, String>("sha256")?,
        "published": row.get::<_, i64>("published")? != 0,
        "createdBy": row.get::<_, Option<i64>>("created_by")?,
        "createdByName": row.get::<_, Option<String>>("creator_name")?,
        "createdAt": row.get::<_, i64>("created_at")?,
        "url": if media_id.is_some() { json!(format!("/api/v1/app/download/{}", id)) } else { Value::Null },
        "mediaUrl": media_id.map(|m| format!("/api/v1/media/{}", m))
    }))
}

pub async fn admin_list_versions(
    State(state): State<AppState>,
    headers: HeaderMap,
) -> ApiResult<Json<Value>> {
    let conn = state.db.lock().unwrap();
    let auth = auth_from_headers(&headers, &conn, &state.secret)?;
    require_admin(&auth)?;
    let mut stmt = conn.prepare(
        "SELECT v.*, u.username AS creator_name FROM app_versions v LEFT JOIN users u ON u.id = v.created_by \
         ORDER BY v.version_code DESC, v.id DESC",
    )?;
    let versions: Vec<Value> = stmt
        .query_map([], |r| version_json(&conn, r))?
        .filter_map(|x| x.ok())
        .collect();
    Ok(Json(json!({ "versions": versions })))
}

#[derive(Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct CreateVersionReq {
    pub version_code: i64,
    pub version_name: String,
    pub changelog: Option<String>,
    pub mandatory: Option<bool>,
    pub media_id: i64,
    pub published: Option<bool>,
}

pub async fn admin_create_version(
    State(state): State<AppState>,
    headers: HeaderMap,
    Json(req): Json<CreateVersionReq>,
) -> ApiResult<Json<Value>> {
    let conn = state.db.lock().unwrap();
    let auth = auth_from_headers(&headers, &conn, &state.secret)?;
    require_super_admin(&auth)?;
    if req.version_code <= 0 {
        return Err(ApiError::bad_request("versionCode must be positive"));
    }
    let version_name = req.version_name.trim().to_string();
    if version_name.is_empty() || version_name.len() > 64 {
        return Err(ApiError::bad_request("versionName must be 1-64 chars"));
    }
    let changelog = req.changelog.unwrap_or_default();
    if changelog.chars().count() > 6000 {
        return Err(ApiError::bad_request("changelog is too long"));
    }
    let media: Option<(String, String, i64)> = conn
        .query_row("SELECT path, mime, size FROM media WHERE id = ?1", params![req.media_id], |r| {
            Ok((r.get(0)?, r.get(1)?, r.get(2)?))
        })
        .optional()?;
    let Some((path, _mime, size)) = media else {
        return Err(ApiError::bad_request("mediaId not found; upload the APK first"));
    };
    let data = std::fs::read(&path).map_err(|_| ApiError::bad_request("uploaded APK file is missing on disk"))?;
    let mut hasher = Sha256::new();
    hasher.update(&data);
    let sha256 = hex::encode(hasher.finalize());
    let actual_size = data.len() as i64;
    let _ = size;
    let mandatory = req.mandatory.unwrap_or(false) as i64;
    let published = req.published.unwrap_or(true) as i64;
    conn.execute(
        "INSERT INTO app_versions (version_code, version_name, changelog, mandatory, media_id, sha256, size, published, created_by, created_at) \
         VALUES (?1, ?2, ?3, ?4, ?5, ?6, ?7, ?8, ?9, ?10)",
        params![req.version_code, version_name, changelog, mandatory, req.media_id, sha256, actual_size, published, auth.id, now_ms()],
    )
    .map_err(|e| {
        if e.to_string().contains("UNIQUE") {
            ApiError::conflict("this versionCode already exists")
        } else {
            ApiError::from(e)
        }
    })?;
    let vid = conn.last_insert_rowid();
    write_audit_log(
        &conn,
        Some(auth.id),
        "admin.version.create",
        &format!("id:{vid} code:{} name:{} published:{}", req.version_code, version_name, published != 0),
    );
    let mut stmt = conn.prepare(
        "SELECT v.*, u.username AS creator_name FROM app_versions v LEFT JOIN users u ON u.id = v.created_by WHERE v.id = ?1",
    )?;
    let version = stmt.query_row(params![vid], |r| version_json(&conn, r))?;
    Ok(Json(json!({ "version": version })))
}

#[derive(Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct PatchVersionReq {
    pub published: Option<bool>,
    pub mandatory: Option<bool>,
    pub changelog: Option<String>,
}

pub async fn admin_patch_version(
    State(state): State<AppState>,
    headers: HeaderMap,
    Path(id): Path<i64>,
    Json(req): Json<PatchVersionReq>,
) -> ApiResult<Json<Value>> {
    let conn = state.db.lock().unwrap();
    let auth = auth_from_headers(&headers, &conn, &state.secret)?;
    require_super_admin(&auth)?;
    let row: Option<(i64, i64, String)> = conn
        .query_row("SELECT published, mandatory, changelog FROM app_versions WHERE id = ?1", params![id], |r| {
            Ok((r.get(0)?, r.get(1)?, r.get(2)?))
        })
        .optional()?;
    let Some((old_pub, old_mand, old_log)) = row else { return Err(ApiError::not_found("version not found")); };
    let changelog = req.changelog.unwrap_or(old_log);
    if changelog.chars().count() > 6000 {
        return Err(ApiError::bad_request("changelog is too long"));
    }
    let published = req.published.unwrap_or(old_pub != 0) as i64;
    let mandatory = req.mandatory.unwrap_or(old_mand != 0) as i64;
    conn.execute(
        "UPDATE app_versions SET published = ?1, mandatory = ?2, changelog = ?3 WHERE id = ?4",
        params![published, mandatory, changelog, id],
    )?;
    write_audit_log(&conn, Some(auth.id), "admin.version.update", &format!("id:{id} published:{published} mandatory:{mandatory}"));
    let mut stmt = conn.prepare(
        "SELECT v.*, u.username AS creator_name FROM app_versions v LEFT JOIN users u ON u.id = v.created_by WHERE v.id = ?1",
    )?;
    let version = stmt.query_row(params![id], |r| version_json(&conn, r))?;
    Ok(Json(json!({ "version": version })))
}

pub async fn admin_delete_version(
    State(state): State<AppState>,
    headers: HeaderMap,
    Path(id): Path<i64>,
) -> ApiResult<Json<Value>> {
    let conn = state.db.lock().unwrap();
    let auth = auth_from_headers(&headers, &conn, &state.secret)?;
    require_super_admin(&auth)?;
    let changed = conn.execute("DELETE FROM app_versions WHERE id = ?1", params![id])?;
    if changed == 0 {
        return Err(ApiError::not_found("version not found"));
    }
    write_audit_log(&conn, Some(auth.id), "admin.version.delete", &format!("id:{id}"));
    Ok(Json(json!({ "ok": true })))
}

#[derive(Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct UpdateQuery {
    pub version_code: Option<i64>,
}

pub async fn app_update(
    State(state): State<AppState>,
    Query(q): Query<UpdateQuery>,
) -> ApiResult<Json<Value>> {
    let conn = state.db.lock().unwrap();
    let row: Option<Value> = {
        let mut stmt = conn.prepare(
            "SELECT v.*, u.username AS creator_name FROM app_versions v LEFT JOIN users u ON u.id = v.created_by \
             WHERE v.published != 0 ORDER BY v.version_code DESC, v.id DESC LIMIT 1",
        )?;
        stmt.query_row([], |r| version_json(&conn, r)).optional()?
    };
    let current = q.version_code.unwrap_or(0);
    let update_available = row
        .as_ref()
        .and_then(|v| v["versionCode"].as_i64())
        .map(|latest| latest > current)
        .unwrap_or(false);
    let latest = if update_available { row.clone().unwrap_or(Value::Null) } else { Value::Null };
    Ok(Json(json!({
        "updateAvailable": update_available,
        "currentVersionCode": current,
        "latest": latest,
        "time": now_ms()
    })))
}

pub async fn app_download(
    State(state): State<AppState>,
    Path(id): Path<i64>,
) -> ApiResult<Response> {
    let conn = state.db.lock().unwrap();
    let rec: Option<(String, i64, Option<i64>, i64)> = conn
        .query_row(
            "SELECT version_name, version_code, media_id, published FROM app_versions WHERE id = ?1",
            params![id],
            |r| Ok((r.get(0)?, r.get(1)?, r.get(2)?, r.get(3)?)),
        )
        .optional()?;
    let Some((version_name, version_code, media_id, published)) = rec else {
        return Err(ApiError::not_found("version not found"));
    };
    if published == 0 {
        return Err(ApiError::not_found("version is not published"));
    }
    let Some(media_id) = media_id else {
        return Err(ApiError::not_found("APK file is not attached to this version"));
    };
    let path: Option<String> = conn
        .query_row("SELECT path FROM media WHERE id = ?1", params![media_id], |r| r.get(0))
        .optional()?;
    drop(conn);
    let Some(path) = path else { return Err(ApiError::not_found("APK file has been deleted")); };
    let data = std::fs::read(&path).map_err(|_| ApiError::not_found("APK file missing on disk"))?;
    let mut resp = data.into_response();
    resp.headers_mut().insert(header::CONTENT_TYPE, HeaderValue::from_static("application/vnd.android.package-archive"));
    let safe_name = format!("Mygram-{}-{}.apk", version_name.replace(' ', "_"), version_code);
    if let Ok(v) = HeaderValue::from_str(&format!("attachment; filename=\"{}\"", safe_name)) {
        resp.headers_mut().insert(header::CONTENT_DISPOSITION, v);
    }
    Ok(resp)
}