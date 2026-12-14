//! renderer/SSHを所有しないWayland state。Displayのdispatchはprotocol ownerだけが行う。
pub use super::shm_budget::PoolRejection;
use super::{
    shm,
    shm_budget::{PoolBudget, PoolError, PoolLease, Usage},
};
use eidolon_model::{
    commands::AppMode,
    ids::{ContentSeq, SessionId, SurfaceId, WindowId},
    limits,
    linux_desktop_v3::presentation::NativeOrigin,
    pixels::{OwnedRgba, PixelBudget},
};
use smithay::{
    delegate_compositor, delegate_output, delegate_seat,
    input::{Seat, SeatHandler, SeatState, pointer::CursorImageStatus},
    output::{Mode, Output, PhysicalProperties, Scale, Subpixel},
    reexports::wayland_server::{
        Client, DataInit, Dispatch, DisplayHandle, Resource, WEnum,
        backend::{ClientData, ClientId, DisconnectReason, GlobalId, ObjectId},
        delegate_dispatch, delegate_global_dispatch,
        protocol::{
            wl_buffer::WlBuffer,
            wl_compositor::WlCompositor,
            wl_data_device::{self, WlDataDevice},
            wl_data_device_manager::{self, WlDataDeviceManager},
            wl_output::WlOutput,
            wl_seat::WlSeat,
            wl_shm::{self, WlShm},
            wl_shm_pool::{self, WlShmPool},
            wl_surface::{self, WlSurface},
        },
    },
    utils::{Serial, Transform},
    wayland::{
        buffer::BufferHandler,
        compositor::{
            BufferAssignment, Cacheable, CompositorClientState, CompositorHandler, CompositorState,
            SurfaceAttributes, TraversalAction, add_pre_commit_hook, is_sync_subsurface,
            with_states, with_surface_tree_upward,
        },
        output::OutputHandler,
        selection::{
            SelectionHandler,
            data_device::{
                ClientDndGrabHandler, DataDeviceHandler, DataDeviceState, ServerDndGrabHandler,
            },
        },
        shell::xdg::{
            Configure, PopupSurface, PositionerState, ToplevelSurface, XdgShellHandler,
            XdgShellState, XdgToplevelSurfaceData,
        },
        shm::{BufferData, ShmBufferUserData, ShmHandler, ShmPoolUserData, ShmState},
    },
};
use std::{
    collections::{HashMap, HashSet},
    num::NonZeroUsize,
    os::fd::OwnedFd,
    sync::{Arc, Weak},
};

#[derive(Default)]
pub struct ClientState {
    compositor: CompositorClientState,
    /// Set exactly once at native accept. A v2 or Termux client has no v3 origin.
    pub(crate) origin: Option<NativeOrigin>,
    input_method: bool,
}
impl ClientData for ClientState {
    fn initialized(&self, _: ClientId) {}
    fn disconnected(&self, _: ClientId, _: DisconnectReason) {}
}

#[derive(Clone, Copy, Debug, Default)]
pub struct Counters {
    pub commits: u64,
    pub configures: u64,
    pub acks: u64,
    pub copies: u64,
    pub releases: u64,
    pub callbacks: u64,
    pub bad_maps: u64,
    pub cancellations: u64,
    pub maps: u64,
    pub unmaps: u64,
    pub pool_rejections: u64,
    pub surface_rejections: u64,
    pub last_pool_rejection: Option<PoolRejection>,
    pub toplevel_rejections: u64,
    pub client_rejections: u64,
}

impl Counters {
    fn pool_error(&mut self, error: PoolError, fallback: &'static str) -> String {
        if let PoolError::Limit(rejection) = error {
            self.pool_rejections += 1;
            self.last_pool_rejection = Some(rejection);
            rejection.to_string()
        } else {
            fallback.to_owned()
        }
    }
}

/// SurfaceAttributesと同じtransaction/cacheを通る使用token。未適用の同期commitも保持する。
/// None=変更なし、Some(None)=detach、Some(Some(token))=新buffer。
#[derive(Default)]
struct BufferUse {
    update: Option<Option<Arc<()>>>,
}
impl Cacheable for BufferUse {
    fn commit(&mut self, _: &DisplayHandle) -> Self {
        Self {
            update: self.update.take(),
        }
    }
    fn merge_into(self, into: &mut Self, _: &DisplayHandle) {
        if self.update.is_some() {
            into.update = self.update;
        }
    }
}

#[path = "clipboard.rs"]
mod clipboard;
#[path = "external_ime.rs"]
mod external_ime;
#[path = "ime.rs"]
mod ime;
#[cfg(any(test, feature = "debug-fixtures"))]
#[path = "ime_checks.rs"]
pub mod ime_checks;
#[path = "input.rs"]
mod input;
#[path = "pointer.rs"]
mod pointer;
#[path = "popup.rs"]
mod popup;
#[path = "positioner.rs"]
mod positioner;
/// 所有済みsnapshot以外はprotocol ownerから持ち出さない。
#[path = "snapshot.rs"]
mod snapshot;
pub use clipboard::SelectionCapture;
pub use ime::ImeReport;
pub use input::InputReport;
pub(crate) use input::monotonic_time_ms;
pub use pointer::PointerReport;
pub use popup::PopupReport;
pub use snapshot::WindowReport;

pub struct ProtocolState {
    pub(crate) memfd_owner: crate::session_memfds::Owner,
    keymap_lease: Option<crate::session_memfds::FileLease>,
    display_handle: DisplayHandle,
    compositor: CompositorState,
    shell: XdgShellState,
    shm: ShmState,
    seats: SeatState<Self>,
    _seat: Seat<Self>,
    input: input::InputState,
    ime: ime::ImeState,
    external_ime: external_ime::ExternalIme,
    data_device: DataDeviceState,
    output: Output,
    _globals: Vec<GlobalId>,
    surfaces: Vec<WlSurface>,
    toplevels: HashMap<ObjectId, snapshot::WindowRecord>,
    // wl_surface全体のSURFACES上限内。拒否roleをWindowId/描画へ登録しない。
    rejected_toplevels: HashSet<ObjectId>,
    popups: Vec<PopupSurface>,
    dismissed_popups: HashSet<ObjectId>,
    popup_grabs: Vec<ObjectId>,
    // Actual compositor configure ACK and accepted grab serials; never client claims.
    popup_ack_serials: HashMap<ObjectId, u32>,
    popup_grab_serials: HashMap<ObjectId, u32>,
    popup_focused: Option<WlSurface>,
    session: SessionId,
    termux_terminal_nonce: Option<String>,
    // Captured by Session::start_v3 before the first listener accept. No
    // second same-session "origin" can be substituted through this port.
    verified_origin: Option<NativeOrigin>,
    // An empty display after disconnect is not a fresh listener ownership epoch.
    accepted_any: bool,
    // One-way v3 admission fence. Existing clients remain for cleanup.
    new_roles_open: bool,
    next_window: Option<WindowId>,
    next_surface: Option<SurfaceId>,
    next_content: Option<ContentSeq>,
    surface_meta: HashMap<ObjectId, snapshot::SurfaceMeta>,
    pixels: HashMap<ObjectId, Arc<OwnedRgba>>,
    pixel_budget: PixelBudget,
    pools: PoolBudget,
    pool_leases: HashMap<ObjectId, Weak<PoolLease>>,
    release_queue: HashMap<ObjectId, WlBuffer>,
    buffer_uses: HashMap<ObjectId, Weak<()>>,
    data_devices: HashMap<ObjectId, WlDataDevice>,
    clipboard: clipboard::Clipboard,
    pub counters: Counters,
}

/// client受入前だけに使う。元handlerには非公開seat/output dataも保持される。
fn cap<I: Resource + 'static>(dh: &DisplayHandle, old: GlobalId, version: u32) -> GlobalId {
    let backend = dh.backend_handle();
    let handler = backend
        .get_global_handler::<ProtocolState>(old.clone())
        .expect("new global");
    backend.remove_global::<ProtocolState>(old);
    backend.create_global::<ProtocolState>(I::interface(), version, handler)
}

