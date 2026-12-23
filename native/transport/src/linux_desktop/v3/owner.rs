//! V3 SSH owner, deliberately separate from the frozen v2 bootstrap.
use super::{
    Action, Binding, Event, ExpectedEvidence, FrameDecoder, Phase, Protocol, Selection, sources,
};
use eidolon_model::linux_desktop_v3::{Bootstrap, FailureReason, StopReason};
use russh::{Channel, ChannelMsg, client};
use serde::Serialize;
use tokio::time::{Duration, Instant, sleep_until, timeout};
use tokio_util::sync::CancellationToken;

const PREPARE_TIMEOUT: Duration = Duration::from_secs(10);
const INSPECT_TIMEOUT: Duration = Duration::from_secs(10);
const START_TIMEOUT: Duration = Duration::from_secs(12);
const HEARTBEAT_TIMEOUT: Duration = Duration::from_secs(5);
const STOP_TIMEOUT: Duration = Duration::from_secs(8);
const CLOSE_TIMEOUT: Duration = Duration::from_secs(3);
const HEARTBEAT_INTERVAL: Duration = Duration::from_secs(5);
const MAX_STDERR: u64 = 65536;
const STOP_BUDGET: Duration = Duration::from_secs(33);
const BOOTSTRAP: &str = include_str!("bootstrap.py");

/// Construct a reviewable fixed command from B1's typed 14/15 vector. This pure
/// function grants no execution authority: open/recover require source closure.
pub fn command(binding: &Binding, bootstrap: &Bootstrap) -> Result<String, &'static str> {
    command_in_slot(binding, bootstrap, 1)
}

fn command_in_slot(
    binding: &Binding,
    bootstrap: &Bootstrap,
    workspace: u8,
) -> Result<String, &'static str> {
    let hashes = sources::current_hashes();
    sources::validate_hashes(&hashes)?;
    command_for_sources(
        binding,
        bootstrap,
        &hashes,
        Some(sources::inventory_bytes()),
        workspace,
        None,
    )
}

pub(super) fn recovery_command(
    binding: &Binding,
    bootstrap: &Bootstrap,
    hashes: &sources::SourceHashes,
    workspace: u8,
) -> Result<String, &'static str> {
    if bootstrap.vector().first().map(String::as_str) != Some("recover") {
        return Err("DESKTOP_BINDING_INVALID");
    }
    sources::validate_recovery_hashes(hashes)?;
    command_for_sources(binding, bootstrap, hashes, None, workspace, None)
}

pub(super) fn receipt_command(
    binding: &Binding,
    hashes: &sources::SourceHashes,
    origin: &str,
    workspace: u8,
    action: &str,
) -> Result<String, &'static str> {
    sources::validate_recovery_hashes(hashes)?;
    if action != "read" && !super::super::hex(action, 64) {
        return Err("DESKTOP_V3_RECOVERY_INVALID");
    }
    let bootstrap = Bootstrap::recover(binding.context().clone(), binding.pins().clone(), origin)
        .map_err(|error| error.0)?;
    command_for_sources(binding, &bootstrap, hashes, None, workspace, Some(action))
}

fn command_for_sources(
    binding: &Binding,
    bootstrap: &Bootstrap,
    hashes: &sources::SourceHashes,
    inventory: Option<&[u8]>,
    workspace: u8,
    receipt_ack: Option<&str>,
) -> Result<String, &'static str> {
    bootstrap
        .matches(binding.context(), binding.pins())
        .map_err(|e| e.0)?;
    let args = serde_json::to_string(&bootstrap.vector()).map_err(|_| "DESKTOP_BINDING_INVALID")?;
    Bootstrap::parse(args.as_bytes())
        .map_err(|e| e.0)?
        .matches(binding.context(), binding.pins())
        .map_err(|e| e.0)?;
    let inventory = inventory
        .map(std::str::from_utf8)
        .transpose()
        .map_err(|_| "DESKTOP_V3_SOURCE_INVALID")?;
    let inventory = inventory
        .map(serde_json::to_string)
        .transpose()
        .map_err(|_| "DESKTOP_V3_SOURCE_INVALID")?
        .unwrap_or_else(|| "None".into());
    let literal = |value: &str| serde_json::to_string(value).map_err(|_| "DESKTOP_BINDING_INVALID");
    let pins =
        serde_json::to_string(&binding.pins().record()).map_err(|_| "DESKTOP_BINDING_INVALID")?;
    let hashes = serde_json::to_string(hashes).map_err(|_| "DESKTOP_BINDING_INVALID")?;
    let source = format!(
        "import json\nexpected_uid={}\npins=json.loads({})\nsource_hashes=json.loads({})\ninventory_raw={}\nbuild_id={}\nargv=json.loads({})\nworkspace_slot={}\nreceipt_ack={}\n{}",
        binding.uid(),
        literal(&pins)?,
        literal(&hashes)?,
        inventory,
        literal(&binding.pins().build_id())?,
        literal(&args)?,
        workspace,
        receipt_ack
            .map(literal)
            .transpose()?
            .unwrap_or_else(|| "None".into()),
        BOOTSTRAP
    );
    Ok(format!(
        "/usr/bin/python3 -I -S -c '{}'",
        source.replace('\'', "'\\''")
    ))
}

