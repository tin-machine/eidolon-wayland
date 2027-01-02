//! 固定launcherのJSON lineとheartbeat。利用者のpath/argvはSSH commandへ挿入しない。
use crate::forward_probe::valid_nonce;
use eidolon_model::gui_session_policy::GuiUnresponsiveGrace;
use eidolon_model::{
    ids::{CommandSeq, SessionId, TerminalId},
    workload::Telemetry,
};
use russh::{Channel, ChannelMsg, client};
use serde::{Deserialize, Serialize};
use sha2::{Digest, Sha256};
use tokio::time::{Duration, Instant, sleep_until, timeout};
use tokio_util::sync::CancellationToken;

const HOME: &str = "/data/data/com.termux/files/home";
const PYTHON: &str = "/data/data/com.termux/files/usr/bin/python3";
const SCRIPT_PATH: &str = "/data/data/com.termux/files/home/.local/lib/eidolon/eidolon-session.py";
const SCRIPT: &[u8] = include_bytes!("../../../scripts/termux/eidolon-session.py");
const LINE_BYTES: usize = 16384;
const FIRST_FOOT_BACKGROUND_SCRIPT: &str =
    "5ed045564c33cffefb12da41e355b0ce26b024dde2668a7049aa59651e7c49ff";
const PRE_FOOT_BACKGROUND_SCRIPT: &str =
    "51b79d73ff93cdd30b4ee325a4ac8be9a3bd0cddd4c74f76f16d68b53832c47f";
const PRE_USER_FONT_SCRIPT: &str =
    "3ee3bb20440f41b3eb5fb62c55d8e9643373d11f51caf941bd660b21a0996322";
const PRE_APP_COMPRESSION_SCRIPT: &str =
    "fcf925114a39df528df96c6348dbf6d2b30419d3ab4d31676b0393225c064a6b";
const PRE_GUI_LEASE_SCRIPT: &str =
    "367038cae451c6a16436a4354db80ed02db659f50e0182da6d0bc00dd3e44c94";

pub fn command(mode: &str, nonce: &str) -> Result<String, &'static str> {
    if !matches!(
        mode,
        "prepare" | "echo" | "pattern" | "foot" | "foot_fixture" | "cleanup"
    ) || !valid_nonce(nonce)
    {
        return Err("INVALID_ARGUMENT");
    }
    Ok(format!("'{PYTHON}' '{SCRIPT_PATH}' '{mode}' '{nonce}'"))
}
pub(crate) async fn shelf<H: russh::client::Handler>(
    client: &russh::client::Handle<H>,
    path: &str,
    diagnostics: bool,
    known_icons: &[String],
    cancel: &CancellationToken,
) -> Result<serde_json::Value, &'static str> {
    const SOURCE: &str = concat!(
        include_str!("../../../scripts/launcher_icons.py"),
        "\n",
        include_str!("../../../scripts/termux/eidolon-shelf.py")
    );
    if known_icons.len() > 128
        || known_icons.iter().any(|hash| {
            hash.len() != 64
                || !hash
                    .bytes()
                    .all(|c| c.is_ascii_digit() || (b'a'..=b'f').contains(&c))
        })
    {
        return Err("INVALID_ARGUMENT");
    }
    let encoded: String = path.bytes().map(|b| format!("{b:02x}")).collect();
    let command = format!(
        "exec {PYTHON} -I -B -c '{}' {encoded} {},{FIRST_FOOT_BACKGROUND_SCRIPT},{PRE_FOOT_BACKGROUND_SCRIPT},{PRE_USER_FONT_SCRIPT},{PRE_APP_COMPRESSION_SCRIPT},{PRE_GUI_LEASE_SCRIPT} {} '{}'",
        SOURCE.replace(char::from(39), "'\\''"),
        script_hash(),
        u8::from(diagnostics),
        known_icons.join(",")
    );
    let read = async {
        let channel = client
            .channel_open_session()
            .await
            .map_err(|_| "SSH_IO_FAILED")?;
        crate::exec::json_bounded(channel, command, 512 * 1024).await
    };
    tokio::select! { _ = cancel.cancelled() => Err("CANCELLED"),
        result = timeout(Duration::from_secs(8), read) => result.map_err(|_| "CATALOG_TIMEOUT")?,
    }
}

const SPATIAL_SOURCE: &str = include_str!("../../../scripts/termux/eidolon-spatial-fetch.py");
const SPATIAL_OUTPUT_BYTES: usize = 256 * 1024;
const SPATIAL_ACK_MAX: usize = 64;

// 空間CLI（#201）の依頼取得。利用者の入力はargvへ入れず、固定sourceだけを実行する。
fn spatial_fetch_command() -> String {
    format!(
        "exec {PYTHON} -I -B -c '{}'",
        SPATIAL_SOURCE.replace(char::from(39), "'\\''")
    )
}

/// 依頼IDは32桁の小文字16進数（uuid4のhex表記）だけを受け付ける。
pub(crate) fn valid_spatial_id(id: &str) -> bool {
    id.len() == 32
        && id
            .bytes()
            .all(|c| c.is_ascii_digit() || (b'a'..=b'f').contains(&c))
}

// ack対象は依頼IDだけを受け付け、それ以外はchannelを開く前に弾く。
fn spatial_ack_command(ids: &[String]) -> Result<String, &'static str> {
    if ids.is_empty() || ids.len() > SPATIAL_ACK_MAX || ids.iter().any(|id| !valid_spatial_id(id))
    {
        return Err("INVALID_ARGUMENT");
    }
    Ok(format!(
        "exec {PYTHON} -I -B -c '{}' ack {}",
        SPATIAL_SOURCE.replace(char::from(39), "'\\''"),
        ids.join(" ")
    ))
}

async fn spatial_exec<H: russh::client::Handler>(
    client: &russh::client::Handle<H>,
    command: String,
    cancel: &CancellationToken,
) -> Result<serde_json::Value, &'static str> {
    let read = async {
        let channel = client
            .channel_open_session()
            .await
            .map_err(|_| "SSH_IO_FAILED")?;
        crate::exec::json_bounded(channel, command, SPATIAL_OUTPUT_BYTES).await
    };
    tokio::select! { _ = cancel.cancelled() => Err("CANCELLED"),
        result = timeout(Duration::from_secs(8), read) => result.map_err(|_| "SPATIAL_TIMEOUT")?,
    }
}

pub(crate) async fn spatial_fetch<H: russh::client::Handler>(
    client: &russh::client::Handle<H>,
    cancel: &CancellationToken,
) -> Result<serde_json::Value, &'static str> {
    spatial_exec(client, spatial_fetch_command(), cancel).await
}

pub(crate) async fn spatial_ack<H: russh::client::Handler>(
    client: &russh::client::Handle<H>,
    ids: &[String],
    cancel: &CancellationToken,
) -> Result<serde_json::Value, &'static str> {
    // 不正なIDではchannelを開かない。
    let command = spatial_ack_command(ids)?;
    spatial_exec(client, command, cancel).await
}