impl ProtocolState {
    pub fn new(dh: &DisplayHandle, session: SessionId) -> Self {
        Self::new_with_budget(dh, session, PixelBudget::default())
    }
    pub fn new_with_budget(
        dh: &DisplayHandle,
        session: SessionId,
        pixel_budget: PixelBudget,
    ) -> Self {
        let compositor = CompositorState::new::<Self>(dh);
        let shell = XdgShellState::new::<Self>(dh);
        let shm = ShmState::new::<Self>(dh, []);
        let mut seats = SeatState::new();
        let seat = seats.new_wl_seat(dh, "eidolon");
        let data_device = DataDeviceState::new::<Self>(dh);
        let output = Output::new(
            "Eidolon-1".into(),
            PhysicalProperties {
                size: (0, 0).into(),
                subpixel: Subpixel::Unknown,
                make: "Eidolon".into(),
                model: "Virtual".into(),
            },
        );
        let mode = Mode {
            size: (1024, 768).into(),
            refresh: 60000,
        };
        output.change_current_state(
            Some(mode),
            Some(Transform::Normal),
            Some(Scale::Integer(1)),
            Some((0, 0).into()),
        );
        output.set_preferred(mode);
        let output_global = output.create_global::<Self>(dh);
        let globals = vec![
            cap::<WlCompositor>(dh, compositor.compositor_global(), 4),
            compositor.subcompositor_global(),
            cap::<WlShm>(dh, shm.global(), 1),
            cap::<WlOutput>(dh, output_global, 3),
            cap::<WlSeat>(dh, seat.global().expect("Wayland seat"), 5),
            cap::<smithay::reexports::wayland_protocols::xdg::shell::server::xdg_wm_base::XdgWmBase>(
                dh,
                shell.global(),
                1,
            ),
            data_device.global(),
            ime::create_global(dh),
            external_ime::method_global(dh),
            external_ime::keyboard_global(dh),
        ];
        Self {
            display_handle: dh.clone(),
            compositor,
            shell,
            shm,
            seats,
            _seat: seat,
            input: Default::default(),
            ime: Default::default(),
            external_ime: Default::default(),
            data_device,
            output,
            _globals: globals,
            surfaces: vec![],
            toplevels: HashMap::new(),
            rejected_toplevels: HashSet::new(),
            popups: vec![],
            dismissed_popups: HashSet::new(),
            popup_grabs: vec![],
            popup_ack_serials: HashMap::new(),
            popup_grab_serials: HashMap::new(),
            popup_focused: None,
            session,
            termux_terminal_nonce: None,
            verified_origin: None,
            accepted_any: false,
            new_roles_open: true,
            next_window: WindowId::new(1).ok(),
            next_surface: SurfaceId::new(1).ok(),
            next_content: ContentSeq::new(1).ok(),
            surface_meta: HashMap::new(),
            pixels: HashMap::new(),
            pixel_budget,
            pools: PoolBudget::default(),
            pool_leases: HashMap::new(),
            memfd_owner: Default::default(),
            keymap_lease: None,
            release_queue: HashMap::new(),
            buffer_uses: HashMap::new(),
            data_devices: HashMap::new(),
            clipboard: Default::default(),
            counters: Counters::default(),
        }
    }

    pub fn pixel_bytes(&self) -> usize {
        self.pixel_budget.used_bytes()
    }
    pub(crate) fn set_termux_terminal_context(&mut self, mode: AppMode, nonce: &str) {
        self.termux_terminal_nonce = (mode == AppMode::Foot).then(|| nonce.to_owned());
    }
    /// The I2-owned Session installs a unique, immutable native origin before
    /// accepting its first client. Only the Session/permit path may call it.
    pub fn bind_v3_origin(&mut self, origin: &NativeOrigin) -> Result<(), &'static str> {
        if !self.new_roles_open
            || self.accepted_any
            || self.verified_origin.is_some()
            || origin.session() != self.session
        {
            return Err("APP_ORIGIN_UNKNOWN");
        }
        self.verified_origin = Some(origin.clone());
        Ok(())
    }

    /// Close new v3 clients/roles without discarding existing protocol state,
    /// window history, callbacks or native/SDK retirement evidence.
    pub fn seal_new_roles(&mut self) {
        self.new_roles_open = false;
        self.reset_input();
    }

    pub fn accept(
        &mut self,
        dh: &DisplayHandle,
        stream: std::os::unix::net::UnixStream,
    ) -> Result<Client, &'static str> {
        if self.verified_origin.is_some() {
            return Err("APP_ORIGIN_UNKNOWN");
        }
        self.accept_captured(dh, stream, None, false)
    }

    /// Only the owned v3 Session may call this route with its captured I2
    /// LaunchPermit origin. Remote app_id/title/PID/UID cannot supply origin.
    pub fn accept_with_origin(
        &mut self,
        dh: &DisplayHandle,
        stream: std::os::unix::net::UnixStream,
        origin: &NativeOrigin,
    ) -> Result<Client, &'static str> {
        if origin.session() != self.session || self.verified_origin.as_ref() != Some(origin) {
            return Err("APP_ORIGIN_UNKNOWN");
        }
        self.accept_captured(dh, stream, Some(origin.clone()), false)
    }

    fn accept_captured(
        &mut self,
        dh: &DisplayHandle,
        stream: std::os::unix::net::UnixStream,
        origin: Option<NativeOrigin>,
        input_method: bool,
    ) -> Result<Client, &'static str> {
        if !self.new_roles_open {
            return Err("STALE");
        }
        let mut clients = 0;
        dh.backend_handle().with_all_clients(|_| clients += 1);
        let ime_connected = self.external_ime.connected(dh);
        if !input_method && clients >= limits::CLIENTS + usize::from(ime_connected) {
            self.counters.client_rejections += 1;
            return Err("RESOURCE_LIMIT");
        }
        let client = dh
            .clone()
            .insert_client(
                stream,
                Arc::new(ClientState {
                    compositor: CompositorClientState::default(),
                    origin,
                    input_method,
                }),
            )
            .map_err(|_| "CLIENT_ACCEPT")?;
        self.accepted_any = true;
        Ok(client)
    }
    pub fn pool_usage(&self) -> Usage {
        self.pools.usage()
    }
    pub fn surface_count(&self) -> usize {
        self.surfaces.len()
    }
    pub fn rejected_toplevel_count(&self) -> usize {
        self.rejected_toplevels.len()
    }
    #[cfg(any(test, feature = "debug-fixtures"))]
    pub(super) fn surfaces_for_check(&self) -> Vec<WlSurface> {
        self.surfaces.clone()
    }
    pub fn image(&self, surface: &WlSurface) -> Option<&Arc<OwnedRgba>> {
        self.pixels.get(&surface.id())
    }

    /// dispatch後に呼ぶ。未commitの別surfaceも同bufferを保持していればreleaseを遅らせる。
    pub fn finish_dispatch(&mut self, dh: &DisplayHandle) {
        self.refresh_input_focus();
        self.refresh_popup_focus();
        self.sync_external_ime();
        self.clipboard_tick(dh);
        self.pool_leases.retain(|_, lease| lease.strong_count() > 0);
        let mut attached = HashSet::new();
        for surface in &self.surfaces {
            with_states(surface, |states| {
                let mut attrs = states.cached_state.get::<SurfaceAttributes>();
                if let Some(BufferAssignment::NewBuffer(buffer)) = &attrs.current().buffer {
                    attached.insert(buffer.id());
                }
                if let Some(BufferAssignment::NewBuffer(buffer)) = &attrs.pending().buffer {
                    attached.insert(buffer.id());
                }
            });
        }
        self.release_queue.retain(|id, buffer| {
            if attached.contains(id)
                || self
                    .buffer_uses
                    .get(id)
                    .is_some_and(|token| token.strong_count() > 0)
            {
                return true;
            }
            if buffer.is_alive() {
                buffer.release();
                self.counters.releases += 1;
            }
            false
        });
        self.buffer_uses
            .retain(|id, token| token.strong_count() > 0 || self.release_queue.contains_key(id));
        self.data_devices.retain(|_, device| device.is_alive());
    }

    /// visible/presentが確認できたsurfaceだけに呼ぶ。protocol fixtureは明示的な仮想clockを使う。
    pub(super) fn complete_frame(&mut self, surface: &WlSurface, time_ms: u32) {
        if self.pixels.contains_key(&surface.id()) {
            with_states(surface, |states| {
                for callback in states
                    .cached_state
                    .get::<SurfaceAttributes>()
                    .current()
                    .frame_callbacks
                    .drain(..)
                {
                    callback.done(time_ms);
                    self.counters.callbacks += 1;
                }
            });
        }
    }

    fn in_rejected_toplevel(&self, surface: &WlSurface) -> bool {
        let mut current = surface.clone();
        let mut seen = HashSet::new();
        for _ in 0..=limits::SURFACES {
            if !seen.insert(current.id()) {
                return false;
            }
            if self.rejected_toplevels.contains(&current.id()) {
                return true;
            }
            if let Some(parent) = smithay::wayland::compositor::get_parent(&current) {
                current = parent;
            } else if let Some(parent) = self
                .popups
                .iter()
                .find(|p| p.wl_surface() == &current)
                .and_then(|p| p.get_parent_surface())
            {
                current = parent;
            } else {
                return false;
            }
        }
        false
    }
    /// 拒否roleへ交差したbufferをcopyせず解放する。他surface/cacheの使用tokenは維持する。
    fn discard_committed(&mut self, surface: &WlSurface) {
        let assignment = with_states(surface, |states| {
            let mut cached = states.cached_state.get::<SurfaceAttributes>();
            let attrs = cached.current();
            attrs.damage.clear();
            attrs.buffer_delta.take();
            attrs.buffer.take()
        });
        let changed = assignment.is_some();
        if let Some(BufferAssignment::NewBuffer(buffer)) = assignment {
            self.release_queue.insert(buffer.id(), buffer);
        }
        if changed {
            with_states(surface, |states| {
                states
                    .cached_state
                    .get::<BufferUse>()
                    .current()
                    .update
                    .take();
            });
        }
        self.pixels.remove(&surface.id());
        self.output.leave(surface);
    }

    fn copy_committed(&mut self, surface: &WlSurface) {
        let assignment = with_states(surface, |states| {
            let mut cached = states.cached_state.get::<SurfaceAttributes>();
            let attrs = cached.current();
            // owned画像は全体copyするため、damageを次frameへ蓄積しない。
            attrs.damage.clear();
            attrs.buffer_delta.take();
            attrs.buffer.take()
        });
        let changed = assignment.is_some();
        match assignment {
            Some(BufferAssignment::NewBuffer(buffer)) => {
                match shm::copy_buffer(&buffer, &self.pixel_budget) {
                    Ok(pixels) => {
                        let new = self.pixels.insert(surface.id(), pixels).is_none();
                        if new {
                            self.output.enter(surface);
                        }
                        self.counters.copies += 1;
                        self.update_surface_metadata(surface, true);
                    }
                    Err(shm::CopyError::BadMap) => {
                        self.counters.bad_maps += 1;
                    }
                    // Keep the preceding frame if another window owns the remaining copy budget.
                    // Without new content the resize can time out and restore the old configure.
                    Err(shm::CopyError::ResourceLimit) => {}
                    Err(_) => {
                        surface.post_error(wl_surface::Error::InvalidSize, "SHM buffer rejected")
                    }
                }
                self.release_queue.insert(buffer.id(), buffer);
            }
            Some(BufferAssignment::Removed) => {
                self.reset_unmapped_toplevel(surface);
                self.pixels.remove(&surface.id());
                self.output.leave(surface);
            }
            None => {
                self.update_surface_metadata(surface, false);
            }
        }
        if changed {
            // 実copyの終了後だけ、このsurfaceのcurrent使用tokenを外す。
            // 他surface・未適用cacheのtokenが残ればfinish_dispatchはreleaseしない。
            with_states(surface, |states| {
                states
                    .cached_state
                    .get::<BufferUse>()
                    .current()
                    .update
                    .take();
            });
        }
    }
}

