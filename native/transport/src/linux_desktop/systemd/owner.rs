use super::application::{self, Application};
use super::{
    ActiveState, Capabilities, CatalogApp, ChromeControl, ChromeStorage, ExchangeError, Generation,
    InvocationId, Journal, JournalRecord, UnitStatus, app_control_command, app_start_command,
    capability_command, exchange, inspect_command,
};
use crate::forward::{Lease, Router};
use eidolon_model::{
    connection_profile::Profile,
    gui_session_policy::GuiUnresponsiveGrace,
    ids::SessionId,
    linux_desktop_v3::{Hash, StorageCapture, StorageRecord},
};
use russh::client;
use std::{os::unix::fs::FileTypeExt, path::Path};
use tokio::time::{Duration, Instant, sleep, timeout};
use tokio_util::sync::CancellationToken;

const FORWARD_TIMEOUT: Duration = Duration::from_secs(5);
const STARTUP_PROBE_WINDOW: Duration = Duration::from_secs(8);

/// Immutable connection and storage data captured before the owner gets permission to start.
pub struct ChromeTarget<'a> {
    pub profile: &'a Profile,
    pub storage: &'a StorageRecord,
    pub files: &'a Path,
    pub waypipe_path: &'a str,
    pub waypipe_hash: &'a str,
    pub uid: u32,
    pub session: SessionId,
}

/// An SSH-connected owner for one Chrome session. Until the compositor calls
/// accept_display, the remote service is only starting, even if forwarding succeeded.
pub struct ChromeOwner<'a, H: client::Handler> {
    client: &'a client::Handle<H>,
    router: &'a Router,
    target: ChromeTarget<'a>,
    capability: Capabilities,
    selected: Option<(Application, Journal)>,
    catalog: Option<Vec<CatalogApp>>,
    route: Option<Lease>,
    forward_established: bool,
    forward_may_exist: bool,
}

