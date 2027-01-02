use axum::http::StatusCode;
use axum::response::{IntoResponse, Response};
use axum::Json;
use serde_json::json;

#[derive(Debug)]
pub struct ApiError {
    pub status: StatusCode,
    pub code: &'static str,
    pub message: String,
    /// Suppress the per-error API log line. Callers must log a deduplicated/rate-limited
    /// diagnostic themselves when they return a quiet error.
    pub silent: bool,
}

impl ApiError {
    pub fn new(status: StatusCode, code: &'static str, message: impl Into<String>) -> Self {
        Self { status, code, message: message.into(), silent: false }
    }
    pub fn silent(mut self) -> Self { self.silent = true; self }
    pub fn bad_request(m: impl Into<String>) -> Self { Self::new(StatusCode::BAD_REQUEST, "bad_request", m) }
    pub fn unauthorized(m: impl Into<String>) -> Self { Self::new(StatusCode::UNAUTHORIZED, "unauthorized", m) }
    pub fn password_changed(m: impl Into<String>) -> Self { Self::new(StatusCode::UNAUTHORIZED, "password_changed", m) }
    pub fn device_revoked(m: impl Into<String>) -> Self { Self::new(StatusCode::UNAUTHORIZED, "device_revoked", m) }
    pub fn forbidden(m: impl Into<String>) -> Self { Self::new(StatusCode::FORBIDDEN, "forbidden", m) }
    pub fn not_found(m: impl Into<String>) -> Self { Self::new(StatusCode::NOT_FOUND, "not_found", m) }
    pub fn conflict(m: impl Into<String>) -> Self { Self::new(StatusCode::CONFLICT, "conflict", m) }
    pub fn internal(m: impl Into<String>) -> Self { Self::new(StatusCode::INTERNAL_SERVER_ERROR, "internal", m) }
}

impl IntoResponse for ApiError {
    fn into_response(self) -> Response {
        if !self.silent {
            let level = if self.status.is_server_error() {
                crate::log::Level::Error
            } else {
                crate::log::Level::Warn
            };
            crate::log::write(level, "API", format!("{} {}: {}", self.status.as_u16(), self.code, self.message));
        }
        (self.status, Json(json!({ "error": { "code": self.code, "message": self.message } }))).into_response()
    }
}

impl From<rusqlite::Error> for ApiError {
    fn from(e: rusqlite::Error) -> Self {
        tracing_error(&e.to_string());
        ApiError::internal("database error")
    }
}

fn tracing_error(msg: &str) {
    crate::log::error("DB", msg);
}

pub type ApiResult<T> = Result<T, ApiError>;