/// Payloads, paths, boot IDs and the saved Profile binding remain private. Each
/// resource proof is independent; a terminal JSON event is not channel closure.
#[derive(Clone, Debug, Serialize)]
pub struct RemoteReport {
    pub phase: &'static str,
    pub started: bool,
    pub stdout_bytes: u64,
    pub stderr_bytes: u64,
    pub process_complete: bool,
    pub pipes_eof: bool,
    pub remote_cleaned: bool,
    pub receipt_written: bool,
    pub terminal_event: bool,
    /// Present only for a validated Stopped event, never synthesized from a
    /// channel close, Pending failure, timeout or diagnostic reason string.
    pub stop_reason: Option<StopReason>,
    pub eof: bool,
    pub exit_status: Option<u32>,
    pub exit_signal: bool,
    pub channel_closed: bool,
    pub protocol_valid: bool,
    pub reason: Option<&'static str>,
}
impl Default for RemoteReport {
    fn default() -> Self {
        Self {
            phase: "awaiting_prepared",
            started: false,
            stdout_bytes: 0,
            stderr_bytes: 0,
            process_complete: false,
            pipes_eof: false,
            remote_cleaned: false,
            receipt_written: false,
            terminal_event: false,
            stop_reason: None,
            eof: false,
            exit_status: None,
            exit_signal: false,
            channel_closed: false,
            protocol_valid: true,
            reason: None,
        }
    }
}

/// A mailbox is sampled only while awaiting channel input. Pending SSH writes
/// are never abandoned by an outer select! simply to receive a Launch.
pub enum OwnerTurn<T> {
    Events(Vec<Event>),
    Launch(T),
    MailboxClosed,
    Closed,
}

