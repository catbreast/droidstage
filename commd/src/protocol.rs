//! Wire protocol for droidstage (see ../DESIGN.md §3).
//!
//! Core invariants enforced here:
//! - A command whose deadline has passed is NEVER executed (zero late execution).
//! - A command (id, tool) is executed at most once; redeliveries observe the ledger
//!   (completed -> cached result, in-flight -> subscribe, expired -> expired).

use serde::{Deserialize, Serialize};
use std::collections::HashMap;
use std::sync::Mutex;

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct Command {
    pub id: String,
    /// Idempotency key; defaults to `id` when absent.
    #[serde(default)]
    pub idemp_key: Option<String>,
    #[serde(default)]
    pub trace_id: Option<String>,
    pub tool: String,
    #[serde(default)]
    pub args: serde_json::Value,
    /// Epoch milliseconds at issuance (0 when the sender did not stamp it,
    /// e.g. legacy relay frames).
    #[serde(default)]
    pub issued_ms: i64,
    /// Absolute epoch-millisecond deadline. Execution must not start after
    /// it. 0 means "no deadline" (legacy relay frames carry none; commd
    /// still stamps one when re-issuing).
    #[serde(default)]
    pub deadline_ms: i64,
    /// Caller asked for streamed/large output (raises result size caps).
    #[serde(default)]
    pub stream: bool,
    /// Concurrency group: sys_urgent | shell_shared | ui_exclusive | app_general.
    #[serde(default)]
    pub concurrency_group: Option<String>,
    /// Which path delivered this copy: "relay" | "tailnet" | "local".
    #[serde(default)]
    pub hop: Option<String>,
}

impl Command {
    /// Idempotency key, scoped to the tool: (id, tool). The id alone is
    /// not enough — a caller that reuses an id across tools would
    /// otherwise be served another tool's cached result.
    pub fn key(&self) -> String {
        let base = self.idemp_key.as_deref().unwrap_or(&self.id);
        format!("{base}\u{1f}{}", self.tool)
    }
    pub fn is_expired(&self, now_ms: i64) -> bool {
        self.deadline_ms > 0 && now_ms > self.deadline_ms
    }
    pub fn group(&self) -> &str {
        if let Some(g) = self.concurrency_group.as_deref() {
            return g;
        }
        match self.tool.as_str() {
            "ping" | "status" | "linux.status" | "shell.check" | "privilege.status"
            | "curtain.status" | "vscreen.status" | "a11y.status" | "locktask.status"
            | "approvals.status" | "approvals.list" | "jobs.list"
            | "session.status" => "sys_urgent",
            "shell" | "linux.exec" | "lock.unlock" => "shell_shared",
            "browser.batch" | "browser.open" | "android.install" => "app_long",
            "vscreen.tap" | "vscreen.swipe" | "vscreen.key" | "vscreen.launch"
            | "vscreen.create" | "vscreen.close" | "session.cleanup"
            | "a11y.tap" | "a11y.type"
            | "a11y.scroll" | "a11y.back" | "a11y.home" | "browser.click"
            | "browser.type" => "ui_exclusive",
            _ => "app_general",
        }
    }
}

#[derive(Debug, Clone, PartialEq, Serialize, Deserialize)]
#[serde(rename_all = "snake_case")]
pub enum Status {
    Ok,
    Expired,
    Rejected,
    Error,
    Running,
}

#[derive(Debug, Clone, PartialEq, Serialize, Deserialize)]
pub struct Response {
    pub id: String,
    pub status: Status,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub result: Option<serde_json::Value>,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub error: Option<String>,
    /// "commd" for daemon-local tools, "app" when forwarded to the NSH app.
    pub via: String,
    pub exec_ms: u64,
    #[serde(default)]
    pub truncated: bool,
}

/// Ledger entry states (DESIGN.md §3.1: atomic IN_FLIGHT with result broadcast).
#[derive(Debug, Clone, PartialEq)]
pub enum EntryState {
    InFlight,
    Completed,
    Failed,
    Expired,
}

#[derive(Debug, Clone)]
pub struct LedgerEntry {
    pub state: EntryState,
    pub result: Option<Response>,
    pub inserted_ms: i64,
}

/// Outcome of attempting to claim a command for execution.
#[derive(Debug, PartialEq)]
pub enum Claim {
    /// Caller won the claim and must execute, then call `finish`.
    Execute,
    /// Already finished; carries the cached response.
    Cached(Response),
    /// Same key currently executing; caller should subscribe/wait, not execute.
    InFlight,
    /// Deadline already passed at ingress; do not execute.
    Expired,
}

/// In-memory ledger. The production daemon persists the same state machine
/// to disk (write-ahead) so a daemon restart cannot resurrect a command.
pub struct Ledger {
    entries: Mutex<HashMap<String, LedgerEntry>>,
}

impl Ledger {
    pub fn new() -> Self {
        Self { entries: Mutex::new(HashMap::new()) }
    }