pub fn remote_path(nonce: &str) -> Result<String, &'static str> {
    if !valid_nonce(nonce) {
        return Err("INVALID_ARGUMENT");
    }
    Ok(format!("{HOME}/.eidolon/s-{nonce}/p"))
}
#[derive(Clone, Debug, Serialize, Deserialize, PartialEq, Eq)]
#[serde(deny_unknown_fields)]
pub struct Identity {
    pub pid: u32,
    pub start: String,
    pub group: u32,
    pub state: String,
}
impl Identity {
    pub(crate) fn valid(&self) -> bool {
        self.pid > 0
            && self.group == self.pid
            && !self.start.is_empty()
            && self.start.len() <= 32
            && self.start.bytes().all(|b| b.is_ascii_digit())
            && self.state.len() == 1
    }
}
#[derive(Clone, Debug, Serialize, Deserialize)]
#[serde(deny_unknown_fields)]
pub struct Metrics {
    pub bytes: u64,
    pub truncated: bool,
    pub retained: usize,
}
impl Metrics {
    fn valid(&self) -> bool {
        self.retained == self.bytes.min(65536) as usize && self.truncated == (self.bytes > 65536)
    }
}
#[derive(Clone, Debug, Serialize, Deserialize)]
#[serde(deny_unknown_fields)]
pub struct Copy {
    pub size: u64,
    pub bytes: u64,
    pub sha256: String,
    pub tail_matched: bool,
}
#[derive(Clone, Debug, Serialize, Deserialize)]
#[serde(deny_unknown_fields)]
pub struct Echo {
    pub schema: u32,
    pub result: String,
    pub uid: u32,
    pub channels: usize,
    pub bytes: u64,
    pub copies: Vec<Copy>,
}
#[derive(Clone, Debug, Serialize, Deserialize)]
#[serde(deny_unknown_fields)]
pub struct WaypipeTools {
    pub version: String,
    pub features: Vec<String>,
    pub unavailable: Vec<String>,
}
#[derive(Clone, Debug, Serialize, Deserialize)]
#[serde(deny_unknown_fields)]
pub struct FixtureTools {
    pub schema: u32,
    pub fixture_revision: String,
    pub frames: u32,
    pub sha256: String,
}
#[derive(Clone, Debug, Serialize, Deserialize)]
#[serde(deny_unknown_fields)]
pub struct FootTools {
    pub version: String,
}
#[derive(Clone, Debug, Serialize, Deserialize)]
#[serde(deny_unknown_fields)]
pub struct Tools {
    pub schema: u32,
    pub nonce: String,
    pub uid: u32,
    pub mode: String,
    pub waypipe: WaypipeTools,
    #[serde(default)]
    pub fixture: Option<FixtureTools>,
    #[serde(default)]
    pub foot: Option<FootTools>,
}
impl Tools {
    fn valid(&self) -> bool {
        self.schema == 1
            && self.waypipe.version == "0.11.3"
            && self.waypipe.features == ["lz4", "zstd"]
            && self.waypipe.unavailable == ["dmabuf", "video", "vaapi"]
            && match self.mode.as_str() {
                "pattern" => {
                    self.foot.is_none()
                        && self.fixture.as_ref().is_some_and(|f| {
                            f.schema == 1
                                && f.fixture_revision == "eidolon-shm-client-v1"
                                && f.frames == 100
                                && f.sha256.len() == 64
                                && f.sha256
                                    .bytes()
                                    .all(|b| b.is_ascii_digit() || (b'a'..=b'f').contains(&b))
                        })
                }
                "foot" | "foot_fixture" => {
                    self.fixture.is_none()
                        && self.foot.as_ref().is_some_and(|f| f.version == "1.28.0")
                }
                _ => false,
            }
    }
}
#[derive(Clone, Debug, Serialize, Deserialize)]
#[serde(deny_unknown_fields)]
pub struct Pattern {
    pub schema: u32,
    pub result: String,
    pub fixture_revision: String,
    pub uid: u32,
    pub protocol: serde_json::Value,
}
impl Pattern {
    fn valid(&self) -> bool {
        self.schema == 1
            && self.result == "pass"
            && self.fixture_revision == "eidolon-shm-client-v1"
            && self.protocol["protocol_error"] == false
            && ["frames", "callbacks", "releases"]
                .iter()
                .all(|key| self.protocol[key].as_u64() == Some(100))
            && ["configures", "acks"]
                .iter()
                .all(|key| self.protocol[key].as_u64().is_some_and(|n| n > 0))
    }
}
#[derive(Clone, Debug, Serialize, Deserialize)]
#[serde(deny_unknown_fields)]
pub struct Finished {
    pub schema: u32,
    pub nonce: String,
    pub uid: u32,
    pub reason: String,
    pub child: Option<Identity>,
    pub exit_status: Option<u32>,
    pub exit_signal: Option<u32>,
    pub term_sent: bool,
    pub kill_sent: bool,
    pub cleaned: bool,
    pub group_alive: bool,
    pub pipes_closed: bool,
    pub stdout: Metrics,
    pub stderr: Metrics,
    #[serde(default)]
    pub echo: Option<Echo>,
    #[serde(default)]
    pub pattern: Option<Pattern>,
    #[serde(default)]
    pub error: Option<String>,
    #[serde(default)]
    pub gui_children: Option<GuiSummary>,
    #[serde(default)]
    pub gui_receipts: Vec<GuiExited>,
}
impl Finished {
    fn valid(&self) -> bool {
        matches!(
            self.reason.as_str(),
            "Completed"
                | "Stop"
                | "EOF"
                | "LeaseExpired"
                | "ControlInvalid"
                | "CleanupTimeout"
                | "IOFailed"
                | "Signal"
        ) && self.error.as_ref().is_none_or(|e| {
            matches!(
                e.as_str(),
                "CONTROL_INVALID"
                    | "DEPENDENCY_NOT_READY"
                    | "CHILD_SPAWN_FAILED"
                    | "CLEANUP_FAILED"
            )
        }) && self.child.as_ref().is_none_or(Identity::valid)
            && self.stdout.valid()
            && self.stderr.valid()
            && self.echo.as_ref().is_none_or(|e| {
                e.schema == 1
                    && e.result == "pass"
                    && e.channels == 6
                    && e.copies.len() == 6
                    && e.copies.iter().all(|c| {
                        c.sha256.len() == 64
                            && c.sha256
                                .bytes()
                                .all(|b| b.is_ascii_digit() || (b'a'..=b'f').contains(&b))
                    })
            })
            && self
                .pattern
                .as_ref()
                .is_none_or(|p| p.uid == self.uid && p.valid())
            && self.gui_children.as_ref().is_none_or(GuiSummary::valid)
            && (!self.cleaned
                || self
                    .gui_children
                    .as_ref()
                    .is_none_or(|g| g.active == 0 && !g.cleanup_pending))
            && self.gui_receipts.len() <= 16
            && self
                .gui_receipts
                .iter()
                .all(|r| r.valid() && r.nonce == self.nonce && r.uid == self.uid)
    }
}
#[derive(Deserialize)]
#[serde(deny_unknown_fields)]
struct Prepared {
    schema: u32,
    nonce: String,
    uid: u32,
    socket: String,
    launcher_sha256: String,
    #[serde(default)]
    gui_lease_v1: bool,
}
#[derive(Deserialize)]
#[serde(deny_unknown_fields)]
struct GuiLease {
    schema: u32,
    nonce: String,
    uid: u32,
    seconds: GuiUnresponsiveGrace,
}
#[derive(Deserialize)]
#[serde(deny_unknown_fields)]
struct Started {
    schema: u32,
    nonce: String,
    uid: u32,
    child: Identity,
}
#[derive(Clone, Debug, Serialize, Deserialize)]
#[serde(deny_unknown_fields)]
pub struct TerminalOpened {
    pub schema: u32,
    pub nonce: String,
    pub uid: u32,
    pub request_id: Option<CommandSeq>,
    pub success: bool,
    pub ordinal: u32,
    #[serde(default)]
    pub error: Option<crate::catalog::Error>,
    #[serde(default)]
    pub mode: crate::catalog::Mode,
}

#[derive(Clone, Debug, Serialize, Deserialize)]
#[serde(deny_unknown_fields)]
pub struct GuiProcess {
    pub pid: u32,
    pub start: String,
    pub group: u32,
}
impl GuiProcess {
    fn valid(&self) -> bool {
        self.pid > 0
            && self.group == self.pid
            && !self.start.is_empty()
            && self.start.len() <= 32
            && self.start.bytes().all(|b| b.is_ascii_digit())
    }
}
#[derive(Clone, Debug, Serialize, Deserialize)]
#[serde(deny_unknown_fields)]
pub struct GuiSummary {
    pub schema: u32,
    pub active: u32,
    pub started: u32,
    pub retired: u32,
    pub cleanup_pending: bool,
}
impl GuiSummary {
    fn valid(&self) -> bool {
        self.schema == 1 && self.active <= 9
    }
}
#[derive(Clone, Debug, Serialize, Deserialize)]
#[serde(deny_unknown_fields)]
pub struct GuiState {
    pub schema: u32,
    pub nonce: String,
    pub uid: u32,
    pub session: SessionId,
    pub summary: GuiSummary,
}
#[derive(Clone, Debug, Serialize, Deserialize)]
#[serde(deny_unknown_fields)]
pub struct GuiExited {
    pub schema: u32,
    pub nonce: String,
    pub uid: u32,
    pub session: SessionId,
    pub request_id: Option<CommandSeq>,
    pub terminal_id: TerminalId,
    pub app_id: String,
    pub worker: Option<GuiProcess>,
    pub child: Option<GuiProcess>,
    pub child_returncode: Option<i32>,
    pub worker_returncode: i32,
    pub reason: String,
    pub cleanup_complete: bool,
    pub pipes_closed: bool,
    pub assets_runtime_unchanged: bool,
    pub term_signals: u32,
    pub kill_signals: u32,
    pub reaped: u32,
    pub open_pidfds: u32,
}
impl GuiExited {
    fn valid(&self) -> bool {
        self.schema == 1
            && self.cleanup_complete
            && self.pipes_closed
            && self.worker_returncode == 0
            && self.open_pidfds == 0
            && self.worker.as_ref().is_none_or(GuiProcess::valid)
            && self.child.as_ref().is_none_or(GuiProcess::valid)
            && self
                .child_returncode
                .is_none_or(|c| (-255..=255).contains(&c))
            && self.term_signals <= 65536
            && self.kill_signals <= 65536
            && self.reaped <= 65536
            && matches!(
                self.reason.as_str(),
                "natural"
                    | "signal"
                    | "control_eof"
                    | "cancel"
                    | "output_limit"
                    | "failed"
                    | "unsupported"
            )
            && eidolon_model::window_launch::gui_app_id(&self.nonce, self.terminal_id).as_ref()
                == Some(&self.app_id)
    }
}
pub use eidolon_model::window_launch::TerminalLaunch;

#[derive(Deserialize)]
#[serde(tag = "type", rename_all = "snake_case")]
enum Frame {
    Prepared(Prepared),
    #[serde(rename = "gui_lease_v1")]
    GuiLeaseV1(GuiLease),
    Tools(Tools),
    ChildStarted(Started),
    TerminalOpened(TerminalOpened),
    #[serde(rename = "gui_state_v1")]
    GuiStateV1(GuiState),
    #[serde(rename = "gui_exited_v1")]
    GuiExitedV1(GuiExited),
    #[serde(rename = "workload_v1")]
    WorkloadV1(Telemetry),
    CatalogV1(crate::catalog::Reply),
    Finished(Finished),
}

