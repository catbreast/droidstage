//! commd — droidstage communications daemon (DESIGN.md §2/§3).
//!
//! The phone's sole network endpoint, running as root in the Debian
//! container. Three transports feed ONE dispatcher + ledger, so TTL and
//! idempotency hold no matter which path a command arrives on:
//!   A. relay  — outbound WSS to the CF relay (wire-compatible with the
//!      legacy agent protocol: hello / cmd_ack / result(+chunk) / ping).
//!   B. tailnet — TCP listener on the tailnet interface, newline JSON.
//!   C. local  — TCP listener on 127.0.0.1 for the NSH app; the app
//!      registers with app_hello and receives forwarded app-role tools.
//!
//! Tools owned here: ping, status, shell, shell.check / privilege.status,
//! linux.exec, linux.status, lock.unlock, files.* (with a chat-side
//! approval gate for write-overwrite/delete), approvals.*,
//! vscreen.tap/swipe/key/launch/see (direct to the vscreen core on
//! 127.0.0.1:8399). Everything else forwards to the app.
//! notify stays in the app: `cmd notification post` never reaches the
//! shade on this phone (ColorOS), so commd cannot post a recorded
//! notification — see the 2026-12-06 audit correction.

mod protocol;

use futures_util::{SinkExt, StreamExt};
use protocol::{Claim, Command, Ledger, Response, Status};
use serde::Deserialize;
use std::collections::HashMap;
use std::path::{Path, PathBuf};
use std::sync::{Arc, Mutex, RwLock};
use std::time::{SystemTime, UNIX_EPOCH};
use tokio::io::{AsyncBufReadExt, AsyncWriteExt, BufReader};
use tokio::net::{TcpListener, TcpStream};
use tokio::sync::{mpsc, oneshot, Semaphore};
use tokio_tungstenite::tungstenite::client::IntoClientRequest;
use tokio_tungstenite::tungstenite::Message;

// ---------------- config ----------------

#[derive(Debug, Deserialize)]
pub struct Config {
    /// Relay base URL, e.g. "https://relay.example.com". Empty disables path A.
    #[serde(default)]
    pub base: String,
    /// Device token for the relay / tailnet auth. From the config file
    /// (mode 600) only; never logged.
    pub token: String,
    pub device: String,
    /// Tailnet listen addr, e.g. "100.64.0.2:18710". Empty disables path B.
    #[serde(default)]
    pub tailnet_bind: String,
    /// Local listen addr for the NSH app.
    #[serde(default = "default_local_bind")]
    pub local_bind: String,
    /// Shared token for the local app channel.
    pub local_token: String,
    #[serde(default = "default_outbox")]
    pub outbox_dir: String,
}

fn default_local_bind() -> String { "127.0.0.1:18711".into() }
fn default_outbox() -> String { "outbox".into() }

fn now_ms() -> i64 {
    SystemTime::now().duration_since(UNIX_EPOCH).map(|d| d.as_millis() as i64).unwrap_or(0)
}

fn log(msg: &str) {
    eprintln!("[commd {}] {}", now_ms(), msg);
}

// ---------------- shared state ----------------

type Responder = Arc<dyn Fn(Response) + Send + Sync>;

pub struct State {
    cfg: Config,
    ledger: Ledger,
    groups: HashMap<String, Arc<Semaphore>>,
    /// App endpoint (local path): frame writer + in-flight forwards.
    app_tx: RwLock<Option<mpsc::Sender<String>>>,
    app_pending: Mutex<HashMap<String, oneshot::Sender<Response>>>,
    /// On-demand wake: single-flight guard + last-attempt timestamp (ms),
    /// so concurrent forwards don't stampede thaw attempts.
    wake_lock: tokio::sync::Mutex<()>,
    wake_last_ms: Mutex<i64>,
    /// Relay writer channel while connected.
    relay_tx: RwLock<Option<mpsc::Sender<String>>>,
    relay_chunk1: RwLock<bool>,
    /// 0.3.2: in-memory per-tool call counter (status exposes it; the
    /// audit found no historical call log anywhere, so commd counts
    /// from here on — zero disk I/O).
    tool_counts: Mutex<HashMap<String, u64>>,
    /// 0.3.2: vscreen.see frame cache (base64 + meta + core hash) so
    /// part>0 slices don't re-fetch; mirrors the app's frameCache.
    frame_cache: Mutex<Option<FrameCache>>,
    /// 0.3.2: vscreen core token (read from the app's droidstage prefs,
    /// refreshed on 401). Never logged.
    core_token: Mutex<Option<String>>,
    /// 0.3.2: last seen vscreen displayId (from elements/core answers),
    /// for tap/swipe/key/launch results that mirror the app's shape.
    display_id: Mutex<Option<i64>>,
    /// 0.3.2: files.write/delete approval gate (replaces the app's
    /// on-phone ApprovalStore cards with chat-side approval):
    /// pending requests + recent outcomes, 10 min expiry.
    pending_approvals: Mutex<HashMap<String, PendingApproval>>,
    recent_approvals: Mutex<Vec<ApprovalRecord>>,
    /// Blackout-curtain session started by lock.unlock: deadline (epoch ms)
    /// at which commd relocks if the curtain is still up. None = no session
    /// (owner dismissed it, curtain.hide was called, or never started).
    curtain_deadline_ms: Mutex<Option<i64>>,
    /// 0.3.5: unified UI session (curtain + vscreen + was_locked) with
    /// 5 min idle auto-cleanup and 15 min hard cap.
    session: Mutex<SessionState>,
}

const SESSION_IDLE_MS: i64 = 5 * 60_000;
const SESSION_MAX_MS: i64 = 15 * 60_000;

#[derive(Default, Clone)]
struct SessionState {
    active: bool,
    generation: u64,
    was_locked: bool,
    vscreen_up: bool,
    curtain_up: bool,
    started_ms: i64,
    last_activity_ms: i64,
}

/// 0.3.2: cached vscreen frame for the chunked see protocol.
struct FrameCache {
    b64: String,
    meta: serde_json::Value,
    hash: String,
}

/// 0.3.2: one parked files.write/delete request awaiting chat approval.
#[derive(Clone)]
struct PendingApproval {
    id: String,
    tool: String,
    args: serde_json::Value,
    desc: String,
    created_ms: i64,
}

/// 0.3.2: outcome of a decided approval (approved/denied/expired).
#[derive(Clone)]
struct ApprovalRecord {
    approval_id: String,
    tool: String,
    desc: String,
    state: String,
    created_ms: i64,
    decided_ms: i64,
    result: Option<serde_json::Value>,
}

impl State {
    fn new(cfg: Config) -> Self {
        let mut groups = HashMap::new();
        for g in ["sys_urgent", "shell_shared", "ui_exclusive", "app_long", "app_general"] {
            groups.insert(g.to_string(), Arc::new(Semaphore::new(protocol::group_limit(g))));
        }
        Self {
            cfg, ledger: Ledger::new(), groups,
            app_tx: RwLock::new(None), app_pending: Mutex::new(HashMap::new()),
            wake_lock: tokio::sync::Mutex::new(()), wake_last_ms: Mutex::new(0),
            relay_tx: RwLock::new(None), relay_chunk1: RwLock::new(false),
            tool_counts: Mutex::new(HashMap::new()),
            frame_cache: Mutex::new(None),
            core_token: Mutex::new(None),
            display_id: Mutex::new(None),
            pending_approvals: Mutex::new(HashMap::new()),
            recent_approvals: Mutex::new(Vec::new()),
            curtain_deadline_ms: Mutex::new(None),
            session: Mutex::new(SessionState::default()),
        }
    }
    fn semaphore(&self, group: &str) -> Arc<Semaphore> {
        self.groups.get(group).or_else(|| self.groups.get("app_general")).unwrap().clone()
    }
    // ---- outbox (relay path only): result persists until result_ack ----
    fn outbox_put(&self, resp: &Response) {
        let dir = PathBuf::from(&self.cfg.outbox_dir);
        let _ = std::fs::create_dir_all(&dir);
        let tmp = dir.join(format!(".{}.tmp", resp.id));
        let dst = dir.join(format!("{}.json", resp.id));
        if std::fs::write(&tmp, serde_json::to_string(resp).unwrap_or_default()).is_ok() {
            let _ = std::fs::rename(&tmp, &dst);
        }
    }
    fn outbox_ack(&self, id: &str) {
        let _ = std::fs::remove_file(PathBuf::from(&self.cfg.outbox_dir).join(format!("{id}.json")));
    }
    fn outbox_pending(&self) -> Vec<Response> {
        let dir = PathBuf::from(&self.cfg.outbox_dir);
        let mut out = Vec::new();
        if let Ok(rd) = std::fs::read_dir(&dir) {
            for e in rd.flatten() {
                let p = e.path();
                if p.extension().map(|x| x == "json").unwrap_or(false) {
                    if let Ok(text) = std::fs::read_to_string(&p) {
                        if let Ok(r) = serde_json::from_str::<Response>(&text) { out.push(r); }
                    }
                }
            }
        }
        out
    }
}

// ---------------- tools ----------------

fn cap_str(s: &str, n: usize) -> (String, bool) {
    if s.chars().count() <= n { return (s.to_string(), false); }
    let mut out: String = s.chars().take(n).collect();
    out.push_str("\n…[truncated]");
    (out, true)
}

fn out_limit(args: &serde_json::Value, stream: bool, default: usize) -> usize {
    let mo = args.get("max_output").and_then(|v| v.as_i64()).unwrap_or(0);
    if mo > 0 { return (mo as usize).clamp(200, 1_000_000); }
    if stream { 1_000_000 } else { default }
}

// ---------------- 0.3.2 helpers: base64, jpeg, files guard ----------------

const B64_ALPHABET: &[u8; 64] = b"ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/";

/// Hand-rolled base64 (no new deps; std has none). Used to smuggle
/// arbitrary file text through the host shell for files.write, and to
/// decode the vscreen core's jpeg_base64 for dimension parsing.
fn b64_encode(data: &[u8]) -> String {
    let mut out = String::with_capacity((data.len() + 2) / 3 * 4);
    for chunk in data.chunks(3) {
        let b = [chunk[0], *chunk.get(1).unwrap_or(&0), *chunk.get(2).unwrap_or(&0)];
        let n = ((b[0] as u32) << 16) | ((b[1] as u32) << 8) | b[2] as u32;
        out.push(B64_ALPHABET[(n >> 18) as usize & 63] as char);
        out.push(B64_ALPHABET[(n >> 12) as usize & 63] as char);
        out.push(if chunk.len() > 1 { B64_ALPHABET[(n >> 6) as usize & 63] as char } else { '=' });
        out.push(if chunk.len() > 2 { B64_ALPHABET[n as usize & 63] as char } else { '=' });
    }
    out
}

fn b64_decode(s: &str) -> Result<Vec<u8>, String> {
    let mut table = [255u8; 256];
    for (i, &c) in B64_ALPHABET.iter().enumerate() { table[c as usize] = i as u8; }
    let clean: Vec<u8> = s.bytes().filter(|b| *b != b'\n' && *b != b'\r' && *b != b' ' && *b != b'\t').collect();
    if clean.len() % 4 != 0 { return Err("bad_base64_len".into()); }
    let mut out = Vec::with_capacity(clean.len() / 4 * 3);
    for chunk in clean.chunks(4) {
        let mut vals = [0u8; 4];
        let mut pad = 0;
        for (i, &c) in chunk.iter().enumerate() {
            if c == b'=' { pad += 1; vals[i] = 0; }
            else {
                let v = table[c as usize];
                if v == 255 { return Err("bad_base64_char".into()); }
                vals[i] = v;
            }
        }
        let n = ((vals[0] as u32) << 18) | ((vals[1] as u32) << 12) | ((vals[2] as u32) << 6) | vals[3] as u32;
        out.push((n >> 16) as u8);
        if pad < 2 { out.push((n >> 8) as u8); }
        if pad < 1 { out.push(n as u8); }
    }
    Ok(out)
}

/// JPEG width/height from the SOF0/SOF1/SOF2 marker (no image lib).
/// Returns (width, height). The vscreen core hands us a full JPEG and
/// commd reports its true dims with scale 1.0 instead of the app's
/// Bitmap downscale (the callers map coords with imgWidth/imgHeight/scale).
fn jpeg_dimensions(data: &[u8]) -> Option<(u32, u32)> {
    if data.len() < 4 || data[0] != 0xFF || data[1] != 0xD8 { return None; }
    let mut i = 2usize;
    while i + 9 < data.len() {
        if data[i] != 0xFF { i += 1; continue; }
        let marker = data[i + 1];
        if marker == 0xD8 || marker == 0xD9 || (0xD0..=0xD7).contains(&marker) { i += 2; continue; }
        let len = ((data[i + 2] as usize) << 8) | data[i + 3] as usize;
        if len < 2 || i + len + 2 > data.len() { return None; }
        if matches!(marker, 0xC0 | 0xC1 | 0xC2) {
            let h = ((data[i + 5] as u32) << 8) | data[i + 6] as u32;
            let w = ((data[i + 7] as u32) << 8) | data[i + 8] as u32;
            if w > 0 && h > 0 { return Some((w, h)); }
            return None;
        }
        i += 2 + len;
    }
    None
}

