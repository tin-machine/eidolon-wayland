//! One SSH exec channel to the paired Termux IME. Dropping its lease closes both streams.
use russh::client;
use std::{io::ErrorKind, os::unix::net::UnixStream as Socket, path::PathBuf, time::Duration};
use tokio::{
    net::UnixStream,
    sync::mpsc,
    time::{sleep, timeout},
};
use tokio_util::sync::CancellationToken;

const RELAY: &str =
    "exec \"$HOME/.local/share/eidolon-ime-native/d55a051/stage/bin/eidolon-ime-relay\"";

const TERMINAL: &str =
    "exec \"$HOME/.local/share/eidolon-ime-native/d55a051/stage/bin/eidolon-ime\" --terminal";

enum Frontend {
    Wayland(PathBuf),
    Terminal(Socket),
}

#[derive(Clone)]
pub struct Endpoint {
    requests: mpsc::Sender<Request>,
    session: CancellationToken,
}

pub struct Lease(CancellationToken);
impl Lease {
    pub fn finished(&self) -> bool {
        self.0.is_cancelled()
    }
}
impl Drop for Lease {
    fn drop(&mut self) {
        self.0.cancel();
    }
}
pub(crate) struct Request {
    frontend: Frontend,
    cancel: CancellationToken,
}
impl Drop for Request {
    fn drop(&mut self) {
        self.cancel.cancel();
    }
}
impl Endpoint {
    pub(crate) fn channel(session: &CancellationToken) -> (Self, mpsc::Receiver<Request>) {
        let (requests, rx) = mpsc::channel(1);
        (
            Self {
                requests,
                session: session.child_token(),
            },
            rx,
        )
    }
    pub fn ready(&self) -> bool {
        !self.requests.is_closed() && !self.session.is_cancelled()
    }
    pub fn same_connection(&self, other: &Self) -> bool {
        self.requests.same_channel(&other.requests)
    }
    /// The panel owns the other end. Closing it terminates this SSH exec channel.
    pub fn terminal(&self) -> Option<Socket> {
        if !self.ready() {
            return None;
        }
        let (panel, remote) = Socket::pair().ok()?;
        remote.set_nonblocking(true).ok()?;
        self.requests
            .try_send(Request {
                frontend: Frontend::Terminal(remote),
                cancel: self.session.child_token(),
            })
            .ok()?;
        Some(panel)
    }
    pub fn attach(&self, local: PathBuf) -> Result<Lease, &'static str> {
        if !self.ready() {
            return Err("NOT_READY");
        }
        let cancel = self.session.child_token();
        self.requests
            .try_send(Request {
                frontend: Frontend::Wayland(local),
                cancel: cancel.clone(),
            })
            .map_err(|_| "NOT_READY")?;
        Ok(Lease(cancel))
    }
}

pub(crate) async fn start<H: client::Handler>(client: &client::Handle<H>, request: Request) {
    // Once opened, the SSH channel owns everything needed by the transfer.
    let Ok(Ok(channel)) = (tokio::select! {
        _ = request.cancel.cancelled() => return,
        result = timeout(Duration::from_secs(4), client.channel_open_session()) => result,
    }) else {
        return;
    };
    tokio::spawn(async move {
        let run = async {
            let setup = async {
                let (local, command) = match &request.frontend {
                    Frontend::Terminal(socket) => (
                        UnixStream::from_std(socket.try_clone().ok()?).ok()?,
                        TERMINAL,
                    ),
                    Frontend::Wayland(path) => (
                        loop {
                            match UnixStream::connect(path).await {
                                Err(e)
                                    if matches!(
                                        e.kind(),
                                        ErrorKind::NotFound | ErrorKind::ConnectionRefused
                                    ) =>
                                {
                                    sleep(Duration::from_millis(20)).await
                                }
                                other => break other.ok()?,
                            }
                        },
                        RELAY,
                    ),
                };
                channel.exec(true, command).await.ok()?;
                Some((local, channel.into_stream()))
            };
            if let Ok(Some((mut local, mut remote))) = timeout(Duration::from_secs(4), setup).await
            {
                if matches!(request.frontend, Frontend::Terminal(_)) {
                    let (mut lr, mut lw) = local.split();
                    let (mut rr, mut rw) = tokio::io::split(remote);
                    tokio::select! {
                        _ = tokio::io::copy(&mut lr, &mut rw) => (),
                        _ = tokio::io::copy(&mut rr, &mut lw) => (),
                    }
                } else {
                    let _ = tokio::io::copy_bidirectional(&mut local, &mut remote).await;
                }
            }
        };
        tokio::select! { _ = request.cancel.cancelled() => (), _ = run => () }
    });
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn terminal_context_uses_its_own_stream_and_closes_with_the_panel() {
        use std::io::{Read, Write};
        let session = CancellationToken::new();
        let (ep, mut requests) = Endpoint::channel(&session);
        let mut panel = ep.terminal().unwrap();
        let request = requests.try_recv().unwrap();
        let Frontend::Terminal(remote) = &request.frontend else {
            panic!("expected terminal stream");
        };
        let mut remote = remote;
        panel.write_all(b"abc").unwrap();
        let mut received = [0; 3];
        remote.read_exact(&mut received).unwrap();
        assert_eq!(&received, b"abc");
        drop(panel);
        assert_eq!(remote.read(&mut received).unwrap(), 0);
        session.cancel();
        assert!(request.cancel.is_cancelled());
        assert!(ep.terminal().is_none());
    }

    #[test]
    fn one_queued_request_per_connection_and_both_owners_can_cancel() {
        let session = CancellationToken::new();
        let (ep, mut rx) = Endpoint::channel(&session);
        let (other, _other_rx) = Endpoint::channel(&CancellationToken::new());
        assert!(ep.same_connection(&ep.clone()));
        assert!(!ep.same_connection(&other));
        let lease = ep.attach("first".into()).unwrap();
        assert!(ep.attach("queued".into()).is_err());
        let request = rx.try_recv().unwrap();
        drop(lease);
        assert!(request.cancel.is_cancelled());
        let lease = ep.attach("second".into()).unwrap();
        drop(rx.try_recv().unwrap());
        assert!(lease.finished());
        let lease = ep.attach("third".into()).unwrap();
        session.cancel();
        assert!(lease.finished());
        assert!(!ep.ready());
        assert!(ep.attach("stale".into()).is_err());
        drop(rx);
    }
}