impl CompositorHandler for ProtocolState {
    fn compositor_state(&mut self) -> &mut CompositorState {
        &mut self.compositor
    }
    fn client_compositor_state<'a>(&self, client: &'a Client) -> &'a CompositorClientState {
        &client
            .get_data::<ClientState>()
            .expect("accepted client data")
            .compositor
    }
    fn new_surface(&mut self, surface: &WlSurface) {
        if self.surfaces.len() >= limits::SURFACES {
            self.counters.surface_rejections += 1;
            surface.post_error(wl_surface::Error::InvalidSize, "surface budget exceeded");
        } else {
            if !self.register_surface(surface) {
                return;
            }
            self.surfaces.push(surface.clone());
            add_pre_commit_hook::<Self, _>(surface, |state, _, surface| {
                let pending = with_states(surface, |states| {
                    match &states
                        .cached_state
                        .get::<SurfaceAttributes>()
                        .pending()
                        .buffer
                    {
                        Some(BufferAssignment::NewBuffer(buffer)) => Some(Some(buffer.id())),
                        Some(BufferAssignment::Removed) => Some(None),
                        None => None,
                    }
                });
                if let Some(pending) = pending {
                    let token = pending.map(|id| {
                        state
                            .buffer_uses
                            .get(&id)
                            .and_then(Weak::upgrade)
                            .unwrap_or_else(|| {
                                let token = Arc::new(());
                                state.buffer_uses.insert(id, Arc::downgrade(&token));
                                token
                            })
                    });
                    with_states(surface, |states| {
                        states.cached_state.get::<BufferUse>().pending().update = Some(token);
                    });
                }
            });
        }
    }
    fn commit(&mut self, surface: &WlSurface) {
        self.counters.commits += 1;
        if self.in_rejected_toplevel(surface) {
            let mut ignored = vec![];
            with_surface_tree_upward(
                surface,
                (),
                |_, _, _| TraversalAction::DoChildren(()),
                |surface, _, _| ignored.push(surface.clone()),
                |_, _, _| true,
            );
            for surface in ignored {
                self.discard_committed(&surface);
            }
            return;
        }
        if !self.prepare_role_commit(surface) {
            return;
        }
        if is_sync_subsurface(surface) {
            return;
        }
        let mut applied = vec![];
        with_surface_tree_upward(
            surface,
            (),
            |_, _, _| TraversalAction::DoChildren(()),
            |surface, _, _| applied.push(surface.clone()),
            |_, _, _| true,
        );
        for surface in applied {
            self.copy_committed(&surface);
        }
        if let Some(root) = self.root_for_surface(surface) {
            self.refresh_window(&root);
        }
    }
    fn destroyed(&mut self, surface: &WlSurface) {
        self.ime_surface_destroyed(surface);
        let window = self
            .surface_meta
            .get(&surface.id())
            .and_then(|meta| meta.window);
        self.rejected_toplevels.remove(&surface.id());
        self.forget_toplevel(surface);
        self.forget_popup(surface);
        self.surface_meta.remove(&surface.id());
        self.popups.retain(|popup| popup.wl_surface() != surface);
        self.dismissed_popups.remove(&surface.id());
        self.popup_ack_serials.remove(&surface.id());
        self.popup_grab_serials.remove(&surface.id());
        self.pixels.remove(&surface.id());
        self.surfaces.retain(|s| s != surface);
        self.output.leave(surface);
        if let Some(window) = window {
            let root = self
                .toplevels
                .iter()
                .find(|(_, record)| record.id == window)
                .map(|(id, _)| id.clone());
            if let Some(root) = root {
                self.refresh_window(&root);
            }
        }
    }
}