/// files.* guard roots, verbatim from the app's Files.guard():
/// sdcard, the app's own files dir, the app's external files dir.
/// The app derives them from Context; the package name is fixed, so
/// commd hardcodes the same three roots.
const FILES_ROOTS: [&str; 3] = [
    "/storage/emulated/0",
    "/data/data/io.github.catbreast.droidstage/files",
    "/storage/emulated/0/Android/data/io.github.catbreast.droidstage/files",
];

/// Mirror of Files.isInside: equal to the root, or under root + "/".
/// The separator check is what stops /data/local/droidstage-work_evil.
fn is_inside(canon: &str, root: &str) -> bool {
    canon == root || canon.starts_with(&format!("{root}/"))
}

fn files_guard_check(canon: &str) -> Result<(), String> {
    if FILES_ROOTS.iter().any(|r| is_inside(canon, r)) { Ok(()) } else {
        Err(format!("path_not_allowed: {canon}"))
    }
}

async fn run_argv(argv: &[String], timeout_s: u64) -> Result<(i32, String, String), String> {
    let mut cmd = tokio::process::Command::new(&argv[0]);
    cmd.args(&argv[1..]).kill_on_drop(true);
    let fut = cmd.output();
    match tokio::time::timeout(std::time::Duration::from_secs(timeout_s), fut).await {
        Ok(Ok(out)) => Ok((out.status.code().unwrap_or(-1),
                           String::from_utf8_lossy(&out.stdout).into_owned(),
                           String::from_utf8_lossy(&out.stderr).into_owned())),
        Ok(Err(e)) => Err(format!("spawn_failed: {e}")),
        Err(_) => Err(format!("shell_timeout_{timeout_s}s")),
    }
}

fn host_sh_argv(script: &str) -> Vec<String> {
    if Path::new("/system/bin/sh").exists() {
        vec!["/system/bin/sh".into(), "-c".into(), script.into()]
    } else if Path::new("/proc/1/root/system/bin/sh").exists() {
        vec!["nsenter".into(), "-t".into(), "1".into(), "-m".into(), "chroot".into(),
             "/proc/1/root".into(), "/system/bin/sh".into(), "-c".into(), script.into()]
    } else {
        vec!["/bin/sh".into(), "-c".into(), script.into()] // dev fallback (sandbox)
    }
}

/// Host-side unlock script (lock.unlock, integrated from app Lock.java).
/// Same input sequence the app used (wake, swipe up, PIN digits, enter),
/// but the PIN is read INSIDE this shell from the app's private prefs
/// (/data/data/io.github.catbreast.droidstage/shared_prefs/droidstage.xml, key
/// unlock_pin) — it never enters commd memory, the command channel, or
/// any log. Prints exactly one status word on stdout: ALREADY /
/// NO_PIN / NO_SIZE / UNLOCKED / STILL_LOCKED. One attempt, no retry
/// (Gatekeeper throttles wrong PINs).
const UNLOCK_SCRIPT: &str = r#"if dumpsys trust 2>/dev/null | grep -q 'deviceLocked=0'; then echo ALREADY; exit 0; fi
PIN=$(grep -o 'name="unlock_pin">[^<]*' /data/data/io.github.catbreast.droidstage/shared_prefs/droidstage.xml 2>/dev/null | cut -d'>' -f2)
if ! printf %s "$PIN" | grep -Eq '^[0-9]{4,8}$'; then echo NO_PIN; exit 0; fi
SIZE=$(wm size 2>/dev/null | grep -o '[0-9][0-9]*x[0-9][0-9]*' | head -1)
W=${SIZE%x*}; H=${SIZE#*x}
if [ -z "$W" ] || [ -z "$H" ]; then echo NO_SIZE; exit 0; fi
X=$((W/2)); Y1=$((H*85/100)); Y2=$((H*35/100))
KEYS=""
i=0; while [ $i -lt ${#PIN} ]; do d=$(printf %s "$PIN" | cut -c $((i+1))); KEYS="$KEYS $((7 + d))"; i=$((i+1)); done
input keyevent 224
sleep 0.6
input swipe $X $Y1 $X $Y2 200
sleep 0.8
input keyevent $KEYS 66
t=0
while [ $t -lt 7 ]; do
  sleep 0.3
  if dumpsys trust 2>/dev/null | grep -q 'deviceLocked=0'; then echo UNLOCKED; exit 0; fi
  t=$((t+1))
done
echo STILL_LOCKED"#;

/// Outcome of the host-side unlock script (single status word on stdout).
#[derive(Debug, PartialEq)]
enum UnlockOutcome { Already, Unlocked, StillLocked, NoPin, NoSize, Unknown }

fn unlock_outcome(stdout: &str) -> UnlockOutcome {
    let w = stdout.trim();
    if w.contains("ALREADY") { UnlockOutcome::Already }
    else if w.contains("STILL_LOCKED") { UnlockOutcome::StillLocked }
    else if w.contains("UNLOCKED") { UnlockOutcome::Unlocked }
    else if w.contains("NO_PIN") { UnlockOutcome::NoPin }
    else if w.contains("NO_SIZE") { UnlockOutcome::NoSize }
    else { UnlockOutcome::Unknown }
}

/// One-shot thaw + relaunch of the app bridge. Same thaw_once logic as
/// droidstage-thawkeeper.sh (cgroup v2 freeze write 0 for the app UID + its
/// pid groups, then start-foreground-service), but runs once and exits.
/// The UID is resolved live from /data/data — it differs per phone.
/// 0.3.1: also thaws the v1 freezer (ColorOS/Hans deep sleep,
/// /dev/freezer/*/freezer.state -> THAWED) — the same two-handed pattern
/// the meal watch revival and the thawkeeper already use; v2 alone does
/// not unfreeze an app stuck in /dev/freezer/socfreq_ds (observed on ColorOS).
const WAKE_SCRIPT: &str = r#"PKG=io.github.catbreast.droidstage
UIDM=$(stat -c %u /data/data/$PKG 2>/dev/null)
[ -z "$UIDM" ] && { echo NO_UID; exit 0; }
unfreeze_node() {
  [ -r "$1" ] || return
  read -r val < "$1" 2>/dev/null || return
  [ "$val" != "0" ] && echo 0 > "$1" 2>/dev/null
}
unfreeze_node "/sys/fs/cgroup/apps/uid_$UIDM/cgroup.freeze"
unfreeze_node "/sys/fs/cgroup/uid_$UIDM/cgroup.freeze"
for f in /sys/fs/cgroup/apps/uid_"$UIDM"/pid_*/cgroup.freeze /sys/fs/cgroup/uid_"$UIDM"/pid_*/cgroup.freeze; do unfreeze_node "$f"; done
for f in /dev/freezer/*/freezer.state; do echo THAWED > "$f" 2>/dev/null; done
timeout 5 am start-foreground-service -n "$PKG/.LocalBridgeService" >/dev/null 2>&1
echo WAKE_DONE uid=$UIDM"#;

/// Thaw the app + relaunch its bridge, then wait up to 12s for the app
/// channel to come back. Single-flight (one wake at a time) with a 10s
/// cooldown on the script itself — a call inside the cooldown still waits
/// for the channel, it just doesn't re-run the thaw script. The 12s wait
/// covers the observed cold start (am start -> service bind -> app_hello
/// took ~10s on one device). On a BFU/locked phone the start-foreground-service
/// is a no-op and this returns false — the caller then reports the
/// original error instead of hanging.
async fn wake_app(state: &Arc<State>) -> bool {
    let _guard = state.wake_lock.lock().await;
    let skip_script = {
        let mut last = state.wake_last_ms.lock().unwrap();
        let skip = now_ms() - *last < 10_000;
        if !skip {
            *last = now_ms();
        }
        skip
    };
    if skip_script {
        log("wake: within cooldown, waiting for channel only");
    } else {
        log("wake: thaw + start LocalBridgeService");
        match run_argv(&host_sh_argv(WAKE_SCRIPT), 15).await {
            Ok((_, out, _)) => log(&format!("wake: script -> {}", out.trim())),
            Err(e) => log(&format!("wake: script failed: {e}")),
        }
    }
    for _ in 0..120 {
        if state.app_tx.read().unwrap().is_some() { return true; }
        tokio::time::sleep(std::time::Duration::from_millis(100)).await;
    }
    state.app_tx.read().unwrap().is_some()
}

// ---------------- 0.3.2: files.* via host shell ----------------

/// Single-quote a string for safe embedding in a host shell script.
fn sh_quote(s: &str) -> String {
    format!("'{}'", s.replace('\'', "'\\''"))
}

/// Host-side canonicalizer (readlink -f, falling back to the nearest
/// existing ancestor + basename — readlink -f fails on not-yet-existing
/// paths, i.e. mkdir/write targets). Consumes $P, prints the canon path.
const CANON_FN: &str = r#"canon() {
  r=$(readlink -f "$P" 2>/dev/null)
  if [ -n "$r" ]; then printf '%s' "$r"; return; fi
  b=""; d="$P"
  while [ ! -e "$d" ] && [ "$d" != "/" ] && [ "$d" != "." ] && [ -n "$d" ]; do
    b="/$(basename "$d")$b"; d=$(dirname "$d")
  done
  r=$(readlink -f "$d" 2>/dev/null); [ -z "$r" ] && r="$d"
  case "$r" in */) printf '%s%s' "$r" "${b#/}" ;; *) printf '%s%s' "$r" "$b" ;; esac
}
C=$(canon)"#;

/// Build a host shell script for one files op: $P = the requested path,
/// $C = its canonical form (CANON_FN), then the op body.
fn files_script(path: &str, body: &str) -> String {
    format!("P={}\n{}\n{}", sh_quote(path), CANON_FN, body)
}

struct FileInfo {
    canon: String,
    exists: bool,
    is_dir: bool,
    size: u64,
}

/// Canonicalize + stat one host path, then apply the app's guard.
/// One host shell roundtrip.
async fn files_prepare(path: &str) -> Result<FileInfo, String> {
    let body = r#"echo "CANON|$C"
[ -e "$C" ] && echo "EXISTS|1" || echo "EXISTS|0"
[ -d "$C" ] && echo "ISDIR|1" || echo "ISDIR|0"
echo "SIZE|$(stat -c '%s' "$C" 2>/dev/null || echo 0)""#;
    let script = files_script(path, body);
    let (_rc, out, _err) = run_argv(&host_sh_argv(&script), 10).await?;
    let mut canon = String::new();
    let mut exists = false;
    let mut is_dir = false;
    let mut size = 0u64;
    for line in out.lines() {
        if let Some((k, v)) = line.split_once('|') {
            match k {
                "CANON" => canon = v.to_string(),
                "EXISTS" => exists = v == "1",
                "ISDIR" => is_dir = v == "1",
                "SIZE" => size = v.parse().unwrap_or(0),
                _ => {}
            }
        }
    }
    if canon.is_empty() { return Err("canon_failed".into()); }
    files_guard_check(&canon)?;
    Ok(FileInfo { canon, exists, is_dir, size })
}

/// Parse one ENTRY| payload from files_do_list: <name>\x1f%F|%s|%Y.
fn parse_list_entry(rest: &str) -> Option<serde_json::Value> {
    let (name, st) = rest.split_once('\u{1f}')?;
    let sp: Vec<&str> = st.split('|').collect();
    if sp.len() != 3 { return None; }
    let ty = if sp[0] == "directory" { "dir" } else { "file" };
    let size: u64 = sp[1].parse().unwrap_or(0);
    let mtime_s: i64 = sp[2].parse().unwrap_or(0);
    Some(serde_json::json!({
        "name": name, "type": ty, "size": size, "mtime": mtime_s * 1000,
    }))
}