impl<'a, H: client::Handler> ChromeOwner<'a, H> {
    pub async fn connect(
        client: &'a client::Handle<H>,
        router: &'a Router,
        target: ChromeTarget<'a>,
        cancel: &CancellationToken,
    ) -> Result<Self, &'static str> {
        if !router.belongs_to(target.session) {
            return Err("STALE");
        }
        let capture =
            StorageCapture::from_profile(target.profile).map_err(|_| "SYSTEMD_PROFILE_INVALID")?;
        target
            .storage
            .matches_capture(&capture)
            .map_err(|_| "SYSTEMD_PROFILE_INVALID")?;
        let probe = capability_command(target.waypipe_path, target.waypipe_hash)?;
        let stdout = exchange(client, probe, cancel, || Ok(()))
            .await
            .map_err(exchange_code)?;
        let capability = Capabilities::parse(&stdout)?;
        if capability.uid != target.uid {
            return Err("SYSTEMD_OWNER_MISMATCH");
        }
        let catalog = application::discover(client, cancel).await.ok();
        Ok(Self {
            client,
            router,
            target,
            capability,
            selected: None,
            catalog,
            route: None,
            forward_established: false,
            forward_may_exist: false,
        })
    }

    pub(crate) fn catalog(&self) -> Option<&[CatalogApp]> {
        self.catalog.as_deref()
    }

    pub(crate) fn chrome_available(&self) -> bool {
        self.capability.chrome.is_some()
    }

    pub(crate) async fn select(
        &mut self,
        revision: Option<&Hash>,
        cancel: &CancellationToken,
    ) -> Result<String, &'static str> {
        if self.selected.is_some() {
            return Err("SYSTEMD_CLEANUP_PENDING");
        }
        let application = match revision {
            Some(revision) => {
                let catalog = self.catalog().ok_or("SYSTEMD_CATALOG_UNAVAILABLE")?;
                application::resolve(self.client, catalog, revision, cancel).await?
            }
            None => Application::chrome(&self.capability)?,
        };
        // A desktop entry keeps the same local recovery record when its
        // compositor moves between the primary and an additional workspace.
        let files = if eidolon_model::limits::workspace_number(self.target.files) > 1 {
            self.target
                .files
                .parent()
                .ok_or("SYSTEMD_JOURNAL_INVALID")?
        } else {
            self.target.files
        };
        let journal = Journal::open(
            files,
            self.target.storage.host_user_binding().as_str(),
            self.target.storage.profile_storage_id(),
            &application.app_key(),
        )?;
        let id = application.id.clone();
        self.selected = Some((application, journal));
        self.recover_pending(cancel).await?;
        Ok(id)
    }

    pub fn transport_connected(&self) -> bool {
        !self.client.is_closed()
    }

    pub fn forward_retired(&self) -> bool {
        self.route.is_none() && (!self.forward_may_exist || !self.transport_connected())
    }

    pub fn pending(&self) -> Option<&JournalRecord> {
        self.selected
            .as_ref()
            .and_then(|(_, journal)| journal.record())
    }

    fn journal(&mut self) -> Result<&mut Journal, &'static str> {
        self.selected
            .as_mut()
            .map(|(_, journal)| journal)
            .ok_or("SYSTEMD_APP_UNAVAILABLE")
    }

    fn storage(&self) -> ChromeStorage<'a> {
        ChromeStorage {
            installation: self.target.storage.installation_id(),
            profile: self.target.storage.profile_storage_id(),
        }
    }

    pub async fn start(
        &mut self,
        local_socket: &Path,
        grace: GuiUnresponsiveGrace,
        cancel: &CancellationToken,
    ) -> Result<Generation, &'static str> {
        if self.pending().is_some() {
            return Err("SYSTEMD_CLEANUP_PENDING");
        }
        if !local_socket.is_absolute()
            || local_socket.as_os_str().len() > 103
            || !std::fs::symlink_metadata(local_socket).is_ok_and(|m| m.file_type().is_socket())
        {
            return Err("FORWARD_SETUP_FAILED");
        }
        let generation = Generation::new();
        let remote_socket = self.capability.forward_socket(generation)?;
        let application = &self.selected.as_ref().ok_or("SYSTEMD_APP_UNAVAILABLE")?.0;
        let command = app_start_command(
            generation,
            &self.capability,
            self.storage(),
            application,
            self.target.waypipe_hash,
            grace,
        )?;
        let boot_id = self.capability.boot_id.clone();
        self.journal()?.reserve(generation, &boot_id, grace)?;
        let client = self.client;
        let journal = self.journal()?;
        let response = match exchange(client, command, cancel, || {
            journal.sent(generation).map_err(|_| ExchangeError::NotSent)
        })
        .await
        {
            Ok(response) => response,
            Err(ExchangeError::NotSent) => {
                self.journal()?.stopping(generation)?;
                self.journal()?.retire(generation, false, true)?;
                return Err("SYSTEMD_COMMAND_NOT_SENT");
            }
            Err(error) => return Err(exchange_code(error)),
        };
        if response != b"starting\n" {
            return Err("SYSTEMD_LAUNCH_UPDATE_UNKNOWN");
        }
        let invocation = self.await_active(generation, cancel).await?;
        self.journal()?.identify(generation, invocation)?;
        // Once the service is active its RuntimeDirectory exists; the service itself
        // waits for this socket before it starts Waypipe or Chrome.
        let lease = self.router.arm(
            self.target.session,
            remote_socket.clone(),
            local_socket.into(),
        )?;
        self.route = Some(lease);
        self.forward_may_exist = true;
        timeout(
            FORWARD_TIMEOUT,
            self.client.streamlocal_forward(remote_socket),
        )
        .await
        .map_err(|_| "FORWARD_TIMEOUT")?
        .map_err(|_| "FORWARD_REJECTED")?;
        self.forward_established = true;
        Ok(generation)
    }

    pub fn accept_display(&mut self, generation: Generation) -> Result<(), &'static str> {
        if !self.forward_established || self.route.is_none() {
            return Err("FORWARD_SETUP_FAILED");
        }
        self.journal()?.running(generation)
    }

    pub async fn inspect(
        &self,
        generation: Generation,
        cancel: &CancellationToken,
    ) -> Result<UnitStatus, &'static str> {
        let command = inspect_command(generation, &self.capability);
        let stdout = exchange(self.client, command, cancel, || Ok(()))
            .await
            .map_err(exchange_code)?;
        UnitStatus::parse(generation, &stdout)
    }

    async fn await_active(
        &self,
        generation: Generation,
        cancel: &CancellationToken,
    ) -> Result<InvocationId, &'static str> {
        let deadline = Instant::now() + STARTUP_PROBE_WINDOW;
        while Instant::now() < deadline {
            match self.inspect(generation, cancel).await? {
                UnitStatus::Loaded {
                    active_state: ActiveState::Active,
                    invocation: Some(invocation),
                    control_group: Some(_),
                    ..
                } => return Ok(invocation),
                UnitStatus::Loaded {
                    active_state: ActiveState::Failed,
                    ..
                } => {
                    return Err("SYSTEMD_START_FAILED");
                }
                _ => {}
            }
            tokio::select! {
                biased;
                _ = cancel.cancelled() => return Err("CANCELLED"),
                _ = sleep(Duration::from_millis(75)) => {}
            }
        }
        Err("SYSTEMD_START_TIMEOUT")
    }

    /// Caller confirms the activity owner and serial before asking the host to renew.
    pub async fn renew(
        &self,
        generation: Generation,
        cancel: &CancellationToken,
    ) -> Result<Vec<u8>, &'static str> {
        let command = self.control(ChromeControl::Renew, generation)?;
        exchange(self.client, command, cancel, || Ok(()))
            .await
            .map_err(exchange_code)
    }

    pub async fn request_stop(&mut self, generation: Generation) -> Result<(), &'static str> {
        self.journal()?.stopping(generation)?;
        let command = self.control(ChromeControl::Stop, generation)?;
        let cancel = CancellationToken::new();
        exchange(self.client, command, &cancel, || Ok(()))
            .await
            .map_err(exchange_code)?;
        Ok(())
    }

    /// Call even after a lost forward-registration ACK so the route stops accepting channels.
    pub async fn close_forward(&mut self, generation: Generation) -> Result<(), &'static str> {
        let path = self.capability.forward_socket(generation)?;
        if self.pending().and_then(JournalRecord::generation) != Some(generation) {
            return Err("STALE");
        }
        self.forward_established = false;
        if let Some(route) = self.route.take() {
            route.close().await;
        }
        if self.forward_may_exist {
            if !self.client.is_closed() {
                timeout(
                    FORWARD_TIMEOUT,
                    self.client.cancel_streamlocal_forward(path),
                )
                .await
                .map_err(|_| "FORWARD_TIMEOUT")?
                .map_err(|_| "FORWARD_REJECTED")?;
            }
            self.forward_may_exist = false;
        }
        Ok(())
    }

    pub async fn recover_pending(
        &mut self,
        cancel: &CancellationToken,
    ) -> Result<(), &'static str> {
        let Some(record) = self.pending() else {
            return Ok(());
        };
        if !record.local_retired() {
            return Err("SYSTEMD_LOCAL_CLEANUP_PENDING");
        }
        let generation = record.generation().ok_or("SYSTEMD_JOURNAL_INVALID")?;
        if record.remote_retired() || record.stage() == super::JournalStage::Reserved {
            self.journal()?.stopping(generation)?;
            self.journal()?.retire(generation, false, true)?;
            return Ok(());
        }
        if record.boot_id() == self.capability.boot_id {
            if record.invocation().is_none() {
                let UnitStatus::Loaded {
                    invocation: Some(invocation),
                    ..
                } = self.inspect(generation, cancel).await?
                else {
                    return Err("SYSTEMD_START_OUTCOME_UNKNOWN");
                };
                self.journal()?.identify(generation, invocation)?;
            }
            let _ = self.request_stop(generation).await;
        }
        self.finish_remote(generation).await
    }

    /// Check host-side retirement on the pinned connection before retiring the host journal proof.
    pub async fn finish_remote(&mut self, generation: Generation) -> Result<(), &'static str> {
        let pending = self
            .pending()
            .filter(|p| p.generation() == Some(generation))
            .ok_or("STALE")?;
        let remote_already_retired = pending.remote_retired();
        let old_boot_ended = pending.boot_id() != self.capability.boot_id;
        let can_reap_timer = pending.invocation().is_some();
        self.journal()?.stopping(generation)?;
        let cancel = CancellationToken::new();
        if !old_boot_ended && !remote_already_retired {
            if can_reap_timer {
                // A valid invocation proves the original Start had already passed.
                let command = self.control(ChromeControl::ReapAfterExit, generation)?;
                let _ = exchange(self.client, command, &cancel, || Ok(())).await;
            } else {
                // An absent unit cannot prove that a previously unconfirmed Start
                // won't subsequently reach systemd.
                return Err("SYSTEMD_START_OUTCOME_UNKNOWN");
            }
            let command = super::retired_command(generation, &self.capability);
            let bytes = exchange(self.client, command, &cancel, || Ok(()))
                .await
                .map_err(exchange_code)?;
            if bytes != b"retired\n" {
                return Err("SYSTEMD_CLEANUP_PENDING");
            }
        }
        self.journal()?.retire(generation, false, true)?;
        Ok(())
    }

    pub fn finish_local(&mut self, generation: Generation) -> Result<bool, &'static str> {
        if !self.forward_retired() {
            return Err("SYSTEMD_CLEANUP_PENDING");
        }
        self.journal()?.retire(generation, true, false)
    }

    fn control(
        &self,
        operation: ChromeControl,
        generation: Generation,
    ) -> Result<String, &'static str> {
        let pending = self
            .pending()
            .filter(|p| p.generation() == Some(generation))
            .ok_or("STALE")?;
        if operation == ChromeControl::Renew && pending.stage() != super::JournalStage::Running {
            return Err("SYSTEMD_LEASE_NOT_WAITING");
        }
        if pending.boot_id() != self.capability.boot_id {
            return Err("SYSTEMD_OWNER_MISMATCH");
        }
        let invocation = pending.invocation().ok_or("SYSTEMD_INVOCATION_UNKNOWN")?;
        let app_key = self
            .selected
            .as_ref()
            .ok_or("SYSTEMD_APP_UNAVAILABLE")?
            .0
            .app_key();
        app_control_command(
            operation,
            generation,
            invocation,
            &self.capability,
            self.storage(),
            &app_key,
        )
    }
}

fn exchange_code(error: ExchangeError) -> &'static str {
    match error {
        ExchangeError::NotSent => "SYSTEMD_COMMAND_NOT_SENT",
        ExchangeError::OutcomeUnknown => "SYSTEMD_COMMAND_OUTCOME_UNKNOWN",
        ExchangeError::Rejected(_) => "SYSTEMD_COMMAND_REJECTED",
    }
}
