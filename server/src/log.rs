use std::io::{self, IsTerminal, Write};
use std::sync::Mutex;
use std::time::{SystemTime, UNIX_EPOCH};

#[derive(Clone, Copy)]
pub enum Level {
    Info,
    Warn,
    Error,
}

impl Level {
    fn label(self) -> &'static str {
        match self {
            Level::Info => "INFO",
            Level::Warn => "WARN",
            Level::Error => "ERROR",
        }
    }

    fn color(self) -> &'static str {
        match self {
            Level::Info => "\x1b[1;32m",  // bold green
            Level::Warn => "\x1b[1;33m",  // bold yellow
            Level::Error => "\x1b[1;31m", // bold red
        }
    }
}

const RESET: &str = "\x1b[0m";
const DIM: &str = "\x1b[90m";       // gray timestamp
const MODULE: &str = "\x1b[36m";    // cyan module tag

static WRITE_LOCK: Mutex<()> = Mutex::new(());

pub fn write(level: Level, tag: &str, message: impl AsRef<str>) {
    let _guard = WRITE_LOCK.lock().unwrap_or_else(|e| e.into_inner());
    let mut msg = message.as_ref().replace('\r', " ").replace('\n', " | ");
    if msg.trim().is_empty() {
        msg = "-".to_string();
    }

    let ts = timestamp_cst();
    let line = if color_enabled() {
        format!(
            "{DIM}[{ts}]{RESET} {}[{label}]{RESET} {MODULE}[{tag}]{RESET} {msg}\n",
            level.color(),
            label = level.label(),
        )
    } else {
        format!("[{ts}] [{label}] [{tag}] {msg}\n", label = level.label())
    };

    let stdout = io::stdout();
    let mut out = stdout.lock();
    let _ = out.write_all(line.as_bytes());
    let _ = out.flush();
}

pub fn info(tag: &str, message: impl AsRef<str>) {
    write(Level::Info, tag, message);
}

pub fn warn(tag: &str, message: impl AsRef<str>) {
    write(Level::Warn, tag, message);
}

pub fn error(tag: &str, message: impl AsRef<str>) {
    write(Level::Error, tag, message);
}

fn color_enabled() -> bool {
    if let Ok(mode) = std::env::var("MYGRAM_LOG_COLOR") {
        match mode.trim().to_ascii_lowercase().as_str() {
            "always" | "on" | "1" | "true" | "yes" => return true,
            "never" | "off" | "0" | "false" | "no" => return false,
            _ => {}
        }
    }
    if std::env::var_os("NO_COLOR").is_some() {
        return false;
    }
    io::stdout().is_terminal()
}

fn timestamp_cst() -> String {
    let now = SystemTime::now().duration_since(UNIX_EPOCH).unwrap_or_default();
    let total_secs = now.as_secs() as i64 + 8 * 3600;
    let days = total_secs.div_euclid(86400);
    let secs = total_secs.rem_euclid(86400);
    let (year, month, day) = civil_from_days(days);
    format!(
        "{:04}-{:02}-{:02} {:02}:{:02}:{:02}.{:03}",
        year,
        month,
        day,
        secs / 3600,
        (secs % 3600) / 60,
        secs % 60,
        now.subsec_millis()
    )
}

fn civil_from_days(days_since_epoch: i64) -> (i64, u32, u32) {
    let z = days_since_epoch + 719468;
    let era = if z >= 0 { z } else { z - 146096 } / 146097;
    let doe = (z - era * 146097) as u64;
    let yoe = (doe - doe / 1460 + doe / 36524 - doe / 146096) / 365;
    let y = yoe as i64 + era * 400;
    let doy = doe - (365 * yoe + yoe / 4 - yoe / 100);
    let mp = (5 * doy + 2) / 153;
    let d = doy - (153 * mp + 2) / 5 + 1;
    let m = if mp < 10 { mp + 3 } else { mp - 9 };
    (y + if m <= 2 { 1 } else { 0 }, m as u32, d as u32)
}