fn limit_text(value: &mut Option<String>) {
    if let Some(value) = value {
        let mut end = value.len().min(512);
        while !value.is_char_boundary(end) {
            end -= 1;
        }
        value.truncate(end);
    }
}
impl XdgShellHandler for ProtocolState {
    fn xdg_shell_state(&mut self) -> &mut XdgShellState {
        &mut self.shell
    }
    fn new_toplevel(&mut self, toplevel: ToplevelSurface) {
        // surface作成で既に拒否したobjectを別の拒否表へ蓄積しない。
        if !self.surface_meta.contains_key(&toplevel.wl_surface().id()) {
            return;
        }
        if !self.new_roles_open || self.toplevels.len() >= limits::TOPLEVELS {
            // protocol errorは同じfoot serverの既存窓も切る。新しい余剰roleだけ閉じる。
            // 拒否後のin-flight commitもcopyしない。clientが従わなくてもsurface予算は不変。
            self.rejected_toplevels.insert(toplevel.wl_surface().id());
            self.counters.toplevel_rejections += 1;
            toplevel.send_close();
        } else {
            self.register_toplevel(toplevel);
        }
    }
    fn new_popup(&mut self, popup: PopupSurface, _: PositionerState) {
        if !self.new_roles_open {
            // Keep the object for normal destroy cleanup, but never admit
            // a late popup as an input/focus route after Stop.
            self.dismissed_popups.insert(popup.wl_surface().id());
            popup.send_popup_done();
            self.popups.push(popup);
            return;
        }
        if popup.get_parent_surface().is_none() {
            popup
                .wl_surface()
                .post_error(wl_surface::Error::InvalidSize, "popup parent required");
        } else {
            let rejected = self.in_rejected_toplevel(popup.get_parent_surface().as_ref().unwrap());
            if rejected {
                self.dismissed_popups.insert(popup.wl_surface().id());
                popup.send_popup_done();
            }
            self.popups.push(popup);
        }
    }
    fn move_request(&mut self, surface: ToplevelSurface, seat: WlSeat, serial: Serial) {
        self.request_title_move(surface.wl_surface(), &seat, serial.into());
    }
    fn grab(&mut self, popup: PopupSurface, seat: WlSeat, serial: Serial) {
        if !self.new_roles_open {
            return;
        }
        self.grab_popup(popup, seat, serial);
    }
    fn reposition_request(&mut self, _: PopupSurface, _: PositionerState, _: u32) {}
    fn ack_configure(&mut self, surface: WlSurface, configure: Configure) {
        self.counters.acks += 1;
        match configure {
            Configure::Toplevel(configure) => {
                if let Some(window) = self.toplevels.get_mut(&surface.id()) {
                    window.resize.acknowledge(configure.serial.into());
                }
            }
            Configure::Popup(configure) => {
                if self
                    .popups
                    .iter()
                    .any(|popup| popup.wl_surface() == &surface)
                {
                    self.popup_ack_serials
                        .insert(surface.id(), configure.serial.into());
                }
            }
        }
        self.role_acked(&surface);
    }
    fn title_changed(&mut self, surface: ToplevelSurface) {
        with_states(surface.wl_surface(), |states| {
            limit_text(
                &mut states
                    .data_map
                    .get::<XdgToplevelSurfaceData>()
                    .unwrap()
                    .lock()
                    .unwrap()
                    .title,
            )
        });
    }
    fn app_id_changed(&mut self, surface: ToplevelSurface) {
        with_states(surface.wl_surface(), |states| {
            limit_text(
                &mut states
                    .data_map
                    .get::<XdgToplevelSurfaceData>()
                    .unwrap()
                    .lock()
                    .unwrap()
                    .app_id,
            )
        });
    }
    fn toplevel_destroyed(&mut self, surface: ToplevelSurface) {
        self.rejected_toplevels.remove(&surface.wl_surface().id());
        self.forget_toplevel(surface.wl_surface());
    }
    fn popup_destroyed(&mut self, surface: PopupSurface) {
        self.forget_popup(surface.wl_surface());
    }
}
impl OutputHandler for ProtocolState {}
impl SeatHandler for ProtocolState {
    type KeyboardFocus = WlSurface;
    type PointerFocus = WlSurface;
    type TouchFocus = WlSurface;
    fn seat_state(&mut self) -> &mut SeatState<Self> {
        &mut self.seats
    }
    fn focus_changed(&mut self, _: &Seat<Self>, focus: Option<&WlSurface>) {
        self.ime_new_focus(focus);
        self.clipboard_new_focus(focus);
        self.clipboard_focus(&self.display_handle.clone());
    }
    fn cursor_image(&mut self, _: &Seat<Self>, _: CursorImageStatus) {}
}
impl ShmHandler for ProtocolState {
    fn shm_state(&self) -> &ShmState {
        &self.shm
    }
}
impl BufferHandler for ProtocolState {
    fn buffer_destroyed(&mut self, _: &WlBuffer) {}
}
impl SelectionHandler for ProtocolState {
    type SelectionUserData = ();
}
impl DataDeviceHandler for ProtocolState {
    fn data_device_state(&self) -> &DataDeviceState {
        &self.data_device
    }
}
impl ClientDndGrabHandler for ProtocolState {}
impl ServerDndGrabHandler for ProtocolState {
    fn send(&mut self, _: String, _: OwnedFd, _: Seat<Self>) {}
}

impl Dispatch<WlShm, ()> for ProtocolState {
    fn request(
        state: &mut Self,
        client: &Client,
        shm: &WlShm,
        request: wl_shm::Request,
        _: &(),
        _: &DisplayHandle,
        data_init: &mut DataInit<'_, Self>,
    ) {
        if let wl_shm::Request::CreatePool { id, fd, size } = request {
            let Some(size) = usize::try_from(size).ok().and_then(NonZeroUsize::new) else {
                shm.post_error(wl_shm::Error::InvalidStride, "invalid SHM pool size");
                return;
            };
            let lease = match state.pools.reserve(client.id(), size.get()) {
                Ok(lease) => lease,
                Err(error) => {
                    let message = state.counters.pool_error(error, "invalid SHM pool size");
                    shm.post_error(wl_shm::Error::InvalidFd, message);
                    return;
                }
            };
            let weak = Arc::downgrade(&lease);
            let file = state.memfd_owner.track(std::os::fd::AsFd::as_fd(&fd), true);
            match ShmPoolUserData::new_with_drop_guard(fd, size, Box::new((lease, file))) {
                Ok(data) => {
                    let pool = data_init.init(id, data);
                    state.pool_leases.insert(pool.id(), weak);
                }
                Err(_) => shm.post_error(wl_shm::Error::InvalidFd, "SHM pool map failed"),
            }
        }
    }
}
impl Dispatch<WlShmPool, ShmPoolUserData> for ProtocolState {
    fn request(
        state: &mut Self,
        client: &Client,
        pool: &WlShmPool,
        request: wl_shm_pool::Request,
        data: &ShmPoolUserData,
        dh: &DisplayHandle,
        init: &mut DataInit<'_, Self>,
    ) {
        match &request {
            wl_shm_pool::Request::CreateBuffer {
                offset,
                width,
                height,
                stride,
                format,
                ..
            } => {
                let valid = match format {
                    WEnum::Value(format) => shm::validate_layout(
                        BufferData {
                            offset: *offset,
                            width: *width,
                            height: *height,
                            stride: *stride,
                            format: *format,
                        },
                        data.size(),
                    ),
                    WEnum::Unknown(_) => Err(shm::CopyError::UnsupportedFormat),
                };
                if let Err(error) = valid {
                    // requestのNewは未初期化のままでも、creating objectへのerrorでclientを終了する。
                    let code = if error == shm::CopyError::UnsupportedFormat {
                        wl_shm::Error::InvalidFormat
                    } else {
                        wl_shm::Error::InvalidStride
                    };
                    pool.post_error(code, "invalid SHM buffer layout");
                    return;
                }
            }
            wl_shm_pool::Request::Resize { size } => {
                let lease = state.pool_leases.get(&pool.id()).and_then(Weak::upgrade);
                let result = match (usize::try_from(*size), lease) {
                    (Ok(size), Some(lease)) => lease.grow(size),
                    _ => Err(PoolError::InvalidRequest),
                };
                if let Err(error) = result {
                    let message = state.counters.pool_error(error, "SHM resize rejected");
                    pool.post_error(wl_shm::Error::InvalidFd, message);
                    return;
                }
            }
            _ => (),
        }
        <ShmState as Dispatch<WlShmPool, ShmPoolUserData, Self>>::request(
            state, client, pool, request, data, dh, init,
        );
    }
    fn destroyed(state: &mut Self, _: ClientId, pool: &WlShmPool, _: &ShmPoolUserData) {
        state.pool_leases.remove(&pool.id());
    }
}