pub struct Owner {
    channel: Option<Channel<client::Msg>>,
    protocol: Protocol,
    cancel: CancellationToken,
    deadline: Option<Instant>,
    heartbeat: Instant,
    stopping: bool,
    stop_deadline: Option<Instant>,
    frames: FrameDecoder,
    boot_id: Option<String>,
    remote_socket: Option<String>,
    editor_available: bool,
    report: RemoteReport,
    #[cfg(feature = "host-acceptance")]
    host_capture: Option<std::sync::Arc<super::runtime::RunCapture>>,
}
impl Owner {
    pub async fn open<H: client::Handler>(
        client: &client::Handle<H>,
        binding: &Binding,
        evidence: &ExpectedEvidence,
        cancel: CancellationToken,
        workspace: u8,
        before_grant: impl FnOnce() -> Result<(), &'static str>,
    ) -> Result<Self, &'static str> {
        sources::require_complete()?;
        sources::validate_hashes(&evidence.source_hashes())?;
        let protocol = Protocol::new(binding.clone(), evidence.clone())?;
        let text = command_in_slot(
            binding,
            &Bootstrap::serve(binding.context().clone(), binding.pins().clone()),
            workspace,
        )?;
        let mut channel = tokio::select! {biased;
            _=cancel.cancelled()=>return Err("CANCELLED"),
            channel=timeout(Duration::from_secs(5),client.channel_open_session())=>channel,
        }
        .map_err(|_| "DESKTOP_EXEC_TIMEOUT")?
        .map_err(|_| "SSH_IO_FAILED")?;
        if cancel.is_cancelled() {
            let _ = timeout(Duration::from_secs(1), channel.close()).await;
            return Err("CANCELLED");
        }
        let scope = binding.scope();
        let ready = format!("ready {scope}\n");
        let full = format!("full {scope}\n");
        // The pinned helper holds its state lock and cannot allocate a session
        // until this channel sends the grant after the durable local reservation.
        let admit = async {
            channel
                .exec(true, text)
                .await
                .map_err(|_| "SSH_IO_FAILED")?;
            let mut reply = Vec::new();
            loop {
                match channel.wait().await {
                    Some(ChannelMsg::Success | ChannelMsg::WindowAdjusted { .. }) => continue,
                    Some(ChannelMsg::Data { data }) if reply.len() + data.len() <= ready.len() => {
                        reply.extend(data)
                    }
                    _ => return Err("DESKTOP_HELPER_LOST"),
                }
                if reply == full.as_bytes() {
                    return Err("STATE_LIMIT");
                }
                if reply == ready.as_bytes() {
                    break;
                }
                if !full.as_bytes().starts_with(&reply) && !ready.as_bytes().starts_with(&reply) {
                    return Err("DESKTOP_V3_PROTOCOL_INVALID");
                }
            }
            before_grant()?;
            channel
                .data(format!("reserve {scope}\n").as_bytes())
                .await
                .map_err(|_| "SSH_IO_FAILED")
        };
        let admission = tokio::select! { biased;
            _ = cancel.cancelled() => Err("CANCELLED"),
            result = timeout(PREPARE_TIMEOUT, admit) => result.unwrap_or(Err("DESKTOP_HELPER_TIMEOUT")),
        };
        if let Err(error) = admission {
            let _ = timeout(Duration::from_secs(1), channel.close()).await;
            return Err(error);
        }
        Ok(Self::from_channel(channel, protocol, cancel))
    }

    fn from_channel(
        channel: Channel<client::Msg>,
        protocol: Protocol,
        cancel: CancellationToken,
    ) -> Self {
        Self {
            channel: Some(channel),
            protocol,
            cancel,
            deadline: Some(Instant::now() + PREPARE_TIMEOUT),
            heartbeat: Instant::now() + HEARTBEAT_INTERVAL,
            stopping: false,
            stop_deadline: None,
            frames: FrameDecoder::default(),
            boot_id: None,
            remote_socket: None,
            editor_available: true,
            report: RemoteReport::default(),
            #[cfg(feature = "host-acceptance")]
            host_capture: None,
        }
    }
    pub fn phase(&self) -> Phase {
        self.protocol.phase()
    }
    pub(super) fn editor_available(&self) -> bool {
        self.editor_available
    }

    pub fn selection(&self, app_id: &str) -> Result<Selection, &'static str> {
        if self.stopping {
            return Err("CANCELLED");
        }
        self.protocol.selection(app_id)
    }
    pub fn boot_id(&self) -> Option<&str> {
        self.boot_id.as_deref()
    }
    pub fn remote_socket(&self) -> Option<&str> {
        self.remote_socket.as_deref()
    }
    pub fn report(&self) -> RemoteReport {
        self.report.clone()
    }
    #[cfg(feature = "host-acceptance")]
    pub(crate) fn observe_with(&mut self, capture: std::sync::Arc<super::runtime::RunCapture>) {
        self.host_capture = Some(capture);
    }
    pub fn closed(&self) -> bool {
        self.report.channel_closed
    }
    pub fn terminal_remote_clean(&self) -> bool {
        self.phase() == Phase::Stopped
            && self.report.terminal_event
            && self.report.protocol_valid
            && self.report.process_complete
            && self.report.pipes_eof
            && self.report.remote_cleaned
            && self.report.receipt_written
    }
    pub(crate) fn requested_inspect_stop_complete(&self) -> bool {
        self.cancel.is_cancelled()
            && !self.report.started
            && self.report.stop_reason == Some(StopReason::Stop)
            && self.terminal_remote_clean()
    }
    pub fn channel_complete(&self) -> bool {
        self.report.channel_closed
            && self.report.eof
            && self.report.exit_status == Some(0)
            && !self.report.exit_signal
            && self.frames.finish().is_ok()
            && self.report.protocol_valid
    }
    fn fail(&mut self, error: &'static str) -> &'static str {
        self.protocol.fail();
        self.report.phase = "failed";
        self.report.protocol_valid = false;
        self.deadline = None;
        error
    }
    pub async fn control(
        &mut self,
        action: Action,
        selection: Option<&Selection>,
    ) -> Result<(), &'static str> {
        if self.channel.is_none() || self.closed() {
            return Err("STALE");
        }
        let bytes = self.protocol.command(action, selection)?;
        #[cfg(feature = "host-acceptance")]
        if let Some(capture) = &self.host_capture {
            // A send attempt is counted even if the bounded SSH enqueue fails.
            capture.observe(
                "control_send_attempt",
                serde_json::json!({"action":action.as_str()}),
            );
        }
        // The ACK deadline includes enqueue time, not just time after send.
        // C2 Start can perform a five-second settings probe and a three-second
        // private-bus wait before acknowledging the command.
        let sent_at = Instant::now();
        let operation_timeout = match action {
            Action::Inspect => INSPECT_TIMEOUT,
            Action::Start => START_TIMEOUT,
            Action::Heartbeat => HEARTBEAT_TIMEOUT,
            Action::Stop => STOP_TIMEOUT,
        };
        self.deadline = Some(sent_at + operation_timeout);
        // The C2 lease renews when the command arrives, not when its ACK is
        // observed. A late Start ACK must not postpone the next heartbeat.
        self.heartbeat = sent_at + HEARTBEAT_INTERVAL;
        let result = timeout(
            Duration::from_secs(2),
            self.channel.as_ref().ok_or("STALE")?.data_bytes(bytes),
        )
        .await;
        match result {
            Ok(Ok(())) => Ok(()),
            Ok(Err(_)) => Err(self.fail("SSH_IO_FAILED")),
            Err(_) => Err(self.fail("SSH_IO_TIMEOUT")),
        }
    }
    pub async fn inspect(&mut self) -> Result<(), &'static str> {
        if self.stopping || self.cancel.is_cancelled() {
            self.mark_stopping("cancellation_token");
            return Err("CANCELLED");
        }
        self.control(Action::Inspect, None).await
    }
    pub async fn start(&mut self, selection: &Selection) -> Result<(), &'static str> {
        if self.stopping || self.cancel.is_cancelled() {
            self.mark_stopping("cancellation_token");
            return Err("CANCELLED");
        }
        self.control(Action::Start, Some(selection)).await
    }
    /// Stop is queued behind the single outstanding request, with its original
    /// ACK deadline intact. A terminal event can retire that request instead.
    pub fn begin_stop(&mut self, observed_at: Instant) {
        self.begin_stop_from(observed_at, "stop_call");
    }
    fn begin_stop_from(&mut self, observed_at: Instant, trigger: &'static str) {
        self.mark_stopping(trigger);
        self.stop_deadline.get_or_insert(observed_at + STOP_BUDGET);
    }
    fn mark_stopping(&mut self, _trigger: &'static str) {
        // Inspect and Start can observe cancellation before cleanup schedules Stop.
        #[cfg(feature = "host-acceptance")]
        let first_stop = !self.stopping;
        self.stopping = true;
        #[cfg(feature = "host-acceptance")]
        if first_stop && let Some(capture) = &self.host_capture {
            capture.observe(
                "owner_stop_requested",
                serde_json::json!({
                    "trigger": _trigger,
                    "in_flight": self.protocol.in_flight().map(Action::as_str),
                }),
            );
        }
    }
    pub fn command_idle(&self) -> bool {
        !self.closed() && !self.report.terminal_event && self.protocol.in_flight().is_none()
    }
    /// C2's lease is 15 seconds from command receive, while heartbeat is
    /// scheduled five seconds from the send start. Conservatively bound long
    /// local/forward operations to the remaining interval.
    pub fn lease_margin(&self, needed: Duration) -> bool {
        Instant::now() + needed <= self.heartbeat + Duration::from_secs(10)
    }
    pub fn can_launch(&self) -> bool {
        !self.stopping
            && !self.cancel.is_cancelled()
            && self.command_idle()
            && self.phase() == Phase::Catalog
    }
    /// Renew the C2 lease on both sides of a potentially slow forward setup.
    /// A terminal event in the same frame as the ACK invalidates the barrier.
    pub async fn renew_catalog(&mut self) -> Result<(), &'static str> {
        while !self.command_idle() {
            if self.stopping || self.cancel.is_cancelled() || self.report.terminal_event {
                return Err("CANCELLED");
            }
            self.next().await?;
        }
        if !self.can_launch() {
            return Err("STALE");
        }
        self.control(Action::Heartbeat, None).await?;
        while !self.command_idle() {
            self.next().await?;
            if self.stopping || self.cancel.is_cancelled() || self.report.terminal_event {
                return Err("CANCELLED");
            }
        }
        if !self.can_launch() {
            return Err("STALE");
        }
        Ok(())
    }
    pub async fn stop(&mut self) -> Result<(), &'static str> {
        self.begin_stop(Instant::now());
        if self.protocol.in_flight().is_none()
            && matches!(
                self.phase(),
                Phase::Prepared | Phase::Catalog | Phase::Started
            )
        {
            self.control(Action::Stop, None).await?;
        }
        Ok(())
    }
    fn event(&mut self, event: Event) {
        self.report.phase = match self.phase() {
            Phase::AwaitingPrepared => "awaiting_prepared",
            Phase::Prepared => "prepared",
            Phase::Catalog => "catalog",
            Phase::Started => "started",
            Phase::Stopped => "stopped",
            Phase::Pending => "pending",
            Phase::Failed => "failed",
        };
        match event {
            Event::Prepared {
                boot_id,
                remote_socket,
                ..
            } => {
                self.boot_id = Some(boot_id);
                self.remote_socket = Some(remote_socket);
            }
            Event::Catalog(payload) => {
                self.editor_available = payload.get("editor_available").is_none()
            }
            Event::Started { .. } => self.report.started = true,
            Event::Stopped {
                reason,
                process_complete,
                pipes_eof,
                remote_cleaned,
                receipt_written,
            } => {
                self.report.terminal_event = true;
                self.report.stop_reason = Some(reason);
                self.report.process_complete = process_complete;
                self.report.pipes_eof = pipes_eof;
                self.report.remote_cleaned = remote_cleaned;
                self.report.receipt_written = receipt_written;
                self.report.reason = Some(match reason {
                    StopReason::Stop => "stop",
                    StopReason::LeaseExpired => "lease_expired",
                    StopReason::InputEof => "input_eof",
                    StopReason::ProcessExited => "process_exited",
                });
            }
            Event::Pending {
                reason,
                public_reason: _,
                process_complete,
                pipes_eof,
            } => {
                self.report.terminal_event = true;
                self.report.process_complete = process_complete;
                self.report.pipes_eof = pipes_eof;
                self.report.reason = Some(match reason {
                    FailureReason::ProcessOwnership => "process_ownership",
                    FailureReason::PipeEof => "pipe_eof",
                    FailureReason::DirectoryCleanup => "directory_cleanup",
                    FailureReason::ReceiptWrite => "receipt_write",
                    FailureReason::Protocol => "protocol",
                    FailureReason::ToolInspection => "tool_inspection",
                    FailureReason::Start => "start",
                });
            }
            _ => (),
        }
        // No total-runtime timer. The normal session stays alive as long as its
        // renewable lease and each individual request/ACK remain healthy.
        if self.report.terminal_event {
            self.deadline = Some(Instant::now() + CLOSE_TIMEOUT);
        } else {
            // An ACK retires the in-flight request. Preserve the heartbeat
            // deadline established when the request was sent.
            self.deadline = None;
        }
    }
    fn data(&mut self, bytes: &[u8]) -> Result<Vec<Event>, &'static str> {
        if self.report.eof {
            return Err(self.fail("DESKTOP_V3_PROTOCOL_INVALID"));
        }
        self.report.stdout_bytes = self.report.stdout_bytes.saturating_add(bytes.len() as u64);
        let frames = self.frames.feed(bytes).map_err(|error| self.fail(error))?;
        let mut events = Vec::new();
        for line in frames {
            let event = self
                .protocol
                .accept(&line)
                .map_err(|error| self.fail(error))?;
            #[cfg(feature = "host-acceptance")]
            if let Some(capture) = &self.host_capture {
                // Preserve the actual validated wire bytes, not a generated catalog.
                // B1's strict parser has already bounded and checked this record.
                capture.observe(
                    "protocol_event",
                    serde_json::json!({
                        "record":serde_json::from_slice::<serde_json::Value>(&line)
                            .expect("strict protocol accepted JSON")
                    }),
                );
            }
            self.event(event.clone());
            events.push(event);
        }
        Ok(events)
    }
    /// Never race an entire next() call against recv(): control() mutates the
    /// protocol before waiting for a bounded SSH send. Only channel.wait() and
    /// the cancel-safe mailbox receive compete in select!.
    pub async fn next(&mut self) -> Result<Vec<Event>, &'static str> {
        match self.next_input::<()>(None).await? {
            OwnerTurn::Events(events) => Ok(events),
            OwnerTurn::Closed => Ok(Vec::new()),
            OwnerTurn::Launch(()) | OwnerTurn::MailboxClosed => unreachable!("no mailbox"),
        }
    }

    pub async fn next_launch<T>(
        &mut self,
        launches: &mut tokio::sync::mpsc::Receiver<T>,
    ) -> Result<OwnerTurn<T>, &'static str> {
        self.next_input(Some(launches)).await
    }

    async fn next_input<T>(
        &mut self,
        mut launches: Option<&mut tokio::sync::mpsc::Receiver<T>>,
    ) -> Result<OwnerTurn<T>, &'static str> {
        enum Input<T> {
            Cancel,
            Deadline,
            Heartbeat,
            Launch(Option<T>),
            Channel(Option<ChannelMsg>),
        }
        if self.closed() || self.phase() == Phase::Failed {
            return Err("STALE");
        }
        loop {
            if self.cancel.is_cancelled() && !self.stopping {
                self.begin_stop_from(Instant::now(), "cancellation_token");
            }
            let now = Instant::now();
            if self.stop_deadline.is_some_and(|deadline| now >= deadline) {
                return Err(self.fail("DESKTOP_HELPER_TIMEOUT"));
            }
            if self.deadline.is_some_and(|deadline| now >= deadline) {
                return Err(self.fail("DESKTOP_HELPER_TIMEOUT"));
            }
            if self.stopping && self.protocol.in_flight().is_none() {
                self.stop().await?;
                // stop() is a bounded send. Processing resumes only after it
                // resolves; a pending ACK keeps the original deadline intact.
            }
            let heartbeat_eligible = !self.stopping
                && !self.report.eof
                && !self.report.terminal_event
                && self.protocol.in_flight().is_none()
                && matches!(
                    self.phase(),
                    Phase::Prepared | Phase::Catalog | Phase::Started
                );
            if heartbeat_eligible && Instant::now() >= self.heartbeat {
                self.control(Action::Heartbeat, None).await?;
                continue;
            }
            let launch_enabled = self.can_launch() && launches.is_some();
            if launch_enabled && let Some(receiver) = launches.as_mut() {
                match receiver.try_recv() {
                    Ok(launch) => return Ok(OwnerTurn::Launch(launch)),
                    Err(tokio::sync::mpsc::error::TryRecvError::Disconnected) => {
                        self.begin_stop_from(Instant::now(), "launch_mailbox_closed");
                        return Ok(OwnerTurn::MailboxClosed);
                    }
                    Err(tokio::sync::mpsc::error::TryRecvError::Empty) => {}
                }
            }
            let request_deadline = self.deadline;
            let stop_deadline = self.stop_deadline;
            let next_input = {
                let channel = self.channel.as_mut().ok_or("STALE")?;
                tokio::select! { biased;
                    _ = self.cancel.cancelled(), if !self.stopping => Input::Cancel,
                    _ = sleep_until(request_deadline.unwrap_or(now + STOP_BUDGET)), if request_deadline.is_some() => Input::Deadline,
                    _ = sleep_until(stop_deadline.unwrap_or(now + STOP_BUDGET)), if stop_deadline.is_some() => Input::Deadline,
                    _ = sleep_until(self.heartbeat), if heartbeat_eligible => Input::Heartbeat,
                    message = channel.wait() => Input::Channel(message),
                    launch = async { launches.as_mut().expect("mailbox gated").recv().await }, if launch_enabled => Input::Launch(launch),
                }
            };
            match next_input {
                Input::Cancel => {
                    self.begin_stop_from(Instant::now(), "cancellation_token");
                }
                Input::Deadline => return Err(self.fail("DESKTOP_HELPER_TIMEOUT")),
                Input::Heartbeat => {}
                Input::Launch(Some(launch)) => {
                    if !self.can_launch() {
                        return Err("STALE");
                    }
                    return Ok(OwnerTurn::Launch(launch));
                }
                Input::Launch(None) => {
                    self.begin_stop_from(Instant::now(), "launch_mailbox_closed");
                    return Ok(OwnerTurn::MailboxClosed);
                }
                Input::Channel(Some(ChannelMsg::Data { data })) => {
                    return self.data(&data).map(OwnerTurn::Events);
                }
                Input::Channel(Some(ChannelMsg::ExtendedData { data, ext: 1 })) => {
                    if self.report.eof {
                        return Err(self.fail("DESKTOP_V3_PROTOCOL_INVALID"));
                    }
                    self.report.stderr_bytes =
                        self.report.stderr_bytes.saturating_add(data.len() as u64);
                    if self.report.stderr_bytes > MAX_STDERR {
                        return Err(self.fail("DESKTOP_OUTPUT_LIMIT"));
                    }
                }
                Input::Channel(Some(ChannelMsg::Eof)) => {
                    if self.report.eof || self.frames.finish().is_err() {
                        return Err(self.fail("DESKTOP_V3_PROTOCOL_INVALID"));
                    }
                    self.report.eof = true;
                    self.deadline = Some(Instant::now() + CLOSE_TIMEOUT);
                }
                Input::Channel(Some(ChannelMsg::ExitStatus { exit_status })) => {
                    if self.report.exit_status.replace(exit_status).is_some() {
                        return Err(self.fail("DESKTOP_V3_PROTOCOL_INVALID"));
                    }
                    self.deadline = Some(Instant::now() + CLOSE_TIMEOUT);
                }
                Input::Channel(Some(ChannelMsg::ExitSignal { .. })) => {
                    self.report.exit_signal = true;
                    self.deadline = Some(Instant::now() + CLOSE_TIMEOUT);
                }
                Input::Channel(None | Some(ChannelMsg::Close)) => {
                    self.report.channel_closed = true;
                    if !self.channel_complete() || !self.report.terminal_event {
                        return Err(self.fail("DESKTOP_HELPER_LOST"));
                    }
                    return Ok(OwnerTurn::Closed);
                }
                Input::Channel(Some(ChannelMsg::Failure | ChannelMsg::ExtendedData { .. })) => {
                    return Err(self.fail("DESKTOP_V3_PROTOCOL_INVALID"));
                }
                Input::Channel(Some(_)) => {}
            }
        }
    }
    /// EOF/close requests are bounded best-effort teardown. Only observing the
    /// closed channel counts as channel_closed; it says nothing about children.
    pub async fn close(&mut self) -> bool {
        let Some(mut channel) = self.channel.take() else {
            return self.closed();
        };
        if !self.closed() {
            let _ = timeout(Duration::from_secs(1), channel.eof()).await;
            let _ = timeout(Duration::from_secs(1), channel.close()).await;
            let deadline = Instant::now() + Duration::from_secs(1);
            while Instant::now() < deadline {
                match timeout(
                    deadline.saturating_duration_since(Instant::now()),
                    channel.wait(),
                )
                .await
                {
                    Ok(None | Some(ChannelMsg::Close)) => {
                        self.report.channel_closed = true;
                        break;
                    }
                    Ok(Some(ChannelMsg::Eof)) => self.report.eof = true,
                    Ok(Some(ChannelMsg::ExitStatus { exit_status })) => {
                        if self.report.exit_status.replace(exit_status).is_some() {
                            self.fail("DESKTOP_PROTOCOL_INVALID");
                        }
                    }
                    Ok(Some(ChannelMsg::ExitSignal { .. })) => self.report.exit_signal = true,
                    Ok(Some(
                        ChannelMsg::Data { .. }
                        | ChannelMsg::Failure
                        | ChannelMsg::ExtendedData { .. },
                    )) => {
                        self.fail("DESKTOP_PROTOCOL_INVALID");
                    }
                    Ok(Some(_)) if Instant::now() < deadline => (),
                    _ => break,
                }
            }
        }
        self.closed()
    }
}

#[cfg(test)]
pub(super) mod test_support;
#[cfg(test)]
mod tests;