async fn files_do_list(canon: &str) -> Result<serde_json::Value, String> {
    let body = r#"if [ ! -d "$C" ]; then echo "ERR|not_a_directory: $C"; exit 0; fi
for f in "$C"/* "$C"/.[!.]*; do
  [ -e "$f" ] || continue
  n=$(basename "$f")
  s=$(stat -c '%F|%s|%Y' "$f" 2>/dev/null) || continue
  echo "ENTRY|$n$s"
done
echo "END""#;
    let script = files_script(canon, body);
    let (_rc, out, _err) = run_argv(&host_sh_argv(&script), 30).await?;
    let mut entries = Vec::new();
    for line in out.lines() {
        if let Some(rest) = line.strip_prefix("ERR|") { return Err(rest.to_string()); }
        if let Some(rest) = line.strip_prefix("ENTRY|") {
            if let Some(e) = parse_list_entry(rest) { entries.push(e); }
        }
    }
    Ok(serde_json::json!({"path": canon, "entries": entries}))
}

async fn files_do_read(canon: &str, max: usize) -> Result<serde_json::Value, String> {
    let max = max.clamp(1, 4 * 1024 * 1024);
    let body = format!(
        "if [ ! -f \"$C\" ]; then echo \"ERR|not_a_file: $C\"; exit 0; fi\nSZ=$(stat -c '%s' \"$C\" 2>/dev/null || echo 0)\necho \"SIZE|$SZ\"\necho \"B64|$(head -c $((MAX+1)) \"$C\" | base64 | tr -d '\\n')\"\n"
    );
    let script = format!("MAX={max}\n{}", files_script(canon, &body));
    let (_rc, out, _err) = run_argv(&host_sh_argv(&script), 30).await?;
    let mut size = 0u64;
    let mut b64 = String::new();
    for line in out.lines() {
        if let Some(rest) = line.strip_prefix("ERR|") { return Err(rest.to_string()); }
        if let Some(rest) = line.strip_prefix("SIZE|") { size = rest.parse().unwrap_or(0); }
        if let Some(rest) = line.strip_prefix("B64|") { b64 = rest.to_string(); }
    }
    let bytes = b64_decode(&b64)?;
    let truncated = size > bytes.len() as u64;
    let text = String::from_utf8_lossy(&bytes).into_owned();
    Ok(serde_json::json!({"path": canon, "size": size, "truncated": truncated, "text": text}))
}

async fn files_do_write(canon: &str, text: &str, append: bool) -> Result<serde_json::Value, String> {
    if text.len() > 1024 * 1024 { return Err("write_too_large: 1MB cap".into()); }
    let b64 = b64_encode(text.as_bytes());
    let op = if append { ">>" } else { ">" };
    let body = format!(
        "mkdir -p \"$(dirname \"$C\")\" 2>/dev/null\nprintf '%s' '{b64}' | base64 -d {op} \"$C\" 2>/dev/null\necho \"SIZE|$(stat -c '%s' \"$C\" 2>/dev/null || echo 0)\"\n"
    );
    let script = files_script(canon, &body);
    let (_rc, out, _err) = run_argv(&host_sh_argv(&script), 30).await?;
    let mut size = 0u64;
    for line in out.lines() {
        if let Some(rest) = line.strip_prefix("SIZE|") { size = rest.parse().unwrap_or(0); }
    }
    Ok(serde_json::json!({"path": canon, "size": size, "written": true}))
}

async fn files_do_mkdir(canon: &str) -> Result<serde_json::Value, String> {
    let body = r#"BEFORE=0; [ -d "$C" ] && BEFORE=1
mkdir -p "$C" 2>/dev/null
[ -d "$C" ] && echo "EXISTS|1" || echo "EXISTS|0"
[ "$BEFORE" = "0" ] && echo "CREATED|1" || echo "CREATED|0""#;
    let script = files_script(canon, body);
    let (_rc, out, _err) = run_argv(&host_sh_argv(&script), 30).await?;
    let mut exists = false;
    let mut created = false;
    for line in out.lines() {
        if let Some(rest) = line.strip_prefix("EXISTS|") { exists = rest == "1"; }
        if let Some(rest) = line.strip_prefix("CREATED|") { created = rest == "1"; }
    }
    Ok(serde_json::json!({"path": canon, "exists": exists, "created": created}))
}

async fn files_do_delete(canon: &str) -> Result<serde_json::Value, String> {
    let body = r#"if [ ! -e "$C" ]; then echo "ERR|not_found: $C"; exit 0; fi
rm -rf "$C" 2>/dev/null
[ -e "$C" ] && echo "DELETED|0" || echo "DELETED|1""#;
    let script = files_script(canon, body);
    let (_rc, out, _err) = run_argv(&host_sh_argv(&script), 30).await?;
    for line in out.lines() {
        if let Some(rest) = line.strip_prefix("ERR|") { return Err(rest.to_string()); }
        if let Some(rest) = line.strip_prefix("DELETED|") {
            return Ok(serde_json::json!({"path": canon, "deleted": rest == "1"}));
        }
    }
    Err("delete_no_result".into())
}

// ---------------- 0.3.2: vscreen core HTTP client ----------------

const CORE_ADDR: &str = "127.0.0.1:8399";
const CORE_PREFS: &str = "/data/data/io.github.catbreast.droidstage/shared_prefs/droidstage.xml";

/// Read the vscreen core token from the app's prefs (host shell, same
/// grep pattern as the unlock PIN read — the token never enters commd
/// memory except here, and is never logged).
async fn core_token(state: &Arc<State>) -> Result<String, String> {
    if let Some(t) = state.core_token.lock().unwrap().clone() { return Ok(t); }
    let script = format!(
        "grep -o 'name=\"core_token\">[^<]*' {CORE_PREFS} 2>/dev/null | cut -d'>' -f2 | head -1"
    );
    let (_rc, out, _err) = run_argv(&host_sh_argv(&script), 10).await?;
    let t = out.trim().to_string();
    if t.is_empty() { return Err("core_token_missing: vscreen never created".into()); }
    *state.core_token.lock().unwrap() = Some(t.clone());
    Ok(t)
}

/// Split a raw HTTP/1.1 response into (status, body), handling both
/// Content-Length and chunked transfer encoding.
fn parse_http_response(raw: &[u8]) -> Result<(u16, Vec<u8>), String> {
    let head_end = raw.windows(4).position(|w| w == b"\r\n\r\n").ok_or("core_bad_http")?;
    let head = String::from_utf8_lossy(&raw[..head_end]).into_owned();
    let mut lines = head.lines();
    let status_line = lines.next().ok_or("core_bad_http")?;
    let status: u16 = status_line.split_whitespace().nth(1)
        .and_then(|s| s.parse().ok()).ok_or("core_bad_http")?;
    let mut content_length: Option<usize> = None;
    let mut chunked = false;
    for line in lines {
        let l = line.to_ascii_lowercase();
        if let Some(v) = l.strip_prefix("content-length:") { content_length = v.trim().parse().ok(); }
        if l.contains("transfer-encoding:") && l.contains("chunked") { chunked = true; }
    }
    let body = &raw[head_end + 4..];
    if chunked {
        let mut out = Vec::new();
        let mut i = 0usize;
        loop {
            let eol = body[i..].windows(2).position(|w| w == b"\r\n")
                .ok_or("core_bad_chunk")? + i;
            let size_str = std::str::from_utf8(&body[i..eol]).map_err(|_| "core_bad_chunk")?;
            let size = usize::from_str_radix(
                size_str.trim().split(';').next().unwrap_or(""), 16,
            ).map_err(|_| "core_bad_chunk")?;
            i = eol + 2;
            if size == 0 { break; }
            if i + size > body.len() { return Err("core_bad_chunk".into()); }
            out.extend_from_slice(&body[i..i + size]);
            i += size + 2;
        }
        Ok((status, out))
    } else if let Some(len) = content_length {
        Ok((status, body[..len.min(body.len())].to_vec()))
    } else {
        Ok((status, body.to_vec()))
    }
}

/// One POST to the vscreen core (raw TCP, no HTTP client dep).
/// Returns the parsed JSON body regardless of its ok flag; the caller
/// decides what ok:false means (/see uses it for "no frame yet").
/// Mirrors VScreenCore.call: X-Token, JSON body; 401 refreshes the
/// token once and retries.
async fn core_call_json(state: &Arc<State>, path: &str, body: serde_json::Value) -> Result<serde_json::Value, String> {
    core_call_once(state, path, body, true).await
}

/// Like core_call_json, but requires {ok:true} (tap/swipe/key/launch).
async fn core_call(state: &Arc<State>, path: &str, body: serde_json::Value) -> Result<serde_json::Value, String> {
    let v = core_call_json(state, path, body).await?;
    if v.get("ok").and_then(|x| x.as_bool()) != Some(true) {
        let err = v.get("error").and_then(|x| x.as_str()).unwrap_or("").to_string();
        return Err(format!("core{path}: {}", if err.is_empty() { "http_200".to_string() } else { err }));
    }
    Ok(v)
}

async fn core_call_once(state: &Arc<State>, path: &str, body: serde_json::Value, retry_token: bool) -> Result<serde_json::Value, String> {
    use tokio::io::{AsyncReadExt, AsyncWriteExt};
    let token = core_token(state).await?;
    let body_str = serde_json::to_string(&body).unwrap_or_else(|_| "{}".into());
    let req = format!(
        "POST {path} HTTP/1.1\r\nHost: 127.0.0.1:8399\r\nX-Token: {token}\r\nContent-Type: application/json; charset=utf-8\r\nContent-Length: {}\r\nConnection: close\r\n\r\n{body_str}",
        body_str.len()
    );
    let mut stream = tokio::time::timeout(
        std::time::Duration::from_secs(3),
        tokio::net::TcpStream::connect(CORE_ADDR),
    ).await.map_err(|_| "core_connect_timeout".to_string())?
     .map_err(|_| "core_unreachable: vscreen core not running (create a vscreen first)".to_string())?;
    stream.write_all(req.as_bytes()).await.map_err(|e| format!("core_write: {e}"))?;
    let mut raw = Vec::new();
    let mut buf = [0u8; 8192];
    loop {
        let n = tokio::time::timeout(std::time::Duration::from_secs(20), stream.read(&mut buf))
            .await.map_err(|_| "core_read_timeout".to_string())?
            .map_err(|e| format!("core_read: {e}"))?;
        if n == 0 { break; }
        raw.extend_from_slice(&buf[..n]);
        if raw.len() > 8 * 1024 * 1024 { return Err("core_response_too_large".into()); }
    }
    let (status, body_bytes) = parse_http_response(&raw)?;
    if status == 401 && retry_token {
        *state.core_token.lock().unwrap() = None;
        // Recursive async fn needs indirection (Box::pin).
        return Box::pin(core_call_once(state, path, body, false)).await;
    }
    if status != 200 {
        return Err(format!("core{path}: http_{status}"));
    }
    let text = String::from_utf8_lossy(&body_bytes).into_owned();
    Ok(serde_json::from_str(&text).unwrap_or(serde_json::Value::Null))
}

// ---------------- 0.3.2: vscreen tap resolution ----------------

/// Resolve a tap target (#N / number / exact / contains / nospace)
/// against an elements table. Mirrors VScreenElements.resolve; the
/// table itself comes from the app (vscreen.elements stays in the app
/// because it needs the a11y service).
fn resolve_element(elements: &[serde_json::Value], r: &str) -> Result<serde_json::Value, (String, serde_json::Value)> {
    let r = r.trim();
    if r.is_empty() { return Err(("empty_ref".into(), serde_json::json!({}))); }
    let num_str = r.strip_prefix('#').unwrap_or(r);
    if !num_str.is_empty() && num_str.chars().all(|c| c.is_ascii_digit()) {
        let n: i64 = num_str.parse().unwrap_or(-1);
        for e in elements {
            if e.get("n").and_then(|x| x.as_i64()) == Some(n) { return Ok(e.clone()); }
        }
        let max_n = elements.iter().filter_map(|e| e.get("n").and_then(|x| x.as_i64())).max().unwrap_or(0);
        let range = if elements.is_empty() { "empty".to_string() } else { format!("1..{max_n}") };
        return Err((format!("ref_not_found: #{n}"), serde_json::json!({"validRange": range})));
    }
    let label = |e: &serde_json::Value| e.get("label").and_then(|x| x.as_str()).unwrap_or("").to_string();
    for e in elements { if label(e) == r { return Ok(e.clone()); } }
    for e in elements { if label(e).contains(r) { return Ok(e.clone()); } }
    let nospace: String = r.chars().filter(|c| !c.is_whitespace()).collect();
    if !nospace.is_empty() {
        for e in elements {
            let l: String = label(e).chars().filter(|c| !c.is_whitespace()).collect();
            if l.contains(&nospace) { return Ok(e.clone()); }
        }
    }
    Err((format!("text_not_found: {r}"), serde_json::json!({"nearMiss": near_miss(r, elements)})))
}

/// Shared-char score >= 0.5, top 3 (VScreenElements.nearMiss).
fn near_miss(target: &str, elements: &[serde_json::Value]) -> serde_json::Value {
    let mut scored: Vec<(f64, serde_json::Value)> = Vec::new();
    let tchars: std::collections::HashSet<char> = target.chars().collect();
    let tlen = target.chars().count();
    if tlen == 0 { return serde_json::json!([]); }
    for e in elements {
        let label = e.get("label").and_then(|x| x.as_str()).unwrap_or("");
        let hit = label.chars().filter(|c| tchars.contains(c)).count();
        let score = hit as f64 / tlen as f64;
        if score >= 0.5 { scored.push((score, e.clone())); }
    }
    scored.sort_by(|a, b| b.0.partial_cmp(&a.0).unwrap_or(std::cmp::Ordering::Equal));
    let mut arr = Vec::new();
    for (s, mut e) in scored.into_iter().take(3) {
        if let Some(o) = e.as_object_mut() {
            o.insert("score".into(), serde_json::json!((s * 100.0).round() / 100.0));
        }
        arr.push(e);
    }
    serde_json::Value::Array(arr)
}

/// Slice a cached base64 frame (VScreen.sliceShot). slice_chars default
/// 65536, min 1024.
fn slice_b64(b64: &str, part: i64, slice_chars: usize) -> Result<serde_json::Value, String> {
    let ch = slice_chars.max(1024);
    let parts = ((b64.len() + ch - 1) / ch).max(1) as i64;
    if part < 0 || part >= parts { return Err(format!("bad_part: {part}/{parts}")); }
    let from = (part as usize) * ch;
    let to = b64.len().min(from + ch);
    Ok(serde_json::json!({"part": part, "parts": parts, "data": &b64[from..to]}))
}

/// Ask the app for a fresh elements table (vscreen.elements stays in
/// the app). Returns (elements, displayId, package).
async fn app_elements(state: &Arc<State>, cmd: &Command) -> Result<(Vec<serde_json::Value>, i64, String), String> {
    let el_cmd = Command {
        id: format!("{}-el", cmd.id),
        idemp_key: None,
        trace_id: None,
        tool: "vscreen.elements".into(),
        args: serde_json::json!({"maxElements": 160}),
        issued_ms: now_ms(),
        deadline_ms: now_ms() + 30_000,
        stream: false,
        concurrency_group: None,
        hop: None,
    };
    let resp = forward_to_app(state, &el_cmd).await;
    if resp.status != Status::Ok {
        return Err(resp.error.unwrap_or_else(|| "elements_failed".into()));
    }
    let r = resp.result.unwrap_or(serde_json::Value::Null);
    if r.get("ok").and_then(|x| x.as_bool()) != Some(true) {
        return Err(r.get("error").and_then(|x| x.as_str()).unwrap_or("elements_failed").to_string());
    }
    let elements = r.get("elements").and_then(|x| x.as_array()).cloned().unwrap_or_default();
    let display_id = r.get("displayId").and_then(|x| x.as_i64()).unwrap_or(-1);
    let package = r.get("package").and_then(|x| x.as_str()).unwrap_or("").to_string();
    if display_id >= 0 { *state.display_id.lock().unwrap() = Some(display_id); }
    Ok((elements, display_id, package))
}

// ---------------- 0.3.2: status gather ----------------

/// One host shell pass over getprop + the droidstage prefs + dumpsys.
/// Mirrors the app's status fields (FreezeWatch counts live in the
/// prefs; the listener's live binding comes from dumpsys).
const STATUS_SCRIPT: &str = r##"PREF=/data/data/io.github.catbreast.droidstage/shared_prefs/droidstage.xml
echo "MODEL|$(getprop ro.product.model 2>/dev/null)"
echo "ANDROID|$(getprop ro.build.version.release 2>/dev/null)"
echo "APPVER|$(dumpsys package io.github.catbreast.droidstage 2>/dev/null | grep -m1 'versionName=' | cut -d= -f2 | tr -d ' ')"
for k in freeze_count freeze_screen_on_count freeze_last_s freeze_longest_s freeze_total_s; do
  v=$(grep -o "name=\"$k\" value=\"[0-9]*\"" "$PREF" 2>/dev/null | tr -cd '0-9' | head -c 20)
  echo "$k|${v:-0}"
done
RD=$(grep -o 'name="listener_rebind_disabled" value="[a-z]*"' "$PREF" 2>/dev/null | grep -o 'true\|false' | head -1)
echo "REBIND_DISABLED|${RD:-false}"
PID=$(pidof io.github.catbreast.droidstage 2>/dev/null | cut -d' ' -f1)
echo "APP_PID|${PID:-}"
if [ -n "$PID" ]; then
  FG=$(grep ':freezer:' /proc/$PID/cgroup 2>/dev/null | cut -d: -f3)
  echo "FREEZER_GROUP|${FG:-/}"
  echo "FREEZER_STATE|$(cat /dev/freezer${FG}/freezer.state 2>/dev/null)"
  F2=$(cat /sys/fs/cgroup/apps/uid_$(stat -c %u /data/data/io.github.catbreast.droidstage 2>/dev/null)/cgroup.freeze 2>/dev/null)
  echo "FROZEN_V2|${F2:-?}"
fi
LC=$(dumpsys notification 2>/dev/null | grep -A20 'Live notification listeners' | grep -c 'NotifListener')
echo "LISTENER_LIVE|$LC""##;

/// Synthetic app command for commd-initiated curtain calls.
fn app_cmd(tool: &str, args: serde_json::Value) -> Command {
    Command {
        id: format!("commd-{}-{}", tool.replace('.', "-"), now_ms()),
        idemp_key: None, trace_id: None, tool: tool.into(), args,
        issued_ms: now_ms(), deadline_ms: 0, stream: false,
        concurrency_group: None, hop: Some("commd".into()),
    }
}

/// Start (or refresh) a blackout-curtain session: raise the curtain in
/// the app and arm the relock timer. When the deadline passes and the
/// curtain is still up (owner did not dismiss it), hide it and sleep
/// the device so the desktop is never left exposed after an AI unlock.
async fn curtain_session_start(state: &Arc<State>, ttl_min: i64) -> bool {
    let resp = forward_to_app(state, &app_cmd("curtain.show",
        serde_json::json!({"ttlMinutes": ttl_min}))).await;
    let shown = resp.result.as_ref()
        .and_then(|r| r.get("shown")).and_then(|v| v.as_bool()).unwrap_or(false);
    if !shown { return false; }
    let deadline = now_ms() + ttl_min * 60_000;
    *state.curtain_deadline_ms.lock().unwrap() = Some(deadline);
    let st = state.clone();
    tokio::spawn(async move {
        tokio::time::sleep(std::time::Duration::from_millis((ttl_min * 60_000) as u64)).await;
        let due = { let mut d = st.curtain_deadline_ms.lock().unwrap();
            if *d == Some(deadline) { *d = None; true } else { false } };
        if !due { return; }
        let status = forward_to_app(&st, &app_cmd("curtain.status", serde_json::json!({}))).await;
        let still = status.result.as_ref()
            .and_then(|r| r.get("shown")).and_then(|v| v.as_bool()).unwrap_or(false);
        if still {
            let _ = forward_to_app(&st, &app_cmd("curtain.hide", serde_json::json!({}))).await;
            let _ = run_argv(&host_sh_argv("input keyevent 223"), 10).await;
        }
    });
    true
}

async fn is_device_locked() -> bool {
    match run_argv(&host_sh_argv("dumpsys trust 2>/dev/null | grep -q 'deviceLocked=0' && echo 0 || echo 1"), 5).await {
        Ok((_, out, _)) => out.trim() != "0",
        Err(_) => false,
    }
}

fn session_mark(state: &Arc<State>, vscreen: Option<bool>, curtain: Option<bool>, was_locked: Option<bool>) {
    let now = now_ms();
    let spawn_gen = {
        let mut s = state.session.lock().unwrap();
        let was_active = s.active;
        if !was_active {
            s.active = true;
            s.generation = s.generation.wrapping_add(1);
            s.started_ms = now;
            s.was_locked = was_locked.unwrap_or(false);
        } else if let Some(true) = was_locked {
            s.was_locked = true;
        }
        s.last_activity_ms = now;
        if let Some(v) = vscreen { s.vscreen_up = v; }
        if let Some(c) = curtain { s.curtain_up = c; }
        if !was_active { Some(s.generation) } else { None }
    };
    if let Some(gen_id) = spawn_gen {
        let st = state.clone();
        tokio::spawn(async move {
            loop {
                tokio::time::sleep(std::time::Duration::from_secs(10)).await;
                let expired = {
                    let s = st.session.lock().unwrap();
                    if !s.active || s.generation != gen_id { return; }
                    let now = now_ms();
                    (now - s.last_activity_ms >= SESSION_IDLE_MS)
                        || (now - s.started_ms >= SESSION_MAX_MS)
                };
                if expired {
                    let _ = run_session_cleanup(&st).await;
                    return;
                }
            }
        });
    }
}

fn session_touch(state: &State) {
    let mut s = state.session.lock().unwrap();
    if s.active { s.last_activity_ms = now_ms(); }
}

async fn run_session_cleanup(state: &Arc<State>) -> serde_json::Value {
    let snap = {
        let mut s = state.session.lock().unwrap();
        let old = s.clone();
        s.active = false; s.was_locked = false; s.vscreen_up = false; s.curtain_up = false;
        s.started_ms = 0; s.last_activity_ms = 0;
        old
    };
    *state.curtain_deadline_ms.lock().unwrap() = None;
    *state.frame_cache.lock().unwrap() = None;
    *state.display_id.lock().unwrap() = None;
    let hide_resp = forward_to_app(state, &app_cmd("curtain.hide", serde_json::json!({}))).await;
    let close_resp = forward_to_app(state, &app_cmd("vscreen.close", serde_json::json!({}))).await;
    let slept = if snap.was_locked {
        run_argv(&host_sh_argv("input keyevent 223"), 10).await.is_ok()
    } else { false };
    serde_json::json!({
        "cleaned": true, "had_session": snap.active,
        "curtain_hidden": hide_resp.status == Status::Ok,
        "vscreen_closed": close_resp.status == Status::Ok,
        "was_locked": snap.was_locked, "slept": slept, "via": "commd"
    })
}

async fn exec_tool(state: &Arc<State>, cmd: &Command) -> Response {
    let start = now_ms();
    // 0.3.2: count every executed tool (ledger replays don't reach here).
    {
        let mut counts = state.tool_counts.lock().unwrap();
        *counts.entry(cmd.tool.clone()).or_insert(0) += 1;
    }
    if !matches!(cmd.tool.as_str(), "session.cleanup" | "lock.sleep") {
        session_touch(state);
    }
    let args = &cmd.args;
    let mk = |status: Status, result: Option<serde_json::Value>, error: Option<String>, truncated: bool| Response {
        id: cmd.id.clone(), status, result, error, via: "commd".into(),
        exec_ms: (now_ms() - start).max(0) as u64, truncated,
    };
    let timeout_s = protocol::group_timeout_s(cmd.group());
    match cmd.tool.as_str() {
        "ping" => mk(Status::Ok, Some(serde_json::json!({"pong": true, "ts": now_ms(), "via": "commd"})), None, false),
        // ---- 0.3.2: status (was forwarded to the app) ----
        "status" => {
            match run_argv(&host_sh_argv(STATUS_SCRIPT), timeout_s).await {
                Ok((_rc, out, _err)) => {
                    let mut kv: HashMap<String, String> = HashMap::new();
                    for line in out.lines() {
                        if let Some((k, v)) = line.split_once('|') { kv.insert(k.to_string(), v.to_string()); }
                    }
                    let geti = |k: &str| kv.get(k).and_then(|v| v.parse::<i64>().ok()).unwrap_or(0);
                    let frozen_v2 = kv.get("FROZEN_V2").map(|v| v == "1").unwrap_or(false);
                    let fstate = kv.get("FREEZER_STATE").cloned().unwrap_or_default();
                    let live_frozen = frozen_v2 || matches!(fstate.as_str(), "FREEZING" | "FROZEN");
                    let counts: serde_json::Value = {
                        let c = state.tool_counts.lock().unwrap();
                        serde_json::to_value(&*c).unwrap_or(serde_json::json!({}))
                    };
                    mk(Status::Ok, Some(serde_json::json!({
                        "app": "droidstage",
                        "version": kv.get("APPVER").cloned().unwrap_or_default(),
                        "bridge": if state.app_tx.read().unwrap().is_some() { "connected" } else { "not_connected" },
                        "model": kv.get("MODEL").cloned().unwrap_or_default(),
                        "android": kv.get("ANDROID").cloned().unwrap_or_default(),
                        "freeze": {
                            "count": geti("freeze_count"),
                            "screen_on_count": geti("freeze_screen_on_count"),
                            "last_s": geti("freeze_last_s"),
                            "longest_s": geti("freeze_longest_s"),
                            "total_s": geti("freeze_total_s"),
                            "live_frozen": live_frozen,
                        },
                        "listener": {
                            "connected": geti("LISTENER_LIVE") > 0,
                            "rebindDisabled": kv.get("REBIND_DISABLED").map(|v| v == "true").unwrap_or(false),
                        },
                        "tool_counts": counts,
                        "commd_version": env!("CARGO_PKG_VERSION"),
                    })), None, false)
                }
                Err(e) => mk(Status::Error, None, Some(e), false),
            }
        }
        // ---- 0.3.2: files.* (was forwarded to the app) ----
        "files.list" | "files.read" | "files.mkdir" => {
            let path = args.get("path").and_then(|v| v.as_str()).unwrap_or("");
            match files_prepare(path).await {
                Ok(info) => {
                    let r = match cmd.tool.as_str() {
                        "files.list" => files_do_list(&info.canon).await,
                        "files.read" => {
                            let max = args.get("maxBytes").and_then(|v| v.as_i64()).unwrap_or(256 * 1024) as usize;
                            files_do_read(&info.canon, max).await
                        }
                        _ => files_do_mkdir(&info.canon).await,
                    };
                    match r {
                        Ok(v) => mk(Status::Ok, Some(v), None, false),
                        Err(e) => mk(Status::Error, None, Some(e), false),
                    }
                }
                Err(e) => mk(Status::Error, None, Some(e), false),
            }
        }
        "files.write" | "files.delete" => {
            let path = args.get("path").and_then(|v| v.as_str()).unwrap_or("");
            match files_prepare(path).await {
                Ok(info) => {
                    // Approval gate (replaces the app's on-phone card):
                    // delete always; overwrite (file exists, not append).
                    // No auto-allow: the guard already limits files.* to
                    // the 3 app roots, so every gated op is inside them.
                    let append = args.get("append").and_then(|v| v.as_bool()).unwrap_or(false);
                    let gated = if cmd.tool.as_str() == "files.delete" {
                        true
                    } else {
                        !append && info.exists
                    };
                    if gated {
                        let desc = if cmd.tool.as_str() == "files.delete" {
                            format!("delete {} ({} bytes)", info.canon, info.size)
                        } else {
                            format!("overwrite {} ({} bytes)", info.canon, info.size)
                        };
                        let seq = {
                            let c = state.tool_counts.lock().unwrap();
                            c.get("files.write").copied().unwrap_or(0)
                                + c.get("files.delete").copied().unwrap_or(0)
                        };
                        let approval_id = format!("ap-{}-{}", now_ms(), seq);
                        state.pending_approvals.lock().unwrap().insert(approval_id.clone(), PendingApproval {
                            id: approval_id.clone(),
                            tool: cmd.tool.clone(),
                            args: args.clone(),
                            desc,
                            created_ms: now_ms(),
                        });
                        return mk(Status::Ok, Some(serde_json::json!({
                            "pending_approval": true, "approval_id": approval_id, "tool": cmd.tool,
                        })), None, false);
                    }
                    let r = if cmd.tool.as_str() == "files.delete" {
                        files_do_delete(&info.canon).await
                    } else {
                        let text = args.get("text").and_then(|v| v.as_str()).unwrap_or("");
                        files_do_write(&info.canon, text, append).await
                    };
                    match r {
                        Ok(v) => mk(Status::Ok, Some(v), None, false),
                        Err(e) => mk(Status::Error, None, Some(e), false),
                    }
                }
                Err(e) => mk(Status::Error, None, Some(e), false),
            }
        }
        // ---- 0.3.2: files approval flow (chat-side, replaces the phone card) ----
        "approvals.approve" => {
            let approval_id = args.get("approval_id").and_then(|v| v.as_str()).unwrap_or("");
            // Scope the guard: it must be dropped before any await
            // (std MutexGuard is !Send, so it cannot live across one).
            let rec = {
                let mut pending = state.pending_approvals.lock().unwrap();
                pending.remove(approval_id)
            };
            let Some(rec) = rec else {
                let found = {
                    let recent = state.recent_approvals.lock().unwrap();
                    recent.iter().find(|r| r.approval_id == approval_id).cloned()
                };
                if let Some(r) = found {
                    return mk(Status::Ok, Some(serde_json::json!({
                        "approval_id": r.approval_id, "tool": r.tool, "state": r.state,
                        "desc": r.desc, "result": r.result,
                    })), None, false);
                }
                return mk(Status::Error, None, Some("approval_not_found".into()), false);
            };
            if now_ms() - rec.created_ms > 600_000 {
                state.recent_approvals.lock().unwrap().push(ApprovalRecord {
                    approval_id: rec.id.clone(), tool: rec.tool.clone(), desc: rec.desc.clone(),
                    state: "expired".into(), created_ms: rec.created_ms, decided_ms: now_ms(), result: None,
                });
                return mk(Status::Error, None, Some("approval_expired".into()), false);
            }
            // Execute the parked op (gate bypassed — this IS the approval).
            let path = rec.args.get("path").and_then(|v| v.as_str()).unwrap_or("");
            let r = match files_prepare(path).await {
                Ok(info) => {
                    if rec.tool == "files.delete" { files_do_delete(&info.canon).await }
                    else {
                        let text = rec.args.get("text").and_then(|v| v.as_str()).unwrap_or("");
                        let append = rec.args.get("append").and_then(|v| v.as_bool()).unwrap_or(false);
                        files_do_write(&info.canon, text, append).await
                    }
                }
                Err(e) => Err(e),
            };
            match r {
                Ok(v) => {
                    state.recent_approvals.lock().unwrap().push(ApprovalRecord {
                        approval_id: rec.id.clone(), tool: rec.tool.clone(), desc: rec.desc.clone(),
                        state: "approved".into(), created_ms: rec.created_ms, decided_ms: now_ms(),
                        result: Some(v.clone()),
                    });
                    mk(Status::Ok, Some(v), None, false)
                }
                Err(e) => {
                    state.recent_approvals.lock().unwrap().push(ApprovalRecord {
                        approval_id: rec.id.clone(), tool: rec.tool.clone(), desc: rec.desc.clone(),
                        state: "approved_error".into(), created_ms: rec.created_ms, decided_ms: now_ms(), result: None,
                    });
                    mk(Status::Error, None, Some(e), false)
                }
            }
        }
        "approvals.list" => {
            let pending: Vec<serde_json::Value> = state.pending_approvals.lock().unwrap().values().map(|p| {
                serde_json::json!({"approval_id": p.id, "tool": p.tool, "desc": p.desc, "created_ms": p.created_ms})
            }).collect();
            let recent: Vec<serde_json::Value> = state.recent_approvals.lock().unwrap().iter().map(|r| {
                serde_json::json!({"approval_id": r.approval_id, "tool": r.tool, "state": r.state, "desc": r.desc, "decided_ms": r.decided_ms})
            }).collect();
            mk(Status::Ok, Some(serde_json::json!({"pending": pending, "recent": recent})), None, false)
        }
        "approvals.status" => {
            let approval_id = args.get("approval_id").and_then(|v| v.as_str()).unwrap_or("");
            if let Some(p) = state.pending_approvals.lock().unwrap().get(approval_id) {
                return mk(Status::Ok, Some(serde_json::json!({
                    "approval_id": p.id, "tool": p.tool, "state": "pending",
                    "desc": p.desc, "created_ms": p.created_ms,
                })), None, false);
            }
            let recent = state.recent_approvals.lock().unwrap();
            if let Some(r) = recent.iter().find(|r| r.approval_id == approval_id) {
                return mk(Status::Ok, Some(serde_json::json!({
                    "approval_id": r.approval_id, "tool": r.tool, "state": r.state,
                    "desc": r.desc, "created_ms": r.created_ms, "decided_ms": r.decided_ms, "result": r.result,
                })), None, false);
            }
            mk(Status::Error, None, Some("approval_not_found".into()), false)
        }
        // ---- 0.3.2: vscreen.* (was forwarded to the app) ----
        "vscreen.tap" => {
            // ref/text taps resolve through the app's elements table
            // (a11y lives in the app); the tap itself goes to the core.
            if args.get("ref").is_some() || args.get("text").is_some() {
                let r = args.get("ref").and_then(|v| v.as_str())
                    .or_else(|| args.get("text").and_then(|v| v.as_str())).unwrap_or("");
                match app_elements(state, cmd).await {
                    Ok((elements, display_id, package)) => {
                        match resolve_element(&elements, r) {
                            Ok(el) => {
                                let x = el.get("x").and_then(|v| v.as_i64()).unwrap_or(0);
                                let y = el.get("y").and_then(|v| v.as_i64()).unwrap_or(0);
                                let mut req = serde_json::json!({"x": x, "y": y});
                                if let Some(u) = args.get("until") { req["until"] = u.clone(); }
                                match core_call(state, "/tap", req).await {
                                    Ok(cr) => {
                                        let mut o = serde_json::json!({
                                            "ok": true, "x": x, "y": y,
                                            "displayId": display_id, "resolved": el,
                                        });
                                        if let Some(u) = cr.get("until") { o["until"] = u.clone(); }
                                        mk(Status::Ok, Some(o), None, false)
                                    }
                                    Err(e) => mk(Status::Error, None, Some(e), false),
                                }
                            }
                            Err((err, extra)) => {
                                let mut o = serde_json::json!({
                                    "ok": false, "error": err, "displayId": display_id,
                                });
                                if let Some(m) = extra.as_object() {
                                    for (k, v) in m { o[k] = v.clone(); }
                                }
                                // P1-6 failure scene: foreground package + first 10 labels.
                                let labels: Vec<serde_json::Value> = elements.iter().take(10)
                                    .map(|e| e.get("label").cloned().unwrap_or(serde_json::Value::Null)).collect();
                                o["scene"] = serde_json::json!({
                                    "package": package, "labels": labels, "count": elements.len(),
                                });
                                mk(Status::Ok, Some(o), None, false)
                            }
                        }
                    }
                    Err(e) => mk(Status::Error, None, Some(e), false),
                }
            } else {
                let x = args.get("x").and_then(|v| v.as_i64()).unwrap_or(0);
                let y = args.get("y").and_then(|v| v.as_i64()).unwrap_or(0);
                let mut req = serde_json::json!({"x": x, "y": y});
                if let Some(u) = args.get("until") { req["until"] = u.clone(); }
                match core_call(state, "/tap", req).await {
                    Ok(cr) => {
                        let mut o = serde_json::json!({"x": x, "y": y});
                        if let Some(d) = state.display_id.lock().unwrap().as_ref() { o["displayId"] = serde_json::json!(d); }
                        if let Some(u) = cr.get("until") { o["until"] = u.clone(); }
                        mk(Status::Ok, Some(o), None, false)
                    }
                    Err(e) => mk(Status::Error, None, Some(e), false),
                }
            }
        }
        "vscreen.swipe" => {
            let mut req = serde_json::json!({
                "x1": args.get("x1").and_then(|v| v.as_i64()).unwrap_or(0),
                "y1": args.get("y1").and_then(|v| v.as_i64()).unwrap_or(0),
                "x2": args.get("x2").and_then(|v| v.as_i64()).unwrap_or(0),
                "y2": args.get("y2").and_then(|v| v.as_i64()).unwrap_or(0),
                "ms": args.get("ms").and_then(|v| v.as_i64()).unwrap_or(300),
            });
            if let Some(u) = args.get("until") { req["until"] = u.clone(); }
            match core_call(state, "/swipe", req).await {
                Ok(cr) => {
                    let mut o = serde_json::json!({});
                    if let Some(d) = state.display_id.lock().unwrap().as_ref() { o["displayId"] = serde_json::json!(d); }
                    if let Some(u) = cr.get("until") { o["until"] = u.clone(); }
                    mk(Status::Ok, Some(o), None, false)
                }
                Err(e) => mk(Status::Error, None, Some(e), false),
            }
        }
        "vscreen.key" => {
            let mut req = serde_json::json!({});
            if let Some(c) = args.get("code") { req["code"] = c.clone(); }
            if let Some(n) = args.get("name") { req["name"] = n.clone(); }
            if let Some(u) = args.get("until") { req["until"] = u.clone(); }
            match core_call(state, "/key", req).await {
                Ok(cr) => {
                    let mut o = serde_json::json!({"code": cr.get("code").cloned().unwrap_or(serde_json::json!(-1))});
                    if let Some(u) = cr.get("until") { o["until"] = u.clone(); }
                    mk(Status::Ok, Some(o), None, false)
                }
                Err(e) => mk(Status::Error, None, Some(e), false),
            }
        }
        "vscreen.launch" => {
            let pkg = args.get("package").and_then(|v| v.as_str()).unwrap_or("");
            let mut req = serde_json::json!({"package": pkg});
            if let Some(u) = args.get("until") { req["until"] = u.clone(); }
            match core_call(state, "/launch", req).await {
                Ok(cr) => {
                    let mut o = serde_json::json!({
                        "component": cr.get("component").cloned().unwrap_or(serde_json::json!("")),
                        "stdout": cr.get("stdout").cloned().unwrap_or(serde_json::json!("")),
                        "screenChanged": cr.get("screenChanged").cloned().unwrap_or(serde_json::json!(false)),
                    });
                    if let Some(d) = state.display_id.lock().unwrap().as_ref() { o["displayId"] = serde_json::json!(d); }
                    if let Some(u) = cr.get("until") { o["until"] = u.clone(); }
                    mk(Status::Ok, Some(o), None, false)
                }
                Err(e) => mk(Status::Error, None, Some(e), false),
            }
        }
        "vscreen.see" => {
            let part = args.get("part").and_then(|v| v.as_i64()).unwrap_or(0);
            let slice_chars = args.get("sliceChars").and_then(|v| v.as_i64()).unwrap_or(65536) as usize;
            if part == 0 {
                let last_hash = state.frame_cache.lock().unwrap().as_ref().map(|c| c.hash.clone()).unwrap_or_default();
                // core_call_json (not core_call): the core answers ok:false
                // with no frame while the vscreen is still warming up, and
                // that is a normal "no_frame" answer, not a transport error.
                match core_call_json(state, "/see", serde_json::json!({"lastHash": last_hash})).await {
                    Ok(cr) => {
                        let core_ok = cr.get("ok").and_then(|v| v.as_bool()).unwrap_or(false);
                        if core_ok
                            && cr.get("screenChanged").and_then(|v| v.as_bool()).unwrap_or(true)
                            && cr.get("jpeg_base64").is_some()
                        {
                            let b64 = cr.get("jpeg_base64").and_then(|v| v.as_str()).unwrap_or("").to_string();
                            let hash = cr.get("hash").and_then(|v| v.as_str()).unwrap_or("").to_string();
                            let (w, h) = b64_decode(&b64).ok()
                                .and_then(|bytes| jpeg_dimensions(&bytes)).unwrap_or((0, 0));
                            let meta = serde_json::json!({
                                "ok": true,
                                "frameAgeMs": cr.get("frameAgeMs").cloned().unwrap_or(serde_json::json!(0)),
                                "screenChanged": true,
                                "screenWidth": w, "screenHeight": h,
                                "imgWidth": w, "imgHeight": h, "scale": 1.0,
                            });
                            *state.frame_cache.lock().unwrap() = Some(FrameCache { b64, meta, hash });
                        }
                        let cache = state.frame_cache.lock().unwrap();
                        let Some(c) = cache.as_ref() else {
                            return mk(Status::Ok, Some(serde_json::json!({"ok": false, "errorCode": "no_frame"})), None, false);
                        };
                        match slice_b64(&c.b64, part, slice_chars) {
                            Ok(mut o) => {
                                if let Some(m) = c.meta.as_object() {
                                    for (k, v) in m { o[k] = v.clone(); }
                                }
                                if let Some(d) = state.display_id.lock().unwrap().as_ref() { o["displayId"] = serde_json::json!(d); }
                                mk(Status::Ok, Some(o), None, false)
                            }
                            Err(e) => mk(Status::Error, None, Some(e), false),
                        }
                    }
                    Err(e) => {
                        // Core error but we have a cached frame: serve it
                        // (the app does the same on a core hiccup).
                        let cache = state.frame_cache.lock().unwrap();
                        if let Some(c) = cache.as_ref() {
                            match slice_b64(&c.b64, part, slice_chars) {
                                Ok(mut o) => {
                                    if let Some(m) = c.meta.as_object() {
                                        for (k, v) in m { o[k] = v.clone(); }
                                    }
                                    mk(Status::Ok, Some(o), None, false)
                                }
                                Err(e2) => mk(Status::Error, None, Some(e2), false),
                            }
                        } else {
                            mk(Status::Error, None, Some(e), false)
                        }
                    }
                }
            } else {
                let cache = state.frame_cache.lock().unwrap();
                let Some(c) = cache.as_ref() else {
                    return mk(Status::Error, None, Some("no_cached_frame: 先以 part=0 取帧".into()), false);
                };
                match slice_b64(&c.b64, part, slice_chars) {
                    Ok(mut o) => {
                        if let Some(m) = c.meta.as_object() {
                            for (k, v) in m { o[k] = v.clone(); }
                        }
                        if let Some(d) = state.display_id.lock().unwrap().as_ref() { o["displayId"] = serde_json::json!(d); }
                        mk(Status::Ok, Some(o), None, false)
                    }
                    Err(e) => mk(Status::Error, None, Some(e), false),
                }
            }
        }
        "shell" => {
            let script = args.get("cmd").and_then(|v| v.as_str()).unwrap_or("");
            let lim = out_limit(args, cmd.stream, 6000);
            match run_argv(&host_sh_argv(script), timeout_s).await {
                Ok((rc, out, err)) => {
                    let (o, t1) = cap_str(&out, lim);
                    let (e, t2) = cap_str(&err, lim);
                    mk(Status::Ok, Some(serde_json::json!({"exit": rc, "stdout": o, "stderr": e, "via": "commd"})), None, t1 || t2)
                }
                Err(e) => mk(Status::Error, None, Some(e), false),
            }
        }
        "shell.check" | "privilege.status" => {
            match run_argv(&host_sh_argv("id"), 10).await {
                Ok((rc, out, _)) => {
                    let root = rc == 0 && out.contains("uid=0");
                    mk(Status::Ok, Some(serde_json::json!({"root": root, "channel": if root { "su" } else { "none" }, "via": "commd", "detail": out.trim().chars().take(200).collect::<String>()})), None, false)
                }
                Err(e) => mk(Status::Ok, Some(serde_json::json!({"root": false, "channel": "none", "via": "commd", "detail": e})), None, false),
            }
        }
        "linux.exec" => {
            let script = args.get("cmd").and_then(|v| v.as_str()).unwrap_or("");
            let lim = out_limit(args, cmd.stream, 4500);
            let argv = vec!["/bin/bash".to_string(), "-lc".to_string(), script.to_string()];
            match run_argv(&argv, timeout_s).await {
                Ok((rc, out, err)) => {
                    let (o, t1) = cap_str(&out, lim);
                    let (e, t2) = cap_str(&err, lim);
                    mk(Status::Ok, Some(serde_json::json!({"exit": rc, "stdout": o, "stderr": e, "via": "commd"})), None, t1 || t2)
                }
                Err(e) => mk(Status::Error, None, Some(e), false),
            }
        }
        "linux.status" => {
            let mut pretty = String::new();
            if let Ok(text) = std::fs::read_to_string("/etc/os-release") {
                for line in text.lines() {
                    if let Some(v) = line.strip_prefix("PRETTY_NAME=") {
                        pretty = v.trim_matches('"').to_string();
                    }
                }
            }
            mk(Status::Ok, Some(serde_json::json!({"installed": true, "detail": format!("{} (in-container, commd)", pretty).trim().to_string(), "via": "commd"})), None, false)
        }
        "lock.unlock" => {
            // Owns the unlock now: the app's Lock.java version needed the
            // bridge (app alive + connected), which is exactly what is
            // missing when the app is frozen/dead. Result shape mirrors
            // the app tool. Fixed 30s bound: the sequence has 5s of
            // fixed sleeps plus dumpsys/input overhead.
            //
            // Blackout curtain (secure by default): args.curtain is
            // "auto" (default: raise the black curtain only when this
            // call actually unlocked the device — never interrupt an
            // owner who is already using the phone), "always", or
            // "off" (owner watching/debugging). args.curtain_ttl_min
            // defaults to 20; on expiry commd relocks (see
            // curtain_session_start).
            let curtain_mode = args.get("curtain").and_then(|v| v.as_str()).unwrap_or("auto");
            let curtain_ttl = args.get("curtain_ttl_min").and_then(|v| v.as_i64())
                .unwrap_or(20).clamp(1, 720);
            match run_argv(&host_sh_argv(UNLOCK_SCRIPT), 30).await {
                Ok((_rc, out, _err)) => match unlock_outcome(&out) {
                    UnlockOutcome::Already => {
                        let curtain = if curtain_mode == "always" {
                            let ok = curtain_session_start(state, curtain_ttl).await;
                            if ok { session_mark(state, None, Some(true), Some(false)); }
                            ok
                        } else { false };
                        mk(Status::Ok, Some(serde_json::json!({"unlocked": false, "already": true, "curtain": curtain, "via": "commd"})), None, false)
                    }
                    UnlockOutcome::Unlocked => {
                        let curtain = if curtain_mode != "off" {
                            curtain_session_start(state, curtain_ttl).await
                        } else { false };
                        session_mark(state, None, Some(curtain), Some(true));
                        mk(Status::Ok, Some(serde_json::json!({"unlocked": true, "curtain": curtain, "via": "commd"})), None, false)
                    }
                    UnlockOutcome::StillLocked => mk(Status::Ok, Some(serde_json::json!({"unlocked": false, "via": "commd"})), None, false),
                    UnlockOutcome::NoPin => mk(Status::Error, None, Some("unlock_pin_not_set".into()), false),
                    UnlockOutcome::NoSize => mk(Status::Error, None, Some("no_screen_size".into()), false),
                    UnlockOutcome::Unknown => mk(Status::Error, None, Some("unlock_unknown_status".into()), false),
                },
                Err(e) => mk(Status::Error, None, Some(e), false),
            }
        }
        "lock.sleep" => {
            // KEYCODE_SLEEP (223) is idempotent — unlike POWER (26) it
            // never wakes an already-sleeping device. Hide the curtain
            // first: sleeping alone leaves the overlay up, so the owner
            // wakes to a black screen and must dismiss it by hand.
            let _ = run_session_cleanup(state).await;
            match run_argv(&host_sh_argv("input keyevent 223"), 10).await {
                Ok(_) => mk(Status::Ok, Some(serde_json::json!({"slept": true, "via": "commd"})), None, false),
                Err(e) => mk(Status::Error, None, Some(e), false),
            }
        }
        "curtain.show" => {
            let need_probe = !state.session.lock().unwrap().active;
            let locked = if need_probe { Some(is_device_locked().await) } else { None };
            let resp = forward_to_app(state, cmd).await;
            if resp.status == Status::Ok { session_mark(state, None, Some(true), locked); }
            resp
        }
        "curtain.hide" => {
            *state.curtain_deadline_ms.lock().unwrap() = None;
            {
                let mut s = state.session.lock().unwrap();
                s.curtain_up = false;
                if !s.vscreen_up && !s.was_locked { s.active = false; }
            }
            forward_to_app(state, cmd).await
        }
        "vscreen.create" => {
            let need_probe = !state.session.lock().unwrap().active;
            let locked = if need_probe { Some(is_device_locked().await) } else { None };
            let resp = forward_to_app(state, cmd).await;
            if resp.status == Status::Ok { session_mark(state, Some(true), None, locked); }
            resp
        }
        "vscreen.close" => {
            *state.frame_cache.lock().unwrap() = None;
            *state.display_id.lock().unwrap() = None;
            {
                let mut s = state.session.lock().unwrap();
                s.vscreen_up = false;
                if !s.curtain_up && !s.was_locked { s.active = false; }
            }
            forward_to_app(state, cmd).await
        }
        "session.cleanup" => {
            let res = run_session_cleanup(state).await;
            mk(Status::Ok, Some(res), None, false)
        }
        "session.status" => {
            let s = state.session.lock().unwrap().clone();
            let now = now_ms();
            mk(Status::Ok, Some(serde_json::json!({
                "active": s.active, "was_locked": s.was_locked,
                "vscreen_up": s.vscreen_up, "curtain_up": s.curtain_up,
                "idle_ms": if s.active { (now - s.last_activity_ms).max(0) } else { 0 },
                "elapsed_ms": if s.active { (now - s.started_ms).max(0) } else { 0 },
                "idle_limit_ms": SESSION_IDLE_MS, "max_limit_ms": SESSION_MAX_MS,
                "via": "commd"
            })), None, false)
        }
        _ => forward_to_app(state, cmd).await,
    }
}

async fn forward_to_app(state: &Arc<State>, cmd: &Command) -> Response {
    let start = now_ms();
    let mk_err = |error: String| Response {
        id: cmd.id.clone(), status: Status::Error, result: None, error: Some(error),
        via: "app".into(), exec_ms: (now_ms() - start).max(0) as u64, truncated: false,
    };
    let timeout = std::time::Duration::from_secs(protocol::group_timeout_s(cmd.group()));
    // No channel: the app is frozen or dead — wake it once, then re-check.
    if state.app_tx.read().unwrap().is_none() {
        wake_app(state).await;
        if state.app_tx.read().unwrap().is_none() {
            return mk_err("app_not_connected".into());
        }
    }
    let frame = serde_json::to_string(cmd).unwrap_or_default();
    let mut orx = match send_forward(state, cmd, &frame).await {
        Ok(rx) => rx,
        Err(e) => return mk_err(e),
    };
    // At most one wake and one resend per call: on timeout the frame is
    // already queued in the app's socket, so we only wait again instead
    // of re-executing (a resend could double-run a tap). If the channel
    // died mid-flight instead — am start restarts the service and drops
    // the old connection — the queued frame is lost with it, so resend
    // once on the fresh channel.
    let mut woke = false;
    let mut resent = false;
    loop {
        match tokio::time::timeout(timeout, &mut orx).await {
            Ok(Ok(resp)) => {
                // The disconnect handler answers in-flight requests with
                // a canned app_channel_closed when the channel dies; that
                // is not the app's answer — resend once on the fresh
                // channel instead of failing the call.
                if resp.error.as_deref() == Some("app_channel_closed") && !resent {
                    state.app_pending.lock().unwrap().remove(&cmd.id);
                    resent = true;
                    woke = true;
                    if !wake_app(state).await { return mk_err("app_channel_closed".into()); }
                    match send_forward(state, cmd, &frame).await {
                        Ok(rx) => orx = rx,
                        Err(e) => return mk_err(e),
                    }
                } else {
                    return resp;
                }
            }
            Ok(Err(_)) => {
                // Sender dropped without an answer: same handling as the
                // canned channel-death response above.
                state.app_pending.lock().unwrap().remove(&cmd.id);
                if resent { return mk_err("app_channel_closed".into()); }
                resent = true;
                woke = true;
                if !wake_app(state).await { return mk_err("app_channel_closed".into()); }
                match send_forward(state, cmd, &frame).await {
                    Ok(rx) => orx = rx,
                    Err(e) => return mk_err(e),
                }
            }
            Err(_) => {
                if woke {
                    state.app_pending.lock().unwrap().remove(&cmd.id);
                    return mk_err("app_forward_timeout".into());
                }
                woke = true;
                if !wake_app(state).await {
                    state.app_pending.lock().unwrap().remove(&cmd.id);
                    return mk_err("app_forward_timeout".into());
                }
            }
        }
    }
}

/// Insert the pending oneshot and send one frame to the app. On failure
/// the pending entry is removed and the error string is returned.
async fn send_forward(state: &Arc<State>, cmd: &Command, frame: &str) -> Result<oneshot::Receiver<Response>, String> {
    let tx = state.app_tx.read().unwrap().clone();
    let Some(tx) = tx else { return Err("app_not_connected".into()); };
    let (otx, orx) = oneshot::channel();
    state.app_pending.lock().unwrap().insert(cmd.id.clone(), otx);
    if tx.send(frame.to_string()).await.is_err() {
        state.app_pending.lock().unwrap().remove(&cmd.id);
        return Err("app_channel_closed".into());
    }
    Ok(orx)
}

// ---------------- dispatcher ----------------

fn dispatch(state: Arc<State>, cmd: Command, respond: Responder) {
    match state.ledger.claim(&cmd, now_ms()) {
        Claim::Expired => respond(Response {
            id: cmd.id.clone(), status: Status::Expired, result: None,
            error: Some("expired_at_ingress".into()), via: "commd".into(), exec_ms: 0, truncated: false,
        }),
        Claim::Cached(r) => respond(r),
        Claim::InFlight => {
            if cmd.hop.as_deref() != Some("relay") {
                respond(Response {
                    id: cmd.id.clone(), status: Status::Running, result: None,
                    error: None, via: "commd".into(), exec_ms: 0, truncated: false,
                });
            }
        }
        Claim::Execute => {
            tokio::spawn(async move {
                let sem = state.semaphore(cmd.group());
                let _permit = sem.acquire_owned().await.expect("semaphore open");
                if !state.ledger.still_valid(&cmd, now_ms()) {
                    let resp = Response {
                        id: cmd.id.clone(), status: Status::Expired, result: None,
                        error: Some("expired_in_queue".into()), via: "commd".into(), exec_ms: 0, truncated: false,
                    };
                    state.ledger.finish(&cmd, resp.clone());
                    if cmd.hop.as_deref() == Some("relay") { state.outbox_put(&resp); }
                    respond(resp);
                    return;
                }
                let resp = exec_tool(&state, &cmd).await;
                state.ledger.finish(&cmd, resp.clone());
                if cmd.hop.as_deref() == Some("relay") { state.outbox_put(&resp); }
                respond(resp);
            });
        }
    }
}

// ---------------- relay transport (path A) ----------------

fn relay_send(state: &State, text: String) {
    let tx = state.relay_tx.read().unwrap().clone();
    if let Some(tx) = tx {
        // Full channel: frame dropped; results persist in the outbox and
        // are re-sent on reconnect, so nothing is lost.
        let _ = tx.try_send(text);
    }
}

/// Translate a Response into the legacy relay result object and send it
/// (chunked when the relay negotiated chunk1 and the payload is large).
fn relay_deliver_result(state: &State, resp: &Response) {
    let legacy = if resp.status == Status::Ok {
        serde_json::json!({"id": resp.id, "ok": true, "result": resp.result.clone().unwrap_or(serde_json::Value::Null)})
    } else {
        serde_json::json!({"id": resp.id, "ok": false, "error": resp.error.clone().unwrap_or_else(|| format!("{:?}", resp.status))})
    };
    let text = serde_json::to_string(&legacy).unwrap_or_default();
    let chunk1 = *state.relay_chunk1.read().unwrap();
    if chunk1 && text.len() > 16384 {
        let total = text.len();
        let mut seq = 0;
        let mut i = 0;
        while i < total {
            // Slice on a char boundary at or before i+16384.
            let mut end = (i + 16384).min(total);
            while !text.is_char_boundary(end) { end -= 1; }
            relay_send(state, serde_json::json!({"type": "result_chunk", "id": resp.id, "seq": seq, "data": &text[i..end]}).to_string());
            seq += 1;
            i = end;
        }
        relay_send(state, serde_json::json!({"type": "result_end", "id": resp.id, "bytes": total}).to_string());
    } else {
        relay_send(state, serde_json::json!({"type": "result", "result": legacy}).to_string());
    }
}

fn relay_tele(state: &State) -> serde_json::Value {
    serde_json::json!({"agent": "commd", "outbox": state.outbox_pending().len(), "ts": now_ms()})
}

async fn relay_loop(state: Arc<State>) {
    let mut backoff_s: u64 = 1;
    loop {
        // Spawn-wrap each attempt: a panicking attempt must degrade to a
        // reconnect, never kill the relay loop (learned on-device: a
        // rustls provider panic silently ended relay service while the
        // process stayed alive).
        // NOTE (B-1): no total timeout around the attempt any more. The
        // old 30s timeout aborted the whole long-lived connection every
        // 30s; the connect phase now has its own short timeouts (DNS 5s,
        // TCP 8s, TLS/WS handshake 10s, WS send 10s) inside
        // relay_connect_once.
        let started = now_ms();
        let mut attempt = tokio::spawn(relay_connect_once(state.clone()));
        let outcome = match attempt.await {
            Ok(r) => r,
            Err(e) => Err(format!("relay task died: {e}")),
        };
        match outcome {
            Ok(()) => log("relay: connection closed, reconnecting"),
            Err(e) => log(&format!("relay: connect error: {e}")),
        }
        // B-2: a connection that lived >= 60s proves the link is healthy;
        // reset the backoff so the next reconnect starts at 1s.
        let lived_ms = now_ms() - started;
        if lived_ms >= 60_000 {
            backoff_s = 1;
        }
        let jitter_ms = (now_ms().unsigned_abs() % 500) as u64;
        tokio::time::sleep(std::time::Duration::from_millis(backoff_s * 1000 + jitter_ms)).await;
        backoff_s = (backoff_s * 2).min(10);
    }
}

async fn relay_connect_once(state: Arc<State>) -> Result<(), String> {
    let url = format!("{}/ws", state.cfg.base.replace("https://", "wss://").replace("http://", "ws://").trim_end_matches('/'));
    // Resolve manually and prefer IPv4: on the phones' networks the v6
    // route to Cloudflare is a blackhole/RST (proven on a real device —
    // resolver returns v6 first, connects reset, while v4 answers in
    // <1s; the fleet posture is prefer_ipv4 for the same reason). TLS
    // SNI/verification still use the URL host via client_async_tls.
    let hostport = state.cfg.base.trim_end_matches('/').split("://").nth(1).unwrap_or("");
    let host = hostport.split('/').next().unwrap_or(hostport).split(':').next().unwrap_or("").to_string();
    let port: u16 = if state.cfg.base.starts_with("http://") { 80 } else { 443 };
    let mut addrs: Vec<std::net::SocketAddr> = tokio::time::timeout(
        std::time::Duration::from_secs(5),
        tokio::net::lookup_host((host.as_str(), port)),
    )
    .await
    .map_err(|_| "dns: timeout".to_string())?
    .map_err(|e| format!("dns: {e}"))?
    .collect();
    addrs.sort_by_key(|a| !a.is_ipv4());
    if addrs.is_empty() { return Err("dns: no addresses".into()); }
    let mut ws = None;
    let mut last_err = String::new();
    for addr in addrs.iter().take(4) {
        log(&format!("relay: connecting to {url} via {addr}"));
        let tcp = match tokio::time::timeout(std::time::Duration::from_secs(8), tokio::net::TcpStream::connect(addr)).await {
            Ok(Ok(s)) => {
                let _ = s.set_nodelay(true);
                s
            }
            Ok(Err(e)) => { last_err = format!("tcp {addr}: {e}"); continue; }
            Err(_) => { last_err = format!("tcp {addr}: timeout"); continue; }
        };
        let mut req = url.clone().into_client_request().map_err(|e| e.to_string())?;
        let headers = req.headers_mut();
        headers.insert("X-Token", state.cfg.token.parse().map_err(|_| "bad token")?);
        headers.insert("X-Device", state.cfg.device.parse().map_err(|_| "bad device")?);
        headers.insert("X-Role", "root".parse().unwrap());
        headers.insert("X-Caps", "chunk1".parse().unwrap());
        match tokio::time::timeout(
            std::time::Duration::from_secs(10),
            tokio_tungstenite::client_async_tls(req, tcp),
        )
        .await
        {
            Ok(Ok((stream, _resp))) => { ws = Some(stream); break; }
            Ok(Err(e)) => { last_err = format!("ws {addr}: {}", e.toString_trim()); }
            Err(_) => { last_err = format!("ws {addr}: handshake timeout"); }
        }
    }
    let ws = ws.ok_or(last_err)?;
    log("relay: websocket established, sending hello");
    let (mut sink, mut stream) = ws.split();
    let (tx, mut rx) = mpsc::channel::<String>(256);
    *state.relay_tx.write().unwrap() = Some(tx.clone());
    let hello = serde_json::json!({"type": "hello", "device": state.cfg.device, "role": "root", "caps": ["chunk1"], "tele": relay_tele(&state)}).to_string();
    let _ = tx.try_send(hello);
    // Flush results that completed while offline.
    for resp in state.outbox_pending() {
        relay_deliver_result(&state, &resp);
    }
    log("relay: connected, outbox flushed");
    let mut ping = tokio::time::interval(std::time::Duration::from_secs(25));
    ping.tick().await;
    let mut last_rx_ms = now_ms();
    let result: Result<(), String> = loop {
        tokio::select! {
            out = rx.recv() => {
                match out {
                    Some(text) => {
                        match tokio::time::timeout(
                            std::time::Duration::from_secs(10),
                            sink.send(Message::Text(text)),
                        )
                        .await
                        {
                            Ok(Ok(())) => {}
                            Ok(Err(e)) => break Err(e.to_string()),
                            Err(_) => break Err("ws send timeout".into()),
                        }
                    }
                    None => break Ok(()),
                }
            }
            msg = stream.next() => {
                match msg {
                    Some(Ok(Message::Text(text))) => {
                        last_rx_ms = now_ms();
                        if let Ok(obj) = serde_json::from_str::<serde_json::Value>(&text) {
                            handle_relay_frame(state.clone(), obj);
                        }
                    }
                    Some(Ok(Message::Ping(_))) | Some(Ok(Message::Pong(_))) | Some(Ok(Message::Binary(_))) => {
                        last_rx_ms = now_ms();
                    }
                    Some(Ok(Message::Close(frame))) => {
                        let (code, reason) = match &frame {
                            Some(f) => (f.code.to_string(), f.reason.to_string()),
                            None => ("none".to_string(), String::new()),
                        };
                        log(&format!("relay: server close frame code={code} reason={reason}"));
                        break Ok(());
                    }
                    None => { log("relay: stream ended (tcp close)"); break Ok(()); }
                    Some(Ok(_)) => {}
                    Some(Err(e)) => break Err(e.to_string()),
                }
            }
            _ = ping.tick() => {
                if now_ms() - last_rx_ms > 60_000 {
                    break Err("ws read idle timeout (>60s without server frame/pong)".into());
                }
                let frame = serde_json::json!({"type": "ping", "tele": relay_tele(&state)}).to_string();
                match tokio::time::timeout(
                    std::time::Duration::from_secs(10),
                    async {
                        sink.send(Message::Text(frame)).await?;
                        sink.send(Message::Ping(Vec::new())).await
                    },
                )
                .await
                {
                    Ok(Ok(())) => {}
                    Ok(Err(e)) => break Err(e.to_string()),
                    Err(_) => break Err("ws ping send timeout".into()),
                }
            }
        }
    };
    *state.relay_tx.write().unwrap() = None;
    result
}

fn handle_relay_frame(state: Arc<State>, obj: serde_json::Value) {
    match obj.get("type").and_then(|v| v.as_str()) {
        Some("hello_ack") => {
            let caps = obj.get("caps").and_then(|v| v.as_array()).map(|a| a.iter().any(|c| c.as_str() == Some("chunk1"))).unwrap_or(false);
            *state.relay_chunk1.write().unwrap() = caps;
        }
        Some("result_ack") => {
            if let Some(id) = obj.get("id").and_then(|v| v.as_str()) { state.outbox_ack(id); }
        }
        _ => {
            if obj.get("id").is_some() && obj.get("tool").is_some() {
                let id = obj.get("id").and_then(|v| v.as_str()).unwrap_or("").to_string();
                // Receipt ack FIRST (legacy semantics): the relay requeues
                // unacked commands.
                relay_send(&state, serde_json::json!({"type": "cmd_ack", "id": id}).to_string());
                if let Ok(mut cmd) = serde_json::from_value::<Command>(obj) {
                    cmd.hop = Some("relay".into());
                    let st = state.clone();
                    let respond: Responder = Arc::new(move |resp: Response| relay_deliver_result(&st, &resp));
                    dispatch(state.clone(), cmd, respond);
                }
            }
        }
    }
}

// Tiny helper trait so tungstenite errors format uniformly.
trait ErrString { fn toString_trim(self) -> String; }
impl ErrString for tokio_tungstenite::tungstenite::Error {
    fn toString_trim(self) -> String { self.to_string().chars().take(160).collect() }
}

// ---------------- TCP transports (paths B tailnet + C local) ----------------

async fn serve_tcp(state: Arc<State>, bind: String, expect_token: String, hop: &'static str, is_local: bool) {
    let listener = match TcpListener::bind(&bind).await {
        Ok(l) => l,
        Err(e) => { log(&format!("tcp {hop}: bind {bind} failed: {e}")); return; }
    };
    log(&format!("tcp {hop}: listening on {bind}"));
    loop {
        match listener.accept().await {
            Ok((stream, _addr)) => {
                let st = state.clone();
                let tok = expect_token.clone();
                tokio::spawn(async move { handle_tcp_conn(st, stream, tok, hop, is_local).await; });
            }
            Err(e) => log(&format!("tcp {hop}: accept error: {e}")),
        }
    }
}

async fn handle_tcp_conn(state: Arc<State>, stream: TcpStream, expect_token: String, hop: &'static str, is_local: bool) {
    let _ = stream.set_nodelay(true);
    let (read_half, mut write_half) = stream.into_split();
    let (wtx, mut wrx) = mpsc::channel::<String>(128);
    let writer = tokio::spawn(async move {
        while let Some(line) = wrx.recv().await {
            let io_fut = async {
                write_half.write_all(line.as_bytes()).await?;
                write_half.write_all(b"\n").await?;
                write_half.flush().await
            };
            match tokio::time::timeout(std::time::Duration::from_secs(15), io_fut).await {
                Ok(Ok(())) => {}
                _ => break,
            }
        }
    });
    let mut reader = BufReader::new(read_half).lines();
    let mut authed = false;
    let mut is_app = false;
    while let Ok(Some(line)) = reader.next_line().await {
        let Ok(obj) = serde_json::from_str::<serde_json::Value>(&line) else { continue; };
        match obj.get("type").and_then(|v| v.as_str()) {
            Some("auth") => {
                if obj.get("token").and_then(|v| v.as_str()) == Some(expect_token.as_str()) {
                    authed = true;
                    let _ = wtx.try_send(serde_json::json!({"type": "auth_ok"}).to_string());
                } else {
                    let _ = wtx.try_send(serde_json::json!({"type": "auth_failed"}).to_string());
                    break;
                }
            }
            Some("app_hello") if is_local => {
                if obj.get("token").and_then(|v| v.as_str()) == Some(expect_token.as_str()) {
                    authed = true;
                    is_app = true;
                    *state.app_tx.write().unwrap() = Some(wtx.clone());
                    let _ = wtx.try_send(serde_json::json!({"type": "app_hello_ack"}).to_string());
                    log("tcp local: app registered");
                } else {
                    break;
                }
            }
            _ => {
                if is_app && obj.get("status").is_some() {
                    // A Response from the app for a forwarded command.
                    if let Ok(resp) = serde_json::from_value::<Response>(obj.clone()) {
                        if let Some(otx) = state.app_pending.lock().unwrap().remove(&resp.id) {
                            let _ = otx.send(resp);
                        }
                    }
                    continue;
                }
                if !authed {
                    let _ = wtx.try_send(serde_json::json!({"type": "error", "error": "not_authed"}).to_string());
                    continue;
                }
                if obj.get("tool").is_some() {
                    if let Ok(mut cmd) = serde_json::from_value::<Command>(obj) {
                        cmd.hop = Some(hop.into());
                        let w = wtx.clone();
                        let respond: Responder = Arc::new(move |resp: Response| {
                            let _ = w.try_send(serde_json::to_string(&resp).unwrap_or_default());
                        });
                        dispatch(state.clone(), cmd, respond);
                    }
                }
            }
        }
    }
    if is_app {
        let cleared = {
            let mut guard = state.app_tx.write().unwrap();
            let same = guard.as_ref().map(|cur| cur.same_channel(&wtx)).unwrap_or(false);
            if same {
                *guard = None;
                true
            } else {
                false
            }
        };
        if cleared {
            let mut pend = state.app_pending.lock().unwrap();
            for (id, otx) in pend.drain() {
                let _ = otx.send(Response {
                    id,
                    status: Status::Error,
                    result: None,
                    error: Some("app_channel_closed".into()),
                    via: "app".into(),
                    exec_ms: 0,
                    truncated: false,
                });
            }
            log("tcp local: app disconnected");
        } else {
            log("tcp local: stale app connection closed (kept newer)");
        }
    }
    writer.abort();
}

// ---------------- main ----------------

#[tokio::main]
async fn main() {
    // rustls 0.23 cannot auto-pick a CryptoProvider from the feature set
    // tokio-tungstenite assembles; install ring explicitly before any TLS.
    let _ = rustls::crypto::ring::default_provider().install_default();
    let cfg_path = std::env::args().nth(1).unwrap_or_else(|| "commd.json".into());
    let text = match std::fs::read_to_string(&cfg_path) {
        Ok(t) => t,
        Err(e) => { eprintln!("commd: cannot read config {cfg_path}: {e}"); std::process::exit(2); }
    };
    let cfg: Config = match serde_json::from_str(&text) {
        Ok(c) => c,
        Err(e) => { eprintln!("commd: bad config {cfg_path}: {e}"); std::process::exit(2); }
    };
    // Public-build safety defaults: refuse placeholder/short tokens and a
    // non-loopback local bind. The local leg is reachable by any app on the
    // phone, so its token is the only thing between them and a root shell.
    for (name, tok) in [("token", &cfg.token), ("local_token", &cfg.local_token)] {
        if tok.len() < 16 || tok.starts_with("CHANGE_ME") {
            eprintln!("commd: config {name} must be a random token of 16+ chars");
            std::process::exit(2);
        }
    }
    if !(cfg.local_bind.starts_with("127.0.0.1:") || cfg.local_bind.starts_with("[::1]:")) {
        eprintln!("commd: local_bind must be loopback (127.0.0.1:port)");
        std::process::exit(2);
    }
    let _ = std::fs::create_dir_all(&cfg.outbox_dir);
    let state = Arc::new(State::new(cfg));
    if !state.cfg.base.is_empty() {
        let st = state.clone();
        tokio::spawn(async move { relay_loop(st).await; });
    } else {
        log("relay: disabled (no base)");
    }
    if !state.cfg.tailnet_bind.is_empty() {
        let st = state.clone();
        let bind = st.cfg.tailnet_bind.clone();
        let tok = st.cfg.token.clone();
        tokio::spawn(async move { serve_tcp(st, bind, tok, "tailnet", false).await; });
    }
    {
        let st = state.clone();
        let bind = st.cfg.local_bind.clone();
        let tok = st.cfg.local_token.clone();
        tokio::spawn(async move { serve_tcp(st, bind, tok, "local", true).await; });
    }
    log(&format!("commd up: device={}", state.cfg.device));
    let _ = tokio::signal::ctrl_c().await;
    log("commd: shutting down");
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn unlock_outcome_words() {
        assert_eq!(unlock_outcome("ALREADY\n"), UnlockOutcome::Already);
        assert_eq!(unlock_outcome("UNLOCKED\n"), UnlockOutcome::Unlocked);
        assert_eq!(unlock_outcome("STILL_LOCKED\n"), UnlockOutcome::StillLocked);
        assert_eq!(unlock_outcome("NO_PIN\n"), UnlockOutcome::NoPin);
        assert_eq!(unlock_outcome("NO_SIZE\n"), UnlockOutcome::NoSize);
        assert_eq!(unlock_outcome(""), UnlockOutcome::Unknown);
        assert_eq!(unlock_outcome("weird output"), UnlockOutcome::Unknown);
    }

    #[test]
    fn wake_script_covers_v1_freezer() {
        // v2 thaw, v1 thaw (whole-group THAWED, same as the thawkeeper),
        // and the bridge relaunch must all be present; the v1 line is what
        // unfreezes an app stuck in /dev/freezer/socfreq_ds.
        assert!(WAKE_SCRIPT.contains("cgroup.freeze"));
        assert!(WAKE_SCRIPT.contains("/dev/freezer/*/freezer.state"));
        assert!(WAKE_SCRIPT.contains("THAWED"));
        assert!(WAKE_SCRIPT.contains("start-foreground-service"));
        assert!(WAKE_SCRIPT.contains("WAKE_DONE"));
    }

    #[test]
    fn unlock_script_never_carries_a_pin() {
        // The script reads the PIN at runtime from the app prefs; it must
        // not echo it and must not contain a PIN literal.
        assert!(UNLOCK_SCRIPT.contains("shared_prefs/droidstage.xml"));
        assert!(UNLOCK_SCRIPT.contains("deviceLocked=0"));
        assert!(!UNLOCK_SCRIPT.contains("echo $PIN"));
        assert!(!UNLOCK_SCRIPT.contains("echo \"$PIN\""));
    }

    // ---- 0.3.2 ----

    #[test]
    fn b64_roundtrip() {
        for data in [&b""[..], b"f", b"fo", b"foo", b"foob", b"fooba", b"foobar",
                     "你好世界 hello".as_bytes()] {
            let enc = b64_encode(data);
            assert_eq!(b64_decode(&enc).unwrap(), data);
        }
        assert_eq!(b64_encode(b"foo"), "Zm9v");
        assert_eq!(b64_decode("Zm9v").unwrap(), b"foo");
        assert_eq!(b64_decode("Zm9v\n").unwrap(), b"foo");
        assert!(b64_decode("!!!").is_err());
        assert!(b64_decode("abc").is_err());
    }

    #[test]
    fn jpeg_dims_from_sof0() {
        // Minimal JPEG: SOI + SOF0 (len 17, precision 8, 480x1080) + SOS.
        let mut jpg = vec![0xFF, 0xD8, 0xFF, 0xC0, 0x00, 0x11, 0x08,
                           0x01, 0xE0, 0x04, 0x38, 0x03, 0x01, 0x22, 0x00,
                           0x02, 0x11, 0x01, 0x03, 0x11, 0x01];
        assert_eq!(jpeg_dimensions(&jpg), Some((1080, 480)));
        jpg[1] = 0xD9;
        assert_eq!(jpeg_dimensions(&jpg), None);
        assert_eq!(jpeg_dimensions(b"not a jpeg"), None);
        assert_eq!(jpeg_dimensions(&[]), None);
    }

    #[test]
    fn files_guard_blocks_prefix_attack() {
        // Exact root and real subpaths pass; the bare-prefix sibling
        // (/data/local/droidstage-work_evil) and outside paths fail.
        assert!(files_guard_check("/storage/emulated/0").is_ok());
        assert!(files_guard_check("/storage/emulated/0/Download/x.txt").is_ok());
        assert!(files_guard_check("/data/data/io.github.catbreast.droidstage/files/notif-log.jsonl").is_ok());
        assert!(files_guard_check("/data/local/droidstage-work_evil/core.dex").is_err());
        assert!(files_guard_check("/data/data/com.other.app/files").is_err());
        assert!(files_guard_check("/data/local/tmp/probe.txt").is_err());
        assert!(files_guard_check("/system/build.prop").is_err());
    }

    #[test]
    fn resolve_element_paths() {
        let els = vec![
            serde_json::json!({"n": 1, "label": "设置", "x": 100, "y": 200}),
            serde_json::json!({"n": 2, "label": "蓝牙 未连接", "x": 300, "y": 400}),
            serde_json::json!({"n": 3, "label": "福袋", "x": 500, "y": 600}),
        ];
        assert_eq!(resolve_element(&els, "#2").unwrap()["x"], 300);
        assert_eq!(resolve_element(&els, "3").unwrap()["label"], "福袋");
        assert_eq!(resolve_element(&els, "设置").unwrap()["n"], 1);
        assert_eq!(resolve_element(&els, "蓝牙").unwrap()["n"], 2);
        assert_eq!(resolve_element(&els, "蓝牙未连接").unwrap()["n"], 2);
        let (err, extra) = resolve_element(&els, "不存在").unwrap_err();
        assert!(err.starts_with("text_not_found"));
        assert!(extra.get("nearMiss").is_some());
        let (err, extra) = resolve_element(&els, "#9").unwrap_err();
        assert!(err.starts_with("ref_not_found"));
        assert_eq!(extra["validRange"], "1..3");
    }

    #[test]
    fn slice_b64_parts() {
        let b64 = "A".repeat(70000);
        let o = slice_b64(&b64, 0, 65536).unwrap();
        assert_eq!(o["parts"], 2);
        assert_eq!(o["data"].as_str().unwrap().len(), 65536);
        let o1 = slice_b64(&b64, 1, 65536).unwrap();
        assert_eq!(o1["data"].as_str().unwrap().len(), 70000 - 65536);
        assert!(slice_b64(&b64, 2, 65536).is_err());
        assert!(slice_b64(&b64, -1, 65536).is_err());
        let small = slice_b64("abcd", 0, 1024).unwrap();
        assert_eq!(small["parts"], 1);
    }

    #[test]
    fn parse_list_entry_shapes() {
        let f = parse_list_entry("commd-test-032.txt\u{1f}regular file|11|1796496554").unwrap();
        assert_eq!(f["name"], "commd-test-032.txt");
        assert_eq!(f["type"], "file");
        assert_eq!(f["size"], 11);
        assert_eq!(f["mtime"], 1796496554000i64);
        let d = parse_list_entry("commd-test-dir\u{1f}directory|3452|1796496560").unwrap();
        assert_eq!(d["type"], "dir");
        // Malformed lines are skipped, not fatal.
        assert!(parse_list_entry("no-separator-here").is_none());
        assert!(parse_list_entry("x\u{1f}only-two|fields").is_none());
    }

    #[test]
    fn http_response_parsing() {
        let raw = b"HTTP/1.1 200 OK\r\nContent-Type: application/json\r\nContent-Length: 12\r\n\r\n{\"ok\":true}";
        let (status, body) = parse_http_response(raw).unwrap();
        assert_eq!(status, 200);
        assert_eq!(body, b"{\"ok\":true}");
        let chunked = b"HTTP/1.1 200 OK\r\nTransfer-Encoding: chunked\r\n\r\n5\r\nhello\r\n5\r\n worl\r\n1\r\nd\r\n0\r\n\r\n";
        let (status, body) = parse_http_response(chunked).unwrap();
        assert_eq!(status, 200);
        assert_eq!(body, b"hello world");
        let bad = b"HTTP/1.1 200 OK\r\n\r\n{}";
        let (status, body) = parse_http_response(bad).unwrap();
        assert_eq!(status, 200);
        assert_eq!(body, b"{}");
    }
}