// DataDeviceStateのsource作成delegateが要求するuserdata型にも対応するが、
// 製品deviceは下のmanagerからunit userdataで生成し、Seatとの強参照循環を作らない。
impl<U: Send + Sync + 'static> Dispatch<WlDataDevice, U> for ProtocolState {
    fn request(
        state: &mut Self,
        client: &Client,
        device: &WlDataDevice,
        request: wl_data_device::Request,
        _: &U,
        dh: &DisplayHandle,
        _: &mut DataInit<'_, Self>,
    ) {
        match request {
            wl_data_device::Request::SetSelection { source, serial } => {
                let valid = state.valid_input_serial(serial, client, false)
                    && source.as_ref().is_none_or(|s| {
                        s.is_alive()
                            && s.client().is_some_and(|c| c.id() == client.id())
                            && smithay::wayland::selection::data_device::with_source_metadata(
                                s,
                                |m| !m.mime_types.is_empty(),
                            )
                            .unwrap_or(false)
                    });
                if valid {
                    let root = state.selection_serial_root(serial, client);
                    state.set_clipboard(dh, source, root);
                } else {
                    if let Some(source) = source {
                        source.cancelled();
                        state.counters.cancellations += 1;
                    }
                    device.selection(None);
                }
            }
            wl_data_device::Request::StartDrag { source, .. } => {
                if let Some(source) = source {
                    source.cancelled();
                    state.counters.cancellations += 1;
                }
                device.selection(None);
            }
            wl_data_device::Request::Release => {
                state.data_devices.remove(&device.id());
            }
            _ => unreachable!(),
        }
    }
    fn destroyed(state: &mut Self, _: ClientId, device: &WlDataDevice, _: &U) {
        state.data_devices.remove(&device.id());
    }
}

impl Dispatch<WlDataDeviceManager, ()> for ProtocolState {
    fn request(
        state: &mut Self,
        client: &Client,
        manager: &WlDataDeviceManager,
        request: wl_data_device_manager::Request,
        data: &(),
        dh: &DisplayHandle,
        init: &mut DataInit<'_, Self>,
    ) {
        if let wl_data_device_manager::Request::GetDataDevice { id, seat } = request {
            if !state._seat.owns(&seat) {
                init.post_error(id, 0u32, "unmanaged seat");
                return;
            }
            // selectionは製品側で実装済み。Smithay 0.7のSeatDataに二重登録すると
            // releaseなしの切断でdevice→seat→deviceが残り、keymap FDも回収されない。
            let device = init.init(id, ());
            state.advertise_clipboard(dh, &device);
            state.data_devices.insert(device.id(), device);
        } else {
            <DataDeviceState as Dispatch<WlDataDeviceManager, (), Self>>::request(
                state, client, manager, request, data, dh, init,
            );
        }
    }
}
delegate_compositor!(ProtocolState);
use smithay::reexports::wayland_protocols::xdg::shell::server::{
    xdg_popup::XdgPopup, xdg_surface::XdgSurface, xdg_toplevel::XdgToplevel, xdg_wm_base::XdgWmBase,
};
use smithay::wayland::shell::xdg::{
    XdgShellSurfaceUserData, XdgSurfaceUserData, XdgWmBaseUserData,
};
delegate_global_dispatch!(ProtocolState: [XdgWmBase: ()] => XdgShellState);
delegate_dispatch!(ProtocolState: [XdgWmBase: XdgWmBaseUserData] => XdgShellState);
delegate_dispatch!(ProtocolState: [XdgSurface: XdgSurfaceUserData] => XdgShellState);
delegate_dispatch!(ProtocolState: [XdgPopup: XdgShellSurfaceUserData] => XdgShellState);
delegate_dispatch!(ProtocolState: [XdgToplevel: XdgShellSurfaceUserData] => XdgShellState);
delegate_output!(ProtocolState);
delegate_seat!(ProtocolState);
delegate_global_dispatch!(ProtocolState: [WlShm: ()] => ShmState);
delegate_dispatch!(ProtocolState: [WlBuffer: ShmBufferUserData] => ShmState);
delegate_global_dispatch!(ProtocolState: [WlDataDeviceManager: ()] => DataDeviceState);

#[cfg(test)]
#[path = "v3_fixture_test_support.rs"]
mod v3_fixture_test_support;

#[cfg(test)]
#[test]
fn initial_configure_uses_large_size_only_for_first_termux_terminal() {
    use self::v3_fixture_test_support::{FixtureWorker, drain_fixture, run_serially};
    use eidolon_shm_fixture::{Mode, run_with_app_id};
    use smithay::reexports::wayland_server::Display;
    use std::{
        os::unix::net::UnixStream,
        sync::atomic::AtomicBool,
        thread,
        time::{Duration, Instant},
    };

    run_serially(|| {
        let mut display = Display::<ProtocolState>::new().unwrap();
        let mut protocol = ProtocolState::new(&display.handle(), SessionId::new(1).unwrap());
        let nonce_value = rand::random::<u64>();
        let nonce = format!("{nonce_value:016x}");
        let other_nonce = format!("{:016x}", nonce_value ^ 1);
        let first_app_id = format!("io.github.tinmachine.eidolon.foot.t-{nonce}-1");
        for (mode, app_id, expected) in [
            (AppMode::Foot, first_app_id.clone(), (2046, 1498)),
            (
                AppMode::Foot,
                format!("io.github.tinmachine.eidolon.foot.t-{nonce}-2"),
                (1024, 768),
            ),
            (
                AppMode::Foot,
                format!("io.github.tinmachine.eidolon.foot.t-{other_nonce}-1"),
                (1024, 768),
            ),
            (
                AppMode::Foot,
                "org.gnome.TextEditor".to_owned(),
                (1024, 768),
            ),
            (AppMode::FootFixture, first_app_id, (1024, 768)),
        ] {
            protocol.set_termux_terminal_context(mode, &nonce);
            let (server, client) = UnixStream::pair().unwrap();
            protocol.accept(&display.handle(), server).unwrap();
            let stop = Arc::new(AtomicBool::new(false));
            let interrupt = client.try_clone().unwrap();
            let fixture_app_id = app_id.clone();
            let worker = FixtureWorker::spawn(interrupt, stop.clone(), move || {
                let _ = run_with_app_id(client, Mode::Pattern, stop, &fixture_app_id);
            });

            let deadline = Instant::now() + Duration::from_secs(5);
            loop {
                display.dispatch_clients(&mut protocol).unwrap();
                protocol.finish_dispatch(&display.handle());
                display.flush_clients().unwrap();
                if let Some(record) = protocol
                    .toplevels
                    .values()
                    .find(|record| record.life == eidolon_model::window::WindowLife::Mapped)
                {
                    let size = record.surface.current_state().size.unwrap();
                    assert_eq!((size.w, size.h), expected, "{mode:?} {app_id}");
                    break;
                }
                assert!(Instant::now() < deadline, "fixture did not map: {app_id}");
                thread::sleep(Duration::from_millis(1));
            }
            worker.join().unwrap();
            drain_fixture(&mut display, &mut protocol);
        }
    });
}

#[cfg(test)]
mod v3_accept_tests {
    use super::*;
    use std::os::unix::net::UnixStream;

    fn captured_fixture_origin() -> NativeOrigin {
        let fixture: serde_json::Value = serde_json::from_str(include_str!(
            "../../../../scripts/tests/fixtures/linux-desktop-v3-contract.json"
        ))
        .unwrap();
        let raw = fixture["records"]
            .as_array()
            .unwrap()
            .iter()
            .find(|record| record["id"] == "origin")
            .unwrap()["raw"]
            .as_str()
            .unwrap();
        NativeOrigin::parse(raw.as_bytes()).unwrap()
    }

    #[test]
    fn actual_wayland_client_accept_captures_only_v3_origin() {
        let origin = captured_fixture_origin();
        let display = smithay::reexports::wayland_server::Display::<ProtocolState>::new().unwrap();
        let handle = display.handle();
        let mut protocol = ProtocolState::new(&handle, origin.session());
        protocol.bind_v3_origin(&origin).unwrap();
        let (server, _remote) = UnixStream::pair().unwrap();
        let verified = protocol
            .accept_with_origin(&handle, server, &origin)
            .unwrap();
        assert!(verified.get_data::<ClientState>().unwrap().origin.as_ref() == Some(&origin));

        // A v3 display must *reject*, not silently downgrade, an unverified
        // client. v2/Termux use a separately owned protocol/listener.
        let (server, _unverified_v3) = UnixStream::pair().unwrap();
        assert_eq!(
            protocol.accept(&handle, server).err(),
            Some("APP_ORIGIN_UNKNOWN")
        );
        let legacy_display =
            smithay::reexports::wayland_server::Display::<ProtocolState>::new().unwrap();
        let legacy_handle = legacy_display.handle();
        let mut legacy = ProtocolState::new(&legacy_handle, origin.session());
        let (server, _termux) = UnixStream::pair().unwrap();
        let unverified = legacy.accept(&legacy_handle, server).unwrap();
        assert!(
            unverified
                .get_data::<ClientState>()
                .unwrap()
                .origin
                .is_none()
        );
    }