#[derive(Clone, Debug, Default, Serialize)]
pub struct Report {
    pub phase: &'static str,
    pub gui_lease_supported: bool,
    pub foot_background_supported: bool,
    pub gui_grace_seconds: Option<u32>,
    pub terminal_count: u32,
    pub terminal_pending: Option<CommandSeq>,
    pub last_terminal: Option<TerminalOpened>,
    pub gui_state: Option<GuiState>,
    pub gui_receipts: Vec<GuiExited>,
    pub terminal_launches: Vec<TerminalLaunch>,
    pub workload: Option<Telemetry>,
    pub tools: Option<Tools>,
    pub child: Option<Identity>,
    pub finished: Option<Finished>,
    pub stdout_bytes: u64,
    pub stderr_bytes: u64,
    pub eof: bool,
    pub exit_status: Option<u32>,
    pub exit_signal: bool,
    pub cleanup_pending: bool,
    pub error: Option<&'static str>,
}
pub struct Launcher {
    // カタログのlabel/path/argvを通常のReport/receiptへ含めない。
    catalog_pending: Option<CommandSeq>,
    catalog_reply: Option<crate::catalog::Reply>,
    last_catalog_request: Option<CommandSeq>,
    terminal_session: Option<SessionId>,
    next_terminal: Option<TerminalId>,
    structured_start: bool,
    expected_tools: Option<String>,
    pending_gui_lease: Option<GuiUnresponsiveGrace>,
    channel: Option<Channel<client::Msg>>,
    nonce: String,
    uid: u32,
    expected_socket: String,
    beat_every: Duration,
    heartbeats: bool,
    cancel: CancellationToken,
    heartbeat: Instant,
    stopping: Option<Instant>,
    deadline: Instant,
    pending: Vec<u8>,
    pub report: Report,
}
impl Launcher {
    pub(crate) async fn open_recorded<H: client::Handler>(
        client: &client::Handle<H>,
        nonce: &str,
        uid: u32,
        cancel: CancellationToken,
        before_exec: impl FnOnce() -> Result<(), &'static str>,
    ) -> Result<Self, &'static str> {
        let text = command("prepare", nonce)?;
        let channel = tokio::select! {biased;
            _=cancel.cancelled()=>return Err("CANCELLED"),
            channel=timeout(Duration::from_secs(5),client.channel_open_session())=>channel,
        }
        .map_err(|_| "EXEC_TIMEOUT")?
        .map_err(|_| "SSH_IO_FAILED")?;
        if cancel.is_cancelled() {
            let _ = timeout(Duration::from_secs(1), channel.close()).await;
            return Err("CANCELLED");
        }
        if let Err(error) = before_exec() {
            let _ = timeout(Duration::from_secs(1), channel.close()).await;
            return Err(error);
        }
        // 永続化後はprepareを送ってからcancelを処理する。所有者にEOF/Stop回収を任せる。
        let exec = timeout(Duration::from_secs(2), channel.exec(true, text)).await;
        if !matches!(exec, Ok(Ok(()))) {
            let _ = timeout(Duration::from_secs(1), channel.close()).await;
            return Err("SSH_IO_FAILED");
        }
        Self::from_channel(channel, nonce, uid, cancel)
    }
    fn from_channel(
        channel: Channel<client::Msg>,
        nonce: &str,
        uid: u32,
        cancel: CancellationToken,
    ) -> Result<Self, &'static str> {
        Ok(Self {
            catalog_pending: None,
            catalog_reply: None,
            last_catalog_request: None,
            terminal_session: None,
            next_terminal: Some(TerminalId::new(1).unwrap()),
            structured_start: false,
            expected_tools: None,
            pending_gui_lease: None,
            expected_socket: remote_path(nonce)?,
            beat_every: Duration::from_secs(10),
            heartbeats: true,
            channel: Some(channel),
            nonce: nonce.into(),
            uid,
            cancel,
            heartbeat: Instant::now() + Duration::from_secs(10),
            stopping: None,
            deadline: Instant::now() + Duration::from_secs(5),
            pending: Vec::new(),
            report: Report {
                phase: "preparing",
                cleanup_pending: true,
                ..Default::default()
            },
        })
    }
    pub async fn start_echo(&mut self) -> Result<(), &'static str> {
        if self.report.phase != "prepared" || self.stopping.is_some() {
            return Err("NOT_READY");
        }
        self.control("start", Some("echo")).await?;
        self.report.phase = "starting";
        self.deadline = Instant::now() + Duration::from_secs(70);
        Ok(())
    }
    /// 認証・helper hash照合後の同じleaseで照会する。照会はappを起動しない。
    pub async fn catalog(
        &mut self,
        request: CommandSeq,
        operation: crate::catalog::Operation,
    ) -> Result<crate::catalog::Reply, &'static str> {
        if !matches!(self.report.phase, "prepared" | "running")
            || self.stopping.is_some()
            || self.catalog_pending.is_some()
            || self
                .last_catalog_request
                .is_some_and(|last| request <= last)
        {
            return Err("NOT_READY");
        }
        if !operation.valid() {
            return Err("INVALID_ARGUMENT");
        }
        self.catalog_pending = Some(request);
        self.last_catalog_request = Some(request);
        self.catalog_reply = None;
        self.send_frame(
            serde_json::json!({"type":"catalog_v1", "schema":1, "nonce":self.nonce,
            "request_id":request, "operation":operation}),
        )
        .await?;
        timeout(Duration::from_secs(5), async {
            while self.catalog_reply.is_none() {
                self.next().await?;
                if self.report.phase == "finished" || self.stopping.is_some() {
                    return Err("CANCELLED");
                }
            }
            self.catalog_reply.take().ok_or("PROTOCOL_ERROR")
        })
        .await
        .map_err(|_| "CATALOG_TIMEOUT")?
    }
    /// remote helperの版を照合してからforward/startへ進む。Echo経路には要求しない。
    pub async fn inspect_tools(&mut self, mode: &str) -> Result<Tools, &'static str> {
        if self.report.phase != "prepared"
            || self.stopping.is_some()
            || self.report.tools.is_some()
            || self.expected_tools.is_some()
            || !matches!(mode, "pattern" | "foot" | "foot_fixture")
        {
            return Err("NOT_READY");
        }
        self.expected_tools = Some(mode.into());
        self.deadline = Instant::now() + Duration::from_secs(12);
        self.control("inspect_tools", Some(mode)).await?;
        while self.report.tools.is_none() {
            self.next().await?;
            if self.report.phase == "finished" {
                return Err("DEPENDENCY_NOT_READY");
            }
        }
        let tools = self.report.tools.clone().ok_or("DEPENDENCY_NOT_READY")?;
        if tools.mode != mode {
            return Err("PROTOCOL_ERROR");
        }
        Ok(tools)
    }
    pub async fn set_gui_lease(&mut self, grace: GuiUnresponsiveGrace) -> Result<(), &'static str> {
        if self.report.phase != "prepared"
            || self.stopping.is_some()
            || self.pending_gui_lease.is_some()
            || self.report.gui_grace_seconds.is_some()
        {
            return Err("NOT_READY");
        }
        if !self.report.gui_lease_supported {
            return Ok(());
        }
        self.pending_gui_lease = Some(grace);
        self.deadline = Instant::now() + Duration::from_secs(5);
        self.send_frame(serde_json::json!({"type":"set_gui_lease_v1","schema":1,
            "nonce":self.nonce,"seconds":grace}))
            .await?;
        while self.pending_gui_lease.is_some() && self.report.phase == "prepared" {
            self.next().await?;
        }
        if self.report.gui_grace_seconds != Some(grace.seconds()) {
            return Err("GUI_LEASE_REJECTED");
        }
        Ok(())
    }

    pub async fn gui_liveness(&mut self) -> Result<(), &'static str> {
        let Some(seconds) = self.report.gui_grace_seconds else {
            return Ok(());
        };
        if self.report.phase != "running" || self.stopping.is_some() {
            return Ok(());
        }
        self.control("heartbeat", None).await?;
        self.deadline = Instant::now() + Duration::from_secs(u64::from(seconds) + 30);
        Ok(())
    }

    pub async fn start_app(&mut self, mode: &str, session: SessionId) -> Result<(), &'static str> {
        self.start_app_target(mode, session, None).await
    }
    /// 初回GUIも同じFootserver anchorで開始する。targetは固定typed capの構造化値だけ。
    pub async fn start_app_target(
        &mut self,
        mode: &str,
        session: SessionId,
        target: Option<crate::catalog::Target>,
    ) -> Result<(), &'static str> {
        if self.report.phase != "prepared"
            || self.stopping.is_some()
            || !matches!(mode, "pattern" | "foot" | "foot_fixture")
            || self.report.tools.as_ref().is_none_or(|t| t.mode != mode)
            || target
                .as_ref()
                .is_some_and(|t| !t.valid() || !matches!(mode, "foot" | "foot_fixture"))
        {
            return Err("NOT_READY");
        }
        let background = target
            .as_ref()
            .and_then(crate::catalog::Target::foot_background);
        if background.is_some() && !self.report.foot_background_supported {
            return Err("FOOT_PRESET_UNSUPPORTED");
        }
        self.structured_start = target.is_some();
        if matches!(mode, "foot" | "foot_fixture") {
            let terminal = self.allocate_terminal(None, background)?;
            self.terminal_session = Some(session);
            let mut frame = serde_json::json!({"type":"start_terminal_v1","schema":1,"nonce":self.nonce,
                "mode":mode,"session":session,"terminal_id":terminal});
            if let Some(target) = target {
                frame["type"] = "start_application_v1".into();
                frame["target"] = serde_json::to_value(target).map_err(|_| "INVALID_ARGUMENT")?;
            }
            self.send_frame(frame).await?;
        } else {
            self.control("start", Some(mode)).await?;
        }
        self.report.phase = "starting";
        self.deadline = Instant::now() + Duration::from_secs(70);
        Ok(())
    }
    pub async fn observe_workload(&mut self, enabled: bool) -> Result<(), &'static str> {
        let session = self.terminal_session.ok_or("NOT_READY")?;
        self.send_frame(serde_json::json!({"type":"observe_workload_v1","schema":1,
            "nonce":self.nonce,"session":session,"enabled":enabled}))
            .await
    }
    pub async fn open_terminal(&mut self, request: CommandSeq) -> Result<(), &'static str> {
        self.launch_terminal(request, None).await
    }
    pub async fn launch_terminal(
        &mut self,
        request: CommandSeq,
        target: Option<crate::catalog::Target>,
    ) -> Result<(), &'static str> {
        if target.as_ref().is_some_and(|target| !target.valid()) {
            return Err("INVALID_ARGUMENT");
        }
        if self.report.phase != "running"
            || self.stopping.is_some()
            || self.report.terminal_count == 0
            || self.report.terminal_pending.is_some()
            || self
                .report
                .tools
                .as_ref()
                .is_none_or(|t| !matches!(t.mode.as_str(), "foot" | "foot_fixture"))
        {
            return Err("NOT_READY");
        }
        let background = target
            .as_ref()
            .and_then(crate::catalog::Target::foot_background);
        let terminal = self.allocate_terminal(Some(request), background)?;
        if background.is_some() && !self.report.foot_background_supported {
            self.report.terminal_launches.last_mut().unwrap().accepted = Some(false);
            self.report.last_terminal = Some(TerminalOpened {
                schema: 1,
                nonce: self.nonce.clone(),
                uid: self.uid,
                request_id: Some(request),
                success: false,
                ordinal: self.report.terminal_count,
                error: Some(crate::catalog::Error::FootPresetUnsupported),
                mode: crate::catalog::Mode::Terminal,
            });
            return Ok(());
        }
        let session = self.terminal_session.ok_or("NOT_READY")?;
        let mut frame = serde_json::json!({"type":"open_terminal_v1","schema":1,"nonce":self.nonce,"request_id":request,
                              "session":session,"terminal_id":terminal});
        if let Some(target) = target {
            frame["type"] = "open_terminal_v2".into();
            frame["target"] = serde_json::to_value(target).map_err(|_| "INVALID_ARGUMENT")?;
        }
        self.send_frame(frame).await?;
        self.report.terminal_pending = Some(request);
        Ok(())
    }
    fn allocate_terminal(
        &mut self,
        request: Option<CommandSeq>,
        foot_background: Option<crate::catalog::FootBackground>,
    ) -> Result<TerminalId, &'static str> {
        let terminal = self.next_terminal.ok_or("TERMINAL_ID_EXHAUSTED")?;
        self.next_terminal = terminal.checked_next();
        if self.report.terminal_launches.len() == 64 {
            self.report.terminal_launches.remove(0);
        }
        self.report.terminal_launches.push(TerminalLaunch {
            foot_background,
            terminal_id: terminal,
            request_id: request,
            accepted: None,
            mode: crate::catalog::Mode::Terminal,
        });
        Ok(terminal)
    }
    pub(crate) fn suppress_heartbeat(&mut self) {
        self.heartbeats = false;
    }
    pub(crate) async fn control_eof(&mut self) -> Result<(), &'static str> {
        self.stopping = Some(Instant::now());
        self.deadline = Instant::now() + self.cleanup_window();
        timeout(
            Duration::from_secs(2),
            self.channel.as_ref().ok_or("STALE")?.eof(),
        )
        .await
        .map_err(|_| "SSH_IO_TIMEOUT")?
        .map_err(|_| "SSH_IO_FAILED")
    }
    async fn control(&self, kind: &str, mode: Option<&str>) -> Result<(), &'static str> {
        let mut value = serde_json::json!({"type":kind,"nonce":self.nonce});
        if let Some(mode) = mode {
            value["mode"] = mode.into();
        }
        self.send_frame(value).await
    }
    async fn send_frame(&self, value: serde_json::Value) -> Result<(), &'static str> {
        let bytes = format!("{value}\n").into_bytes();
        timeout(
            Duration::from_secs(2),
            self.channel.as_ref().ok_or("STALE")?.data_bytes(bytes),
        )
        .await
        .map_err(|_| "SSH_IO_TIMEOUT")?
        .map_err(|_| "SSH_IO_FAILED")
    }
    pub async fn request_stop(&mut self) -> Result<(), &'static str> {
        if self.stopping.is_none() && self.report.phase != "finished" {
            self.stopping = Some(Instant::now());
            self.deadline = Instant::now() + self.cleanup_window();
            if self.report.finished.is_none() {
                self.control("stop", None).await?;
            }
        }
        Ok(())
    }
    fn cleanup_window(&self) -> Duration {
        Duration::from_secs(
            if self.structured_start
                || self.report.gui_state.is_some()
                || self.report.terminal_pending.is_some()
            {
                12
            } else {
                8
            },
        )
    }
    /// SSH channelを読み続けるcallerだけがheartbeatを送る。UI/coreではawaitしない。
    pub async fn next(&mut self) -> Result<Report, &'static str> {
        loop {
            if self.cancel.is_cancelled() {
                self.request_stop().await?;
            }
            let message = tokio::select! {
                biased;
                _=self.cancel.cancelled(),if self.stopping.is_none()=>{self.request_stop().await?;continue;},
                _=sleep_until(self.deadline)=>{self.report.error=Some("LAUNCHER_TIMEOUT");return Err("LAUNCHER_TIMEOUT");},
                _=sleep_until(self.heartbeat),if self.stopping.is_none() && self.heartbeats
                    && (self.report.gui_grace_seconds.is_none() || self.report.phase == "prepared")=>{
                    self.control("heartbeat",None).await?;
                    self.heartbeat=Instant::now()+self.beat_every;
                    // quietなterminalはstdoutを送らない。正常な制御送信で稼働中appの監視期限を延長する。
                    if self.report.phase == "running" && self.report.tools.as_ref().is_some_and(|t| matches!(t.mode.as_str(), "foot" | "foot_fixture")) {
                        self.deadline=Instant::now()+Duration::from_secs(70);
                    }
                    continue;
                },
                message=self.channel.as_mut().ok_or("STALE")?.wait()=>message,
            };
            match message {
                Some(ChannelMsg::Data { data }) => {
                    self.report.stdout_bytes =
                        self.report.stdout_bytes.saturating_add(data.len() as u64);
                    for byte in data {
                        if byte == b'\n' {
                            let line = std::mem::take(&mut self.pending);
                            self.frame(&line)?;
                        } else {
                            if self.pending.len() >= LINE_BYTES {
                                return Err("PROTOCOL_ERROR");
                            }
                            self.pending.push(byte);
                        }
                    }
                    return Ok(self.report.clone());
                }
                Some(ChannelMsg::ExtendedData { data, ext: 1 }) => {
                    self.report.stderr_bytes =
                        self.report.stderr_bytes.saturating_add(data.len() as u64);
                }
                Some(ChannelMsg::Eof) => self.report.eof = true,
                Some(ChannelMsg::ExitStatus { exit_status }) => {
                    self.report.exit_status = Some(exit_status)
                }
                Some(ChannelMsg::ExitSignal { .. }) => self.report.exit_signal = true,
                None | Some(ChannelMsg::Close) => {
                    if !self.pending.is_empty()
                        || !self.report.eof
                        || self.report.exit_status != Some(0)
                        || self.report.exit_signal
                        || self.report.finished.is_none()
                    {
                        return Err("REMOTE_EXIT");
                    }
                    self.report.phase = "finished";
                    self.report.cleanup_pending = !self
                        .report
                        .finished
                        .as_ref()
                        .is_some_and(|r| r.cleaned && !r.group_alive && r.pipes_closed);
                    self.close().await;
                    return Ok(self.report.clone());
                }
                Some(ChannelMsg::Failure | ChannelMsg::ExtendedData { .. }) => {
                    return Err("PROTOCOL_ERROR");
                }
                _ => (),
            }
        }
    }
    fn frame(&mut self, line: &[u8]) -> Result<(), &'static str> {
        let frame: Frame = serde_json::from_slice(line).map_err(|_| "PROTOCOL_ERROR")?;
        match frame {
            Frame::CatalogV1(value) => {
                if !value.valid()
                    || value.nonce != self.nonce
                    || value.uid != self.uid
                    || Some(value.request_id) != self.catalog_pending
                    || self.catalog_reply.is_some()
                {
                    return Err("PROTOCOL_ERROR");
                }
                self.catalog_pending = None;
                self.catalog_reply = Some(value);
            }
            Frame::Prepared(value) => {
                if self.report.phase != "preparing"
                    || value.schema != 1
                    || value.nonce != self.nonce
                    || value.uid != self.uid
                    || value.socket != self.expected_socket
                    || (value.gui_lease_v1
                        && value.launcher_sha256 != script_hash()
                        && value.launcher_sha256 != FIRST_FOOT_BACKGROUND_SCRIPT
                        && value.launcher_sha256 != PRE_FOOT_BACKGROUND_SCRIPT
                        && value.launcher_sha256 != PRE_USER_FONT_SCRIPT
                        && value.launcher_sha256 != PRE_APP_COMPRESSION_SCRIPT)
                    || (!value.gui_lease_v1 && value.launcher_sha256 != PRE_GUI_LEASE_SCRIPT)
                {
                    return Err("PROTOCOL_ERROR");
                }
                self.report.gui_lease_supported = value.gui_lease_v1;
                self.report.foot_background_supported = value.launcher_sha256 == script_hash()
                    || value.launcher_sha256 == FIRST_FOOT_BACKGROUND_SCRIPT;
                self.report.phase = "prepared";
                if self.stopping.is_none() {
                    self.deadline = Instant::now() + Duration::from_secs(60);
                }
            }
            Frame::GuiLeaseV1(value) => {
                if self.report.phase != "prepared"
                    || !self.report.gui_lease_supported
                    || self.pending_gui_lease != Some(value.seconds)
                    || value.schema != 1
                    || value.nonce != self.nonce
                    || value.uid != self.uid
                {
                    return Err("PROTOCOL_ERROR");
                }
                self.pending_gui_lease = None;
                self.report.gui_grace_seconds = Some(value.seconds.seconds());
            }
            Frame::ChildStarted(value) => {
                if self.report.phase != "starting"
                    || value.schema != 1
                    || value.nonce != self.nonce
                    || value.uid != self.uid
                    || !value.child.valid()
                {
                    return Err("PROTOCOL_ERROR");
                }
                self.report.child = Some(value.child);
                self.report.phase = "running";
                if let Some(seconds) = self.report.gui_grace_seconds {
                    self.deadline = Instant::now() + Duration::from_secs(u64::from(seconds) + 30);
                }
            }
            Frame::TerminalOpened(value) => {
                let initial = value.request_id.is_none() && self.report.terminal_count == 0;
                if value.schema != 1
                    || value.nonce != self.nonce
                    || value.uid != self.uid
                    || !matches!(self.report.phase, "running" | "finishing")
                    || (!initial
                        && (value.request_id.is_none()
                            || value.request_id != self.report.terminal_pending))
                    || value.ordinal != self.report.terminal_count + u32::from(value.success)
                    || (value.success && value.error.is_some())
                {
                    return Err("PROTOCOL_ERROR");
                }
                self.report.terminal_count = value.ordinal;
                self.report.terminal_pending = None;
                if self.terminal_session.is_some() {
                    let launch = self
                        .report
                        .terminal_launches
                        .iter_mut()
                        .rev()
                        .find(|launch| {
                            launch.request_id == value.request_id && launch.accepted.is_none()
                        })
                        .ok_or("PROTOCOL_ERROR")?;
                    launch.accepted = Some(value.success);
                    launch.mode = value.mode;
                }
                self.report.last_terminal = Some(value);
            }
            Frame::GuiStateV1(value) => {
                if value.schema != 1
                    || value.nonce != self.nonce
                    || value.uid != self.uid
                    || Some(value.session) != self.terminal_session
                    || !value.summary.valid()
                    || !matches!(self.report.phase, "running" | "finishing")
                {
                    return Err("PROTOCOL_ERROR");
                }
                self.report.gui_state = Some(value);
            }
            Frame::GuiExitedV1(value) => {
                if value.nonce != self.nonce
                    || value.uid != self.uid
                    || Some(value.session) != self.terminal_session
                    || !value.valid()
                    || !matches!(self.report.phase, "running" | "finishing")
                    || self
                        .report
                        .terminal_launches
                        .iter()
                        .find(|r| {
                            r.terminal_id == value.terminal_id && r.request_id == value.request_id
                        })
                        .is_none_or(|r| r.mode != crate::catalog::Mode::Gui || r.accepted.is_none())
                    || self
                        .report
                        .gui_receipts
                        .iter()
                        .any(|r| r.terminal_id == value.terminal_id)
                {
                    return Err("PROTOCOL_ERROR");
                }
                if self.report.gui_receipts.len() == 16 {
                    self.report.gui_receipts.remove(0);
                }
                self.report.gui_receipts.push(value);
            }
            Frame::WorkloadV1(value) => {
                if !matches!(self.report.phase, "starting" | "running" | "finishing")
                    || Some(value.session) != self.terminal_session
                    || value.nonce != self.nonce
                    || value.uid != self.uid
                    || !value.valid()
                    || self
                        .report
                        .workload
                        .as_ref()
                        .is_some_and(|before| !value.follows(before))
                    || value
                        .registrations
                        .iter()
                        .map(|r| r.terminal_id)
                        .chain(value.workloads.iter().map(|w| w.terminal_id))
                        .any(|id| {
                            self.next_terminal.is_some_and(|next| id >= next)
                                || self.report.terminal_launches.iter().any(|launch| {
                                    launch.terminal_id == id && launch.accepted == Some(false)
                                })
                        })
                {
                    return Err("PROTOCOL_ERROR");
                }
                self.report.workload = Some(value);
            }
            Frame::Tools(value) => {
                if self.report.phase != "prepared"
                    || self.report.tools.is_some()
                    || self.stopping.is_some()
                    || self.expected_tools.as_deref() != Some(value.mode.as_str())
                    || value.nonce != self.nonce
                    || value.uid != self.uid
                    || !value.valid()
                {
                    return Err("PROTOCOL_ERROR");
                }
                self.expected_tools = None;
                self.report.tools = Some(value);
                self.deadline = Instant::now() + Duration::from_secs(60);
            }
            Frame::Finished(value) => {
                if value.schema != 1
                    || !value.valid()
                    || value.nonce != self.nonce
                    || value.uid != self.uid
                    || value.child != self.report.child
                    || self.report.finished.is_some()
                    || value.stdout.retained > 65536
                    || value.stderr.retained > 65536
                    || value.reason.len() > 64
                    || value.error.as_ref().is_some_and(|e| e.len() > 64)
                    || value.echo.as_ref().is_some_and(|e| {
                        e.copies.len() > 6 || e.copies.iter().any(|c| c.sha256.len() != 64)
                    })
                {
                    return Err("PROTOCOL_ERROR");
                }
                self.report.finished = Some(value);
                self.report.phase = "finishing";
                self.deadline = Instant::now() + Duration::from_secs(3);
            }
        }
        Ok(())
    }
    pub async fn finish(&mut self) -> Result<Report, &'static str> {
        while self.report.phase != "finished" {
            self.next().await?;
        }
        Ok(self.report.clone())
    }
    async fn close(&mut self) {
        if let Some(channel) = self.channel.take() {
            let _ = timeout(Duration::from_secs(1), channel.close()).await;
        }
    }
}
impl Drop for Launcher {
    fn drop(&mut self) {
        if let Some(channel) = self.channel.take() {
            tokio::spawn(async move {
                let _ = timeout(Duration::from_secs(1), channel.close()).await;
            });
        }
    }
}
fn script_hash() -> String {
    Sha256::digest(SCRIPT)
        .iter()
        .map(|b| format!("{b:02x}"))
        .collect()
}