    /// Ingress gate: TTL check first, then atomic claim.
    /// This is the single point that makes late/duplicate execution impossible.
    pub fn claim(&self, cmd: &Command, now_ms: i64) -> Claim {
        if cmd.is_expired(now_ms) {
            return Claim::Expired;
        }
        let mut map = self.entries.lock().unwrap();
        if map.len() > 2048 {
            map.retain(|_, e| e.state == EntryState::InFlight || now_ms - e.inserted_ms < 600_000);
        }
        match map.get(cmd.key().as_str()) {
            Some(e) if e.state == EntryState::Completed || e.state == EntryState::Failed => {
                Claim::Cached(e.result.clone().expect("finished entries carry a result"))
            }
            Some(e) if e.state == EntryState::InFlight => Claim::InFlight,
            Some(e) if e.state == EntryState::Expired => Claim::Expired,
            _ => {
                map.insert(
                    cmd.key(),
                    LedgerEntry { state: EntryState::InFlight, result: None, inserted_ms: now_ms },
                );
                Claim::Execute
            }
        }
    }

    /// Dispatch-time re-check: a command that waited in a queue past its
    /// deadline must be dropped here, immediately before execution starts.
    pub fn still_valid(&self, cmd: &Command, now_ms: i64) -> bool {
        if cmd.is_expired(now_ms) {
            let mut map = self.entries.lock().unwrap();
            if let Some(e) = map.get_mut(cmd.key().as_str()) {
                if e.state == EntryState::InFlight {
                    e.state = EntryState::Expired;
                }
            }
            return false;
        }
        true
    }

    pub fn finish(&self, cmd: &Command, resp: Response) {
        let mut map = self.entries.lock().unwrap();
        let transient_bridge_err = matches!(
            resp.error.as_deref(),
            Some("app_not_connected") | Some("app_channel_closed")
        );
        if transient_bridge_err {
            map.remove(cmd.key().as_str());
            return;
        }
        if let Some(e) = map.get_mut(cmd.key().as_str()) {
            e.state = if resp.status == Status::Ok { EntryState::Completed } else { EntryState::Failed };
            e.result = Some(resp);
        }
    }
}

/// Concurrency slot limits per group (DESIGN.md §3.1).
pub fn group_limit(group: &str) -> usize {
    match group {
        "sys_urgent" => 8,
        "shell_shared" => 4,
        "ui_exclusive" => 1,
        "app_long" => 2,
        _ => 4, // app_general and unknown groups
    }
}

/// Per-group hard execution timeout, seconds (DESIGN.md §3.1).
pub fn group_timeout_s(group: &str) -> u64 {
    match group {
        "sys_urgent" => 5,
        "shell_shared" => 60,
        "ui_exclusive" => 30, // 覆盖 CoreMain.waitUntil(15s) 与 VScreenCore.ensure(14s)
        "app_long" => 130,    // 覆盖 browser.batch(120s) 与 android.install(120s)
        _ => 30,
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    fn cmd(id: &str, deadline_ms: i64) -> Command {
        Command {
            id: id.into(),
            idemp_key: None,
            trace_id: None,
            tool: "ping".into(),
            args: serde_json::Value::Null,
            issued_ms: deadline_ms - 10_000,
            deadline_ms,
            stream: false,
            concurrency_group: None,
            hop: None,
        }
    }

    #[test]
    fn expired_at_ingress_is_never_claimed() {
        let l = Ledger::new();
        assert_eq!(l.claim(&cmd("a", 1_000), 2_000), Claim::Expired);
    }

    #[test]
    fn duplicate_delivery_gets_cached_result() {
        let l = Ledger::new();
        let c = cmd("a", 10_000);
        assert_eq!(l.claim(&c, 100), Claim::Execute);
        l.finish(&c, Response {
            id: "a".into(), status: Status::Ok, result: Some(serde_json::json!({"pong":true})),
            error: None, via: "commd".into(), exec_ms: 1, truncated: false,
        });
        match l.claim(&c, 200) {
            Claim::Cached(r) => assert_eq!(r.status, Status::Ok),
            other => panic!("expected Cached, got {:?}", other),
        }
    }

    #[test]
    fn same_id_different_tool_is_not_cached() {
        // Regression: the ledger key used to be the bare id, so a second
        // tool reusing an id was served the first tool's cached result.
        let l = Ledger::new();
        let c1 = cmd("a", 10_000);
        assert_eq!(l.claim(&c1, 100), Claim::Execute);
        l.finish(&c1, Response {
            id: "a".into(), status: Status::Ok, result: Some(serde_json::json!({"pong":true})),
            error: None, via: "commd".into(), exec_ms: 1, truncated: false,
        });
        let mut c2 = cmd("a", 10_000);
        c2.tool = "status".into();
        assert_eq!(l.claim(&c2, 200), Claim::Execute);
    }

    #[test]
    fn concurrent_duplicate_is_in_flight_not_reexecuted() {
        let l = Ledger::new();
        let c = cmd("a", 10_000);
        assert_eq!(l.claim(&c, 100), Claim::Execute);
        assert_eq!(l.claim(&c, 101), Claim::InFlight);
    }

    #[test]
    fn queue_wait_past_deadline_drops_at_dispatch() {
        let l = Ledger::new();
        let c = cmd("a", 1_000);
        assert_eq!(l.claim(&c, 100), Claim::Execute);
        assert!(!l.still_valid(&c, 2_000), "must drop instead of executing late");
        // And a redelivery afterwards reports Expired, never Execute.
        assert_eq!(l.claim(&c, 2_001), Claim::Expired);
    }
}