    #[test]
    fn legacy_accept_permanently_prevents_late_v3_origin_binding() {
        let origin = captured_fixture_origin();
        let mut display =
            smithay::reexports::wayland_server::Display::<ProtocolState>::new().unwrap();
        let handle = display.handle();
        let mut protocol = ProtocolState::new(&handle, origin.session());
        let (server, peer) = UnixStream::pair().unwrap();
        let legacy = protocol.accept(&handle, server).unwrap();
        assert_eq!(protocol.bind_v3_origin(&origin), Err("APP_ORIGIN_UNKNOWN"));
        assert!(legacy.get_data::<ClientState>().unwrap().origin.is_none());

        handle
            .backend_handle()
            .kill_client(legacy.id(), DisconnectReason::ConnectionClosed);
        drop(peer);
        display.dispatch_clients(&mut protocol).unwrap();
        protocol.finish_dispatch(&handle);
        let mut clients = 0;
        handle.backend_handle().with_all_clients(|_| clients += 1);
        assert_eq!(clients, 0);
        assert_eq!(protocol.bind_v3_origin(&origin), Err("APP_ORIGIN_UNKNOWN"));

        // The failed upgrade never changes the ordinary v2/Termux accept path.
        let (server, _peer) = UnixStream::pair().unwrap();
        let next = protocol.accept(&handle, server).unwrap();
        assert!(next.get_data::<ClientState>().unwrap().origin.is_none());
    }

    #[test]
    fn sealed_listener_refuses_new_accept_but_keeps_original_capture() {
        let origin = captured_fixture_origin();
        let display = smithay::reexports::wayland_server::Display::<ProtocolState>::new().unwrap();
        let handle = display.handle();
        let mut protocol = ProtocolState::new(&handle, origin.session());
        let (server, _unbound) = UnixStream::pair().unwrap();
        assert_eq!(
            protocol.accept_with_origin(&handle, server, &origin).err(),
            Some("APP_ORIGIN_UNKNOWN")
        );
        protocol.bind_v3_origin(&origin).unwrap();
        let (server, _client) = UnixStream::pair().unwrap();
        let accepted = protocol
            .accept_with_origin(&handle, server, &origin)
            .unwrap();
        protocol.seal_new_roles();
        protocol.seal_new_roles();
        let (late_server, _late_client) = UnixStream::pair().unwrap();
        assert_eq!(
            protocol
                .accept_with_origin(&handle, late_server, &origin)
                .err(),
            Some("STALE")
        );
        assert!(accepted.get_data::<ClientState>().unwrap().origin.as_ref() == Some(&origin));
        let mut never_bound = ProtocolState::new(&handle, origin.session());
        never_bound.seal_new_roles();
        assert_eq!(
            never_bound.bind_v3_origin(&origin),
            Err("APP_ORIGIN_UNKNOWN")
        );
    }

    #[test]
    fn a_second_origin_with_the_same_session_is_not_a_valid_listener_capture() {
        let origin = captured_fixture_origin();
        let mut alternate = origin.record();
        alternate["request"] = serde_json::json!("18");
        let alternate = NativeOrigin::parse(alternate.to_string().as_bytes()).unwrap();
        assert!(alternate != origin);
        assert_eq!(alternate.session(), origin.session());

        let display = smithay::reexports::wayland_server::Display::<ProtocolState>::new().unwrap();
        let handle = display.handle();
        let mut protocol = ProtocolState::new(&handle, origin.session());
        protocol.bind_v3_origin(&origin).unwrap();
        assert_eq!(
            protocol.bind_v3_origin(&alternate),
            Err("APP_ORIGIN_UNKNOWN")
        );
        let (server, _client) = UnixStream::pair().unwrap();
        assert_eq!(
            protocol
                .accept_with_origin(&handle, server, &alternate)
                .err(),
            Some("APP_ORIGIN_UNKNOWN")
        );
        let (server, _client) = UnixStream::pair().unwrap();
        let original = protocol
            .accept_with_origin(&handle, server, &origin)
            .unwrap();
        assert!(original.get_data::<ClientState>().unwrap().origin.as_ref() == Some(&origin));
    }

    #[test]
    fn foreign_session_origin_is_not_assigned_at_accept() {
        let origin = captured_fixture_origin();
        let session = SessionId::new(origin.session().get() + 1).unwrap();
        let display = smithay::reexports::wayland_server::Display::<ProtocolState>::new().unwrap();
        let handle = display.handle();
        let mut protocol = ProtocolState::new(&handle, session);
        assert_eq!(protocol.bind_v3_origin(&origin), Err("APP_ORIGIN_UNKNOWN"));
        let (server, _remote) = UnixStream::pair().unwrap();
        assert!(
            protocol
                .accept_with_origin(&handle, server, &origin)
                .is_err()
        );
    }
    #[test]
    fn real_xdg_toplevel_propagates_captured_origin_through_map_and_destroy() {
        v3_fixture_test_support::run_serially(xdg_lifecycle_case);
    }

    fn xdg_lifecycle_case() {
        xdg_lifecycle(false);
    }

    #[test]
    fn sealed_v3_owner_keeps_observing_real_xdg_destroy() {
        v3_fixture_test_support::run_serially(sealed_xdg_lifecycle_case);
    }

    fn sealed_xdg_lifecycle_case() {
        xdg_lifecycle(true);
    }

    fn xdg_lifecycle(seal_before_destroy: bool) {
        use super::v3_fixture_test_support::FixtureWorker;
        use crate::linux_desktop_v3::WindowHistory;
        use eidolon_model::linux_desktop_v3::presentation::{Life, Role};
        use eidolon_shm_fixture::{FRAMES, Mode};
        use std::{
            sync::{Arc, atomic::AtomicBool, mpsc},
            thread,
            time::{Duration, Instant},
        };

        let origin = captured_fixture_origin();
        let mut display =
            smithay::reexports::wayland_server::Display::<ProtocolState>::new().unwrap();
        let mut protocol = ProtocolState::new(&display.handle(), origin.session());
        protocol.bind_v3_origin(&origin).unwrap();
        let (server, client) = UnixStream::pair().unwrap();
        protocol
            .accept_with_origin(&display.handle(), server, &origin)
            .unwrap();
        let stop = Arc::new(AtomicBool::new(false));
        let (tx, rx) = mpsc::sync_channel(1);
        let fixture_stop = stop.clone();
        let interrupt = client.try_clone().unwrap();
        let worker = FixtureWorker::spawn(interrupt, stop.clone(), move || {
            let outcome = eidolon_shm_fixture::run_with_app_id(
                client,
                Mode::Pattern,
                fixture_stop,
                "mousepad",
            );
            let _ = tx.send(outcome);
        });

        let mut history = WindowHistory::new(origin.clone(), []);
        history.started();
        let mut main = None;
        let mut mapped = false;
        let mut destroyed = false;
        let mut sealed = false;
        let mut completed = None;
        let started = Instant::now();

        while started.elapsed() < Duration::from_secs(24) {
            display.dispatch_clients(&mut protocol).unwrap();
            protocol.finish_dispatch(&display.handle());
            let samples = protocol.v3_owned_samples(&origin).unwrap();
            assert!(
                samples
                    .iter()
                    .all(|sample| sample.origin.as_ref() == Some(&origin))
            );

            if !destroyed {
                let observed = if sealed {
                    history.observe_retirements(&samples)
                } else {
                    history.observe(&samples)
                };
                if main.is_some() && samples.is_empty() {
                    // The actual xdg_toplevel destroy seals the adopted main;
                    // neither a replacement root nor input is admitted.
                    assert_eq!(
                        observed,
                        if sealed {
                            Ok(())
                        } else {
                            Err("APP_WINDOW_UNSUPPORTED")
                        }
                    );
                    destroyed = true;
                    assert!(!history.is_open());
                } else {
                    observed.unwrap();
                    let cut = history.cut().unwrap();
                    if main.is_none()
                        && let Some(found) = cut
                            .windows
                            .iter()
                            .find(|window| window.role == Role::Main && window.life == Life::Mapped)
                            .map(|window| window.window)
                    {
                        // Stand-in for an I4 B1 adoption result: this
                        // protocol test does NOT simulate SDK readiness.
                        history.commit_main(found).unwrap();
                        main = Some(found);
                    }
                    if let Some(id) = main {
                        mapped |= cut
                            .windows
                            .iter()
                            .any(|window| window.window == id && window.life == Life::Mapped);
                    }
                    if seal_before_destroy && mapped && !sealed {
                        history.seal();
                        protocol.seal_new_roles();
                        sealed = true;
                        assert!(history.cut().unwrap().admitted.is_empty());
                    }
                }
            }

            let tick =
                Duration::from_nanos((started.elapsed().as_millis() as u64 + 1) * 16_666_667);
            for window in protocol.windows() {
                protocol.frame_callbacks(window.window, tick, true, true, true);
            }
            display.flush_clients().unwrap();
            match rx.try_recv() {
                Ok(result) => {
                    completed = Some(result);
                    break;
                }
                Err(mpsc::TryRecvError::Empty) => {}
                Err(mpsc::TryRecvError::Disconnected) => break,
            }
            thread::sleep(Duration::from_millis(2));
        }

        let joined = worker.join();
        v3_fixture_test_support::drain_fixture(&mut display, &mut protocol);
        joined.unwrap();
        let report = completed
            .expect("real Wayland lifecycle timed out")
            .unwrap();
        assert_eq!(report.frames, FRAMES);
        assert!(!report.protocol_error);
        assert!(
            mapped && main.is_some(),
            "actual mapped main was never observed"
        );
        if !destroyed {
            display.dispatch_clients(&mut protocol).unwrap();
            protocol.finish_dispatch(&display.handle());
            let samples = protocol.v3_owned_samples(&origin).unwrap();
            if sealed {
                history.observe_retirements(&samples).unwrap();
            } else {
                assert_eq!(history.observe(&samples), Err("APP_WINDOW_UNSUPPORTED"));
            }
            destroyed = true;
        }
        assert!(destroyed);
        assert_eq!(history.pending_retirements(), 1);
        assert_eq!(sealed, seal_before_destroy);
        assert!(protocol.v3_window_retired(&origin, main.unwrap()));
        // Real Destroy is not evidence of SDK retirement, even when the
        // compositor has removed the window record.
        assert!(!history.confirm_retired(main.unwrap(), true, false));
        assert_eq!(history.pending_retirements(), 1);
    }