#[derive(Clone, Debug, Default, Serialize)]
pub struct Audit {
    pub verified: bool,
    pub active: bool,
    pub orphaned: bool,
    pub child_alive: bool,
    pub receipt: Option<Finished>,
    pub recovery_basis: Option<RecoveryBasis>,
}
#[derive(Clone, Copy, Debug, Serialize, Deserialize)]
pub enum RecoveryBasis {
    OwnerRetired,
    BeforeLaunch,
    HostRebooted,
}

#[derive(Deserialize)]
#[serde(deny_unknown_fields)]
struct Reconciliation {
    schema: u32,
    nonce: String,
    uid: u32,
    child: Option<Identity>,
    basis: RecoveryBasis,
}
#[derive(Deserialize)]
#[serde(deny_unknown_fields)]
struct AuditWire {
    schema: u32,
    cleaned: bool,
    #[serde(default)]
    already_absent: bool,
    #[serde(default)]
    active: bool,
    #[serde(default)]
    orphaned: bool,
    #[serde(default)]
    child_alive: bool,
    #[serde(default)]
    pending: bool,
    #[serde(default)]
    receipt: Option<Frame>,
    #[serde(default)]
    recoverable: bool,
    reconciliation: Option<Reconciliation>,
}
/// 新しい検証済みSSH接続から旧nonceを照合する。保存PIDへsignalする操作はない。
pub async fn audit<H: client::Handler>(
    client: &client::Handle<H>,
    nonce: &str,
    uid: u32,
    child: Option<&Identity>,
) -> Result<Audit, &'static str> {
    let probe = command("cleanup", nonce)?;
    let run = async |command: String| -> Result<AuditWire, &'static str> {
        let value = timeout(Duration::from_secs(3), async {
            let channel = client
                .channel_open_session()
                .await
                .map_err(|_| "SSH_IO_FAILED")?;
            crate::exec::json(channel, command).await
        })
        .await
        .map_err(|_| "EXEC_TIMEOUT")??;
        serde_json::from_value(value).map_err(|_| "PROTOCOL_ERROR")
    };
    let mut wire = run(probe).await?;
    if wire.schema == 1
        && wire.recoverable
        && wire.pending
        && !wire.cleaned
        && !wire.active
        && wire.receipt.is_none()
        && wire.reconciliation.is_none()
    {
        let (pid, start) = match child {
            Some(id) if id.valid() => (id.pid, id.start.as_str()),
            Some(_) => return Err("PROTOCOL_ERROR"),
            None => (0, "0"),
        };
        wire = run(format!(
            "'{PYTHON}' '{SCRIPT_PATH}' 'reconcile' '{nonce}' {uid} {pid} {start}"
        ))
        .await?;
    }
    verify_audit(wire, nonce, uid, child)
}