    #[test]
    fn actual_wayland_app_id_and_title_mutation_cannot_reassign_origin_or_main() {
        v3_fixture_test_support::run_serially(metadata_mutation_case);
    }

    fn metadata_mutation_case() {
        use super::v3_fixture_test_support::FixtureWorker;
        use crate::linux_desktop_v3::WindowHistory;
        use eidolon_model::linux_desktop_v3::presentation::{Life, Role};
        use eidolon_shm_fixture::{FRAMES, Mode};
        use std::{
            sync::{Arc, atomic::AtomicBool, mpsc},
            thread,
            time::{Duration, Instant},
        };

        let origin = captured_fixture_origin();
        let mut display =
            smithay::reexports::wayland_server::Display::<ProtocolState>::new().unwrap();
        let mut protocol = ProtocolState::new(&display.handle(), origin.session());
        protocol.bind_v3_origin(&origin).unwrap();
        let (server, client) = UnixStream::pair().unwrap();
        protocol
            .accept_with_origin(&display.handle(), server, &origin)
            .unwrap();
        let stop = Arc::new(AtomicBool::new(false));
        let fixture_stop = stop.clone();
        let (tx, rx) = mpsc::sync_channel(1);
        let interrupt = client.try_clone().unwrap();
        let worker = FixtureWorker::spawn(interrupt, stop.clone(), move || {
            let outcome = eidolon_shm_fixture::run_with_app_id_mutation(
                client,
                Mode::Pattern,
                fixture_stop,
                "mousepad",
                Some("untrusted.changed.app_id"),
            );
            let _ = tx.send(outcome);
        });

        let mut history = WindowHistory::new(origin.clone(), []);
        history.started();
        let mut main = None;
        let mut rejected_mutation = false;
        let mut completed = None;
        let start = Instant::now();
        while start.elapsed() < Duration::from_secs(24) {
            display.dispatch_clients(&mut protocol).unwrap();
            protocol.finish_dispatch(&display.handle());
            let samples = protocol.v3_samples();
            // Application-controlled title/app_id never create or replace
            // an origin; the accepted ClientState is the identity authority.
            assert!(samples.iter().all(|s| s.origin.as_ref() == Some(&origin)));
            if !rejected_mutation {
                match history.observe(&samples) {
                    Ok(()) => {
                        let cut = history.cut().unwrap();
                        if main.is_none()
                            && let Some(id) = cut
                                .windows
                                .iter()
                                .find(|w| w.role == Role::Main && w.life == Life::Mapped)
                                .map(|w| w.window)
                        {
                            history.commit_main(id).unwrap();
                            main = Some(id);
                        }
                    }
                    Err("APP_WINDOW_UNSUPPORTED") => {
                        assert!(main.is_some());
                        assert!(samples.iter().any(|s| {
                            s.window == main.unwrap()
                                && s.app_id.as_deref() == Some("untrusted.changed.app_id")
                        }));
                        rejected_mutation = true;
                    }
                    Err(error) => panic!("unexpected window history error: {error}"),
                }
            }
            for window in protocol.windows() {
                protocol.frame_callbacks(
                    window.window,
                    Duration::from_millis(start.elapsed().as_millis() as u64 + 1),
                    true,
                    true,
                    true,
                );
            }
            display.flush_clients().unwrap();
            match rx.try_recv() {
                Ok(result) => {
                    completed = Some(result);
                    break;
                }
                Err(mpsc::TryRecvError::Empty) => {}
                Err(mpsc::TryRecvError::Disconnected) => break,
            }
            thread::sleep(Duration::from_millis(2));
        }
        let joined = worker.join();
        v3_fixture_test_support::drain_fixture(&mut display, &mut protocol);
        joined.unwrap();
        let report = completed.expect("real mutation fixture timed out").unwrap();
        assert_eq!(report.frames, FRAMES);
        assert!(!report.protocol_error);
        assert!(rejected_mutation, "app_id mutation did not revoke main");
        assert!(main.is_some());
    }

    #[test]
    fn real_v3_nested_parent_unmap_and_destroy_revoke_descendant_input() {
        v3_fixture_test_support::run_serially(nested_parent_case);
    }