fn verify_audit(
    wire: AuditWire,
    nonce: &str,
    uid: u32,
    child: Option<&Identity>,
) -> Result<Audit, &'static str> {
    if wire.schema != 1 {
        return Err("PROTOCOL_ERROR");
    }
    let receipt = match wire.receipt {
        Some(Frame::Finished(value)) => Some(value),
        None => None,
        _ => return Err("PROTOCOL_ERROR"),
    };
    if let Some(receipt) = &receipt
        && (!receipt.valid()
            || receipt.schema != 1
            || receipt.nonce != nonce
            || receipt.uid != uid
            || child.is_some_and(|child| receipt.child.as_ref() != Some(child)))
    {
        return Err("PROTOCOL_ERROR");
    }
    let recovery_basis = if let Some(proof) = wire.reconciliation {
        if receipt.is_some()
            || proof.schema != 1
            || proof.uid != uid
            || proof.nonce != nonce
            || proof.child.as_ref().is_some_and(|id| !id.valid())
            || child.is_some_and(|id| proof.child.as_ref() != Some(id))
            || matches!(proof.basis, RecoveryBasis::BeforeLaunch) && proof.child.is_some()
        {
            return Err("PROTOCOL_ERROR");
        }
        Some(proof.basis)
    } else {
        None
    };
    let verified = wire.cleaned
        && wire.already_absent
        && !wire.active
        && !wire.orphaned
        && !wire.child_alive
        && !wire.pending
        && !wire.recoverable
        && (recovery_basis.is_some()
            || receipt
                .as_ref()
                .is_some_and(|r| r.cleaned && !r.group_alive && r.pipes_closed));
    Ok(Audit {
        verified,
        active: wire.active,
        orphaned: wire.orphaned,
        child_alive: wire.child_alive,
        recovery_basis,
        receipt,
    })
}

#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn recovery_proof_must_match_the_persisted_identity_and_completed_cleanup() {
        let seed = rand::random::<u64>();
        let nonce = format!("{seed:016x}");
        let other_nonce = format!("{:016x}", seed ^ 1);
        let id = Identity {
            pid: 123,
            start: "45".to_string(),
            group: 123,
            state: "R".to_string(),
        };
        let wire = serde_json::json!({
            "schema":1, "cleaned":true, "already_absent":true,
            "reconciliation":{"schema":1, "nonce":nonce, "uid":42, "child":id, "basis":"HostRebooted"}
        });
        let check = |value| {
            verify_audit(
                serde_json::from_value(value).unwrap(),
                &nonce,
                42,
                Some(&id),
            )
        };
        let verified = check(wire.clone()).unwrap();
        assert!(verified.verified && verified.receipt.is_none());
        for (key, value) in [
            ("uid", serde_json::json!(43)),
            ("child", serde_json::Value::Null),
            ("basis", serde_json::json!("BeforeLaunch")),
            ("nonce", serde_json::json!(other_nonce)),
        ] {
            let mut invalid = wire.clone();
            invalid["reconciliation"][key] = value;
            assert!(check(invalid).is_err());
        }
        let mut pending = wire;
        pending["active"] = true.into();
        assert!(!check(pending).unwrap().verified);
    }

    #[test]
    fn commands_are_fixed_and_process_identity_is_bounded() {
        assert!(command("shell", &"a".repeat(16)).is_err());
        assert!(command("prepare", "../bad").is_err());
        assert!(
            command("cleanup", &"a".repeat(16))
                .unwrap()
                .ends_with("'cleanup' 'aaaaaaaaaaaaaaaa'")
        );
        let mut identity = Identity {
            pid: 42,
            group: 42,
            start: "123".into(),
            state: "S".into(),
        };
        assert!(identity.valid());
        identity.group = 43;
        assert!(!identity.valid());
    }

    #[test]
    fn spatial_fetch_command_quotes_the_fixed_source_without_breakage() {
        let command = spatial_fetch_command();
        let prefix = format!("exec {PYTHON} -I -B -c '");
        let quoted = command
            .strip_prefix(prefix.as_str())
            .and_then(|rest| rest.strip_suffix('\''))
            .expect("fetch command must be one single-quoted -c argument");
        // shellの '\'' を元の単一引用符へ戻すと、埋め込みsourceと一致する。
        // 一致しない場合は引用符の破れでargvが増えている。
        assert_eq!(quoted.replace("'\\''", "'"), SPATIAL_SOURCE);
        assert!(!command.ends_with(" ack"));
    }

    #[test]
    fn spatial_ack_command_accepts_only_bounded_lowercase_hex_ids() {
        let first = "0123456789abcdef".repeat(2);
        let second = "f".repeat(32);
        let command = spatial_ack_command(&[first.clone(), second.clone()]).unwrap();
        assert!(command.ends_with(format!("' ack {first} {second}").as_str()));
        assert!(spatial_ack_command(&vec![first.clone(); SPATIAL_ACK_MAX]).is_ok());

        for invalid in [
            Vec::new(),
            vec![first.clone(); SPATIAL_ACK_MAX + 1],
            vec!["0123456789ABCDEF".repeat(2)],
            vec!["abc".to_string()],
            vec!["g".repeat(32)],
            vec![format!("{first};id")],
            vec![format!("{first} {second}")],
            vec![String::new()],
        ] {
            assert_eq!(
                spatial_ack_command(&invalid),
                Err("INVALID_ARGUMENT"),
                "{invalid:?}"
            );
        }
    }

    fn quote(text: &str) -> String {
        format!("'{}'", text.replace('\'', "'\\''"))
    }
    async fn fixture(
        child: &str,
        lease_seconds: f64,
    ) -> (crate::forward::openssh::OpenSsh, Launcher) {
        use std::os::unix::fs::MetadataExt;
        let ssh = crate::forward::openssh::OpenSsh::new().await;
        let script = std::path::Path::new(env!("CARGO_MANIFEST_DIR"))
            .join("../../scripts/termux/eidolon-session.py")
            .canonicalize()
            .unwrap();
        let nonce = "bbbbbbbbbbbbbbbb";
        let code = format!(
            "import runpy,json,sys,pathlib;m=runpy.run_path({});m['supervise'](pathlib.Path({}),{},0,lambda v:print(json.dumps(v,separators=(',',':')),flush=True),lease_seconds={},grace_seconds=.15,factory=lambda mode,token:[sys.executable,'-c',{}])",
            serde_json::to_string(script.to_str().unwrap()).unwrap(),
            serde_json::to_string(ssh.dir.to_str().unwrap()).unwrap(),
            serde_json::to_string(nonce).unwrap(),
            lease_seconds,
            serde_json::to_string(child).unwrap()
        );
        let channel = ssh.client.channel_open_session().await.unwrap();
        channel
            .exec(true, format!("/usr/bin/python3 -c {}", quote(&code)))
            .await
            .unwrap();
        let uid = std::fs::metadata(&ssh.dir).unwrap().uid();
        let mut owner =
            Launcher::from_channel(channel, nonce, uid, CancellationToken::new()).unwrap();
        owner.expected_socket = ssh
            .dir
            .join(format!(".eidolon/s-{nonce}/p"))
            .to_str()
            .unwrap()
            .into();
        (ssh, owner)
    }
    async fn prepared(owner: &mut Launcher) {
        while owner.report.phase != "prepared" {
            owner.next().await.unwrap();
        }
    }
    #[tokio::test(flavor = "multi_thread", worker_threads = 2)]
    async fn legacy_helper_rejects_only_the_requested_transparent_client_locally() {
        let (ssh, mut owner) = fixture("raise RuntimeError('must not execute')", 10.).await;
        prepared(&mut owner).await;
        owner.report.foot_background_supported = false;
        owner.report.tools = Some(Tools {
            schema: 1,
            nonce: owner.nonce.clone(),
            uid: owner.uid,
            mode: "foot".into(),
            waypipe: WaypipeTools {
                version: "0.11.3".into(),
                features: vec![],
                unavailable: vec![],
            },
            fixture: None,
            foot: Some(FootTools {
                version: "1.28.0".into(),
            }),
        });
        let session = SessionId::new(1).unwrap();
        let target = crate::catalog::Target::Registered {
            revision: "a".repeat(64),
            id: "terminal".into(),
            waypipe_compression: None,
            foot_background: Some(crate::catalog::FootBackground::Default),
        };
        assert_eq!(
            owner
                .start_app_target("foot", session, Some(target.clone()))
                .await,
            Err("FOOT_PRESET_UNSUPPORTED")
        );
        assert!(owner.report.terminal_launches.is_empty());
        owner.report.phase = "running";
        owner.report.terminal_count = 1;
        owner.terminal_session = Some(session);
        let request = CommandSeq::new(2).unwrap();
        owner.launch_terminal(request, Some(target)).await.unwrap();
        let rejected = owner.report.terminal_launches.last().unwrap();
        assert_eq!(
            (rejected.request_id, rejected.accepted),
            (Some(request), Some(false))
        );
        assert_eq!(owner.report.terminal_count, 1);
        assert!(owner.report.terminal_pending.is_none());
        assert_eq!(
            owner.report.last_terminal.as_ref().unwrap().error,
            Some(crate::catalog::Error::FootPresetUnsupported)
        );
        owner.request_stop().await.unwrap();
        assert!(!owner.finish().await.unwrap().cleanup_pending);
        ssh.close().await;
    }
    #[tokio::test(flavor = "multi_thread", worker_threads = 2)]
    async fn real_ssh_catalog_save_uses_revision_and_preserves_other_registrations() {
        use crate::catalog::{Definition, Error, Operation};
        let (ssh, mut owner) = fixture("raise RuntimeError('must not execute')", 10.).await;
        prepared(&mut owner).await;
        let definition: Definition=serde_json::from_value(serde_json::json!({
            "id":"first","label":"非公開の表示名","mode":"terminal","executable":"/bin/echo","args":["private argument"]})).unwrap();
        let first = owner
            .catalog(
                CommandSeq::new(1).unwrap(),
                Operation::Save {
                    path: ".config/eidolon/launcher.toml".into(),
                    expected_revision: None,
                    definition: definition.clone(),
                },
            )
            .await
            .unwrap();
        assert!(first.error.is_none(), "{:?}", first.error);
        assert_eq!(first.total, 1);
        let mut second = definition.clone();
        second.id = "second".into();
        let added = owner
            .catalog(
                CommandSeq::new(2).unwrap(),
                Operation::Save {
                    path: ".config/eidolon/launcher.toml".into(),
                    expected_revision: Some(first.revision.clone()),
                    definition: second,
                },
            )
            .await
            .unwrap();
        assert!(added.error.is_none());
        assert_eq!(added.total, 2);
        let stale = owner
            .catalog(
                CommandSeq::new(3).unwrap(),
                Operation::Save {
                    path: ".config/eidolon/launcher.toml".into(),
                    expected_revision: Some(first.revision),
                    definition,
                },
            )
            .await
            .unwrap();
        assert_eq!(stale.error, Some(Error::CatalogChanged));
        assert_eq!(stale.revision, added.revision);
        let report = serde_json::to_string(&owner.report).unwrap();
        assert!(!report.contains("非公開") && !report.contains("private argument"));
        assert!(owner.report.child.is_none());
        owner.request_stop().await.unwrap();
        assert!(!owner.finish().await.unwrap().cleanup_pending);
        ssh.close().await;
    }
    #[tokio::test(flavor = "multi_thread", worker_threads = 2)]
    async fn catalog_uses_authenticated_channel_preserves_snapshot_and_never_starts_child() {
        use crate::catalog::{Error, Operation};
        use std::os::unix::fs::PermissionsExt;
        let (ssh, mut owner) = fixture("raise RuntimeError('must not execute')", 10.).await;
        prepared(&mut owner).await;
        let config = ssh.dir.join("launcher.toml");
        std::fs::write(&config, "schema = 1\n[[apps]]\nid = 'example'\nlabel = '日本語 app'\nmode = 'terminal'\nexecutable = '/bin/echo'\nargs = ['one two', '$(touch never)']\n").unwrap();
        std::fs::set_permissions(&config, std::fs::Permissions::from_mode(0o600)).unwrap();
        let reply = owner
            .catalog(
                CommandSeq::new(1).unwrap(),
                Operation::Reload {
                    path: "launcher.toml".into(),
                },
            )
            .await
            .unwrap();
        assert!(reply.error.is_none(), "catalog error: {:?}", reply.error);
        assert_eq!(reply.entries[0].label, "日本語 app");
        assert!(reply.entries[0].available);
        assert!(!reply.builtin);
        assert!(owner.report.child.is_none());
        assert!(!ssh.dir.join("never").exists());
        assert!(
            !serde_json::to_string(&owner.report)
                .unwrap()
                .contains("日本語 app")
        );
        std::fs::write(config, "broken = [").unwrap();
        let broken = owner
            .catalog(
                CommandSeq::new(2).unwrap(),
                Operation::Reload {
                    path: "launcher.toml".into(),
                },
            )
            .await
            .unwrap();
        assert_eq!(broken.error, Some(Error::CatalogInvalid));
        assert_eq!(broken.revision, reply.revision);
        assert_eq!(broken.entries[0].id, "example");
        let operation = Operation::Page {
            revision: reply.revision,
            offset: 0,
        };
        assert!(
            owner
                .catalog(CommandSeq::new(2).unwrap(), operation.clone())
                .await
                .is_err()
        );
        let page = owner
            .catalog(CommandSeq::new(3).unwrap(), operation)
            .await
            .unwrap();
        assert_eq!(page.entries[0].id, "example");
        // 古い応答を新しい照会へ流用しない。scope不一致も独立して検査。
        let mut value = serde_json::to_value(page).unwrap();
        value["type"] = "catalog_v1".into();
        assert!(owner.frame(&serde_json::to_vec(&value).unwrap()).is_err());
        owner.catalog_pending = Some(CommandSeq::new(3).unwrap());
        value["nonce"] = "cccccccccccccccc".into();
        assert!(owner.frame(&serde_json::to_vec(&value).unwrap()).is_err());
        owner.catalog_pending = None;
        owner.request_stop().await.unwrap();
        let finished = owner.finish().await.unwrap();
        assert!(!finished.cleanup_pending);
        assert!(finished.finished.unwrap().child.is_none());
        ssh.close().await;
    }
    #[tokio::test(flavor = "multi_thread", worker_threads = 2)]
    async fn workload_wire_is_separate_ordered_scoped_and_never_grants_child_ownership() {
        let (ssh, mut owner) = fixture("import time;time.sleep(30)", 5.).await;
        prepared(&mut owner).await;
        owner.terminal_session = Some(SessionId::new(17).unwrap());
        owner.allocate_terminal(None, None).unwrap();
        owner.report.phase = "starting";
        let mut value = serde_json::json!({"type":"workload_v1","schema":1,"nonce":owner.nonce,"uid":owner.uid,"session":"17",
            "epoch":"bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb","sequence":"1","sampled_monotonic_ms":1000,
            "boot":"00000000-0000-0000-0000-000000000001","capability":"available","interval_seconds":1.,"scan_seconds":0.01,
            "registrations":[{"terminal_id":"1","pid":123,"start":"10","tty":"/dev/pts/1"}],
            "workloads":[{"terminal_id":"1","workload_id":"shell:1:123:10","scope":"shell_tree","cpu_cores":1.,"rss_bytes":4096,
                          "processes":1,"coverage":"complete","reason":null}]});
        value["workloads"][0]["io"] = serde_json::json!({"state":"available","read_bytes_per_second":0.,
            "write_bytes_per_second":1048576.,"interval_seconds":1.,"sampled_monotonic_ms":1000,"reason":null});
        owner.frame(&serde_json::to_vec(&value).unwrap()).unwrap();
        assert_eq!(
            owner.report.workload.as_ref().unwrap().workloads[0]
                .io
                .as_ref()
                .unwrap()
                .write_bytes_per_second,
            Some(1048576.)
        );
        assert!(owner.report.child.is_none());
        assert_eq!(owner.report.terminal_count, 0);
        assert!(owner.frame(&serde_json::to_vec(&value).unwrap()).is_err());
        for (field, bad) in [
            ("nonce", serde_json::json!("aaaaaaaaaaaaaaaa")),
            ("session", serde_json::json!("18")),
            ("uid", serde_json::json!(owner.uid + 1)),
            ("epoch", serde_json::json!("c".repeat(32))),
        ] {
            let mut modified = value.clone();
            modified["sequence"] = serde_json::json!("2");
            modified[field] = bad;
            assert!(
                owner
                    .frame(&serde_json::to_vec(&modified).unwrap())
                    .is_err()
            );
        }
        let mut unregistered_io = value.clone();
        unregistered_io["sequence"] = serde_json::json!("2");
        unregistered_io["workloads"][0]["cpu_cores"] = serde_json::Value::Null;
        unregistered_io["workloads"][0]["coverage"] = serde_json::json!("partial");
        unregistered_io["workloads"][0]["reason"] = serde_json::json!("baseline");
        unregistered_io["registrations"] = serde_json::json!([]);
        assert!(
            owner
                .frame(&serde_json::to_vec(&unregistered_io).unwrap())
                .is_err()
        );
        let mut unknown = value.clone();
        unknown["sequence"] = serde_json::json!("2");
        unknown["cmdline"] = serde_json::json!("not permitted");
        assert!(owner.frame(&serde_json::to_vec(&unknown).unwrap()).is_err());
        let receipt = serde_json::json!({"type":"terminal_opened","schema":1,"nonce":owner.nonce,"uid":owner.uid,
            "request_id":null,"success":true,"ordinal":1,"terminal_id":"1"});
        assert!(owner.frame(&serde_json::to_vec(&receipt).unwrap()).is_err());
        let mut paused = value.clone();
        paused["sequence"] = serde_json::json!("2");
        paused["sampled_monotonic_ms"] = serde_json::json!(2000);
        paused["capability"] = serde_json::json!("unavailable");
        paused["interval_seconds"] = serde_json::Value::Null;
        paused["scan_seconds"] = serde_json::json!(0);
        paused["registrations"] = serde_json::json!([]);
        paused["workloads"] = serde_json::json!([]);
        owner.frame(&serde_json::to_vec(&paused).unwrap()).unwrap();
        let mut resumed = value.clone();
        resumed["sequence"] = serde_json::json!("3");
        resumed["sampled_monotonic_ms"] = serde_json::json!(3000);
        owner.frame(&serde_json::to_vec(&resumed).unwrap()).unwrap();
        assert!(owner.report.child.is_none());
        owner.request_stop().await.unwrap();
        assert!(!owner.finish().await.unwrap().cleanup_pending);
        drop(owner);
        ssh.close().await;
    }
    #[tokio::test(flavor = "multi_thread", worker_threads = 2)]
    async fn real_ssh_control_stop_waits_for_reap_eof_exit_and_cleanup_ack() {
        let (ssh, mut owner) = fixture("import time;time.sleep(30)", 5.0).await;
        prepared(&mut owner).await;
        owner.start_echo().await.unwrap();
        while owner.report.phase != "running" {
            owner.next().await.unwrap();
        }
        owner.cancel.cancel();
        let report = owner.finish().await.unwrap();
        assert!(!report.cleanup_pending);
        assert_eq!(report.finished.as_ref().unwrap().reason, "Stop");
        assert_eq!(report.finished.as_ref().unwrap().exit_signal, Some(15));
        assert!(report.finished.as_ref().unwrap().term_sent && report.eof);
        assert_eq!(report.exit_status, Some(0));
        assert!(!ssh.dir.join(".eidolon/s-bbbbbbbbbbbbbbbb").exists());
        drop(owner);
        ssh.close().await;
    }
    #[tokio::test(flavor = "multi_thread", worker_threads = 2)]
    async fn real_ssh_heartbeat_keeps_lease_and_drains_flood_without_publishing_text() {
        let (ssh,mut owner)=fixture("import time,os;time.sleep(.5);os.write(1,b'fixture-private-text');[os.write(1,b'x'*65536) for _ in range(40)];[os.write(2,b'y'*65536) for _ in range(40)]",0.2).await;
        owner.beat_every = Duration::from_millis(40);
        owner.heartbeat = Instant::now() + owner.beat_every;
        prepared(&mut owner).await;
        owner.start_echo().await.unwrap();
        while owner.report.phase != "running" {
            owner.next().await.unwrap();
        }
        // 実SSHと固定helperで、footの監視期限だけを120msへ短縮して検査する。
        owner.report.tools=Some(serde_json::from_value(serde_json::json!({"schema":1,"nonce":"bbbbbbbbbbbbbbbb","uid":owner.uid,"mode":"foot","waypipe":{"version":"0.11.3","features":["lz4","zstd"],"unavailable":["dmabuf","video","vaapi"]},"foot":{"version":"1.28.0"}})).unwrap());
        owner.deadline = Instant::now() + Duration::from_millis(120);
        let report = owner.finish().await.unwrap();
        assert!(report.error.is_none());
        assert!(!report.cleanup_pending);
        let remote = report.finished.as_ref().unwrap();
        assert_eq!(remote.reason, "Completed");
        assert_eq!(remote.exit_status, Some(0));
        assert!(remote.stdout.truncated && remote.stderr.truncated);
        assert_eq!(remote.stderr.bytes, 40 * 65536);
        assert_eq!(remote.stdout.retained, 65536);
        assert!(
            !serde_json::to_string(&report)
                .unwrap()
                .contains("fixture-private-text")
        );
        drop(owner);
        ssh.close().await;
    }
    #[tokio::test(flavor = "multi_thread", worker_threads = 2)]
    async fn real_ssh_missing_heartbeat_expires_lease_and_owned_child() {
        let (ssh, mut owner) = fixture("import time;time.sleep(30)", 0.2).await;
        prepared(&mut owner).await;
        owner.start_echo().await.unwrap();
        let report = owner.finish().await.unwrap();
        assert!(!report.cleanup_pending);
        assert_eq!(report.finished.as_ref().unwrap().reason, "LeaseExpired");
        assert_eq!(report.finished.as_ref().unwrap().exit_signal, Some(15));
        drop(owner);
        ssh.close().await;
    }
    #[tokio::test(flavor = "multi_thread", worker_threads = 2)]
    async fn real_ssh_disconnect_has_no_local_ack_but_remote_owner_persists_reaped_receipt() {
        let (mut ssh, mut owner) = fixture("import time;time.sleep(30)", 60.0).await;
        prepared(&mut owner).await;
        owner.start_echo().await.unwrap();
        while owner.report.phase != "running" {
            owner.next().await.unwrap();
        }
        let child = owner.report.child.clone().unwrap();
        ssh.client
            .disconnect(russh::Disconnect::ByApplication, "fixed loss fixture", "en")
            .await
            .unwrap();
        assert!(owner.finish().await.is_err());
        assert!(owner.report.cleanup_pending);
        let _ = timeout(Duration::from_secs(2), &mut ssh.client).await;
        let path = ssh.dir.join(".eidolon/r-bbbbbbbbbbbbbbbb.json");
        timeout(Duration::from_secs(5), async {
            while !path.exists() {
                tokio::time::sleep(Duration::from_millis(10)).await;
            }
        })
        .await
        .unwrap();
        let receipt: serde_json::Value =
            serde_json::from_slice(&std::fs::read(path).unwrap()).unwrap();
        assert_eq!(receipt["cleaned"], true);
        assert_eq!(receipt["pipes_closed"], true);
        assert_eq!(receipt["group_alive"], false);
        assert_eq!(receipt["child"]["pid"], child.pid);
        assert_eq!(receipt["child"]["start"], child.start);
        assert!(!std::path::Path::new(&format!("/proc/{}", child.pid)).exists());
        drop(owner);
        drop(ssh);
    }
    #[test]
    fn gui_receipt_has_fixed_cookie_owned_cleanup_and_no_free_body() {
        let row = serde_json::json!({"schema":1,"nonce":"0123456789abcdef","uid":10158,"session":"17","request_id":"10","terminal_id":"2",
            "app_id":"io.github.tinmachine.eidolon.gui.g-0123456789abcdef-2","worker":{"pid":123,"start":"456","group":123},
            "child":{"pid":124,"start":"457","group":124},"child_returncode":7,"worker_returncode":0,"reason":"natural", "cleanup_complete":true,"pipes_closed":true,
            "assets_runtime_unchanged":true,"term_signals":0,"kill_signals":0,"reaped":1,"open_pidfds":0});
        let receipt: GuiExited = serde_json::from_value(row.clone()).unwrap();
        assert!(receipt.valid());
        assert_eq!(receipt.child_returncode, Some(7));
        for (key, value) in [
            (
                "app_id",
                serde_json::json!("io.github.tinmachine.eidolon.foot.t-0123456789abcdef-2"),
            ),
            ("cleanup_complete", serde_json::json!(false)),
            ("open_pidfds", serde_json::json!(1)),
            ("worker_returncode", serde_json::json!(-15)),
        ] {
            let mut bad = row.clone();
            bad[key] = value;
            assert!(!serde_json::from_value::<GuiExited>(bad).unwrap().valid());
        }
        let mut bad = row.clone();
        bad["body"] = serde_json::json!("private");
        assert!(serde_json::from_value::<GuiExited>(bad).is_err());
        let mut first = row;
        first["request_id"] = serde_json::Value::Null;
        assert!(serde_json::from_value::<GuiExited>(first).unwrap().valid());
        let legacy:TerminalOpened=serde_json::from_value(serde_json::json!({"schema":1,"nonce":"0123456789abcdef","uid":10158,"request_id":null,"success":true,"ordinal":1})).unwrap();
        assert_eq!(legacy.mode, crate::catalog::Mode::Terminal);
        let frame:Frame=serde_json::from_value(serde_json::json!({"type":"gui_state_v1","schema":1,"nonce":"0123456789abcdef","uid":10158,"session":"17",
            "summary":{"schema":1,"active":1,"started":1,"retired":0,"cleanup_pending":false}})).unwrap();
        assert!(matches!(frame,Frame::GuiStateV1(value) if value.summary.valid()));
    }
}