    fn nested_parent_case() {
        use super::v3_fixture_test_support::FixtureWorker;
        use crate::linux_desktop_v3::WindowHistory;
        use eidolon_model::linux_desktop_v3::presentation::{Life, Role};
        use eidolon_shm_fixture::capacity::{ParentControl, ParentStage};
        use std::{
            sync::{Arc, atomic::AtomicBool, mpsc},
            thread,
            time::{Duration, Instant},
        };

        let origin = captured_fixture_origin();
        let mut display =
            smithay::reexports::wayland_server::Display::<ProtocolState>::new().unwrap();
        let mut protocol = ProtocolState::new(&display.handle(), origin.session());
        protocol.bind_v3_origin(&origin).unwrap();
        let (server, client) = UnixStream::pair().unwrap();
        protocol
            .accept_with_origin(&display.handle(), server, &origin)
            .unwrap();
        let stop = Arc::new(AtomicBool::new(false));
        let fixture_stop = stop.clone();
        let (steps_tx, steps_rx) = mpsc::sync_channel(1);
        let (replies_tx, replies_rx) = mpsc::sync_channel(1);
        let (result_tx, result_rx) = mpsc::sync_channel(1);
        let interrupt = client.try_clone().unwrap();
        let worker = FixtureWorker::spawn(interrupt, stop.clone(), move || {
            let result = eidolon_shm_fixture::capacity::run_v3_parent_lifecycle(
                client,
                fixture_stop,
                ParentControl {
                    steps: steps_tx,
                    replies: replies_rx,
                },
            );
            let _ = result_tx.send(result);
        });
        let mut history = WindowHistory::new(origin.clone(), []);
        history.started();
        let mut adopted = false;
        let mut mapped_ids = None;
        let mut stages = Vec::new();
        let mut history_sealed = false;
        let mut result = None;
        let start = Instant::now();
        while start.elapsed() < Duration::from_secs(24) {
            display.dispatch_clients(&mut protocol).unwrap();
            protocol.finish_dispatch(&display.handle());
            let samples = protocol.v3_samples();
            assert!(samples.iter().all(|s| s.origin.as_ref() == Some(&origin)));
            if !history_sealed {
                history.observe(&samples).unwrap();
                if !adopted
                    && let Some(main) = history
                        .cut()
                        .unwrap()
                        .windows
                        .iter()
                        .find(|w| w.role == Role::Main && w.life == Life::Mapped)
                        .map(|w| w.window)
                {
                    history.commit_main(main).unwrap();
                    adopted = true;
                }
            }
            if let Ok(stage) = steps_rx.try_recv() {
                stages.push(stage);
                let cut = history.cut().unwrap();
                match stage {
                    ParentStage::ChainMapped => {
                        assert!(adopted);
                        assert_eq!(cut.admitted.len(), 3);
                        let ids = samples.iter().map(|s| s.window).collect::<Vec<_>>();
                        assert_eq!(ids.len(), 3);
                        mapped_ids = Some(ids);
                    }
                    ParentStage::ParentUnmapped => {
                        assert_eq!(samples.len(), 3);
                        assert_eq!(cut.admitted.len(), 1);
                        assert!(samples.iter().any(|s| s.life == Life::Unmapped));
                        let all = mapped_ids.as_ref().unwrap();
                        assert!(samples.iter().all(|s| all.contains(&s.window)));
                    }
                    ParentStage::ParentRemapped => {
                        assert_eq!(samples.len(), 3);
                        assert!(cut.admitted.len() <= 2);
                        assert!(cut.admitted.contains(&cut.fixed_main.unwrap()));
                        let all = mapped_ids.as_ref().unwrap();
                        assert!(samples.iter().all(|s| all.contains(&s.window)));
                    }
                    ParentStage::ParentDestroyed => {
                        assert_eq!(samples.len(), 2);
                        assert_eq!(history.pending_retirements(), 1);
                        assert_eq!(cut.admitted.len(), 1);
                        history_sealed = true;
                    }
                }
                replies_tx.send(()).unwrap();
            }
            for window in protocol.windows() {
                protocol.frame_callbacks(
                    window.window,
                    Duration::from_millis(start.elapsed().as_millis() as u64 + 1),
                    true,
                    true,
                    true,
                );
            }
            display.flush_clients().unwrap();
            match result_rx.try_recv() {
                Ok(done) => {
                    result = Some(done);
                    break;
                }
                Err(mpsc::TryRecvError::Empty) => {}
                Err(mpsc::TryRecvError::Disconnected) => break,
            }
            thread::sleep(Duration::from_millis(2));
        }
        let joined = worker.join();
        v3_fixture_test_support::drain_fixture(&mut display, &mut protocol);
        joined.unwrap();
        result.expect("real xdg parent fixture timed out").unwrap();
        assert_eq!(stages.len(), 4);
        assert_eq!(history.pending_retirements(), 1);
    }
    #[test]
    fn real_v3_nine_toplevels_reject_tenth_and_hold_slot_until_retired() {
        v3_fixture_test_support::run_serially(nine_toplevels_case);
    }

    fn nine_toplevels_case() {
        use super::v3_fixture_test_support::FixtureWorker;
        use crate::linux_desktop_v3::WindowHistory;
        use eidolon_model::linux_desktop_v3::presentation::{Life, Role};
        use eidolon_shm_fixture::capacity::{Control, Stage};
        use std::{
            sync::{Arc, atomic::AtomicBool, mpsc},
            thread,
            time::{Duration, Instant},
        };

        let origin = captured_fixture_origin();
        let mut display =
            smithay::reexports::wayland_server::Display::<ProtocolState>::new().unwrap();
        let mut protocol = ProtocolState::new(&display.handle(), origin.session());
        protocol.bind_v3_origin(&origin).unwrap();
        let (server, client) = UnixStream::pair().unwrap();
        protocol
            .accept_with_origin(&display.handle(), server, &origin)
            .unwrap();
        let (steps_tx, steps_rx) = mpsc::sync_channel(1);
        let (replies_tx, replies_rx) = mpsc::sync_channel(1);
        let stop = Arc::new(AtomicBool::new(false));
        let fixture_stop = stop.clone();
        let (result_tx, result_rx) = mpsc::sync_channel(1);
        let interrupt = client.try_clone().unwrap();
        let worker = FixtureWorker::spawn(interrupt, stop.clone(), move || {
            let result = eidolon_shm_fixture::capacity::run_v3(
                client,
                9,
                fixture_stop,
                Control {
                    steps: steps_tx,
                    replies: replies_rx,
                },
            );
            let _ = result_tx.send(result);
        });

        let mut history = WindowHistory::new(origin.clone(), []);
        history.started();
        let mut original_last = None;
        let mut stages = Vec::new();
        let mut ended_capacity_stages = false;
        let mut result = None;
        let started = Instant::now();
        while started.elapsed() < Duration::from_secs(26) {
            display.dispatch_clients(&mut protocol).unwrap();
            protocol.finish_dispatch(&display.handle());
            let samples = protocol.v3_samples();
            assert!(samples.iter().all(|s| s.origin.as_ref() == Some(&origin)));
            if !ended_capacity_stages {
                history.observe(&samples).unwrap();
                if history.fixed_main().is_none() {
                    let cut = history.cut().unwrap();
                    if let Some(main) = cut
                        .windows
                        .iter()
                        .find(|w| w.role == Role::Main && w.life == Life::Mapped)
                        .map(|w| w.window)
                    {
                        history.commit_main(main).unwrap();
                    }
                }
            }
            if let Ok(stage) = steps_rx.try_recv() {
                stages.push(stage);
                let cut = history.cut().unwrap();
                match stage {
                    Stage::Full => {
                        assert_eq!(samples.len(), 9);
                        assert_eq!(cut.admitted.len(), 9);
                        original_last = samples.iter().map(|s| s.window).max();
                    }
                    Stage::RejectedCommit => {
                        assert_eq!(samples.len(), 9);
                        assert_eq!(protocol.rejected_toplevel_count(), 1);
                        assert_eq!(cut.admitted.len(), 9);
                    }
                    Stage::RejectedDestroyed | Stage::SurvivorUpdated => {
                        assert_eq!(cut.admitted.len(), 9);
                    }
                    Stage::Vacancy => {
                        assert_eq!(samples.len(), 8);
                        assert_eq!(history.pending_retirements(), 1);
                        assert_eq!(cut.admitted.len(), 8);
                    }
                    Stage::Replacement => {
                        assert_eq!(samples.len(), 9);
                        assert_eq!(history.pending_retirements(), 1);
                        assert_eq!(cut.admitted.len(), 8);
                        let survivor = cut.fixed_main.unwrap();
                        assert!(cut.admitted.contains(&survivor));
                        // This is an explicitly test-supplied double receipt,
                        // NOT evidence from an SDK or a product finalizer.
                        let old = original_last.unwrap();
                        assert!(!history.confirm_retired(old, true, false));
                        assert_eq!(history.cut().unwrap().admitted.len(), 8);
                        assert!(history.confirm_retired(old, true, true));
                        assert_eq!(history.cut().unwrap().admitted.len(), 9);
                        ended_capacity_stages = true;
                    }
                }
                replies_tx.send(()).unwrap();
            }
            for window in protocol.windows() {
                protocol.frame_callbacks(
                    window.window,
                    Duration::from_millis(started.elapsed().as_millis() as u64 + 1),
                    true,
                    true,
                    true,
                );
            }
            display.flush_clients().unwrap();
            match result_rx.try_recv() {
                Ok(done) => {
                    result = Some(done);
                    break;
                }
                Err(mpsc::TryRecvError::Empty) => {}
                Err(mpsc::TryRecvError::Disconnected) => break,
            }
            thread::sleep(Duration::from_millis(2));
        }
        let joined = worker.join();
        v3_fixture_test_support::drain_fixture(&mut display, &mut protocol);
        joined.unwrap();
        let report = result.expect("real capacity fixture timed out").unwrap();
        assert_eq!(stages.len(), 6);
        assert_eq!(report.accepted, 9);
        assert_eq!(report.closed, 1);
        assert!(report.rejected_released);
        assert!(report.survivor_updated);
        assert!(report.replacement_mapped);
    }
}
