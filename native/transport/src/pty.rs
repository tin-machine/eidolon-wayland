//! Interactive PTY on the already authenticated SSH connection.
use russh::{ChannelMsg, ChannelReadHalf, ChannelWriteHalf, client};
use std::time::Duration;
use tokio::sync::mpsc;
use tokio::time::timeout;
use tokio_util::sync::CancellationToken;

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub struct Size {
    pub cols: u32,
    pub rows: u32,
    pub width: u32,
    pub height: u32,
}

impl Size {
    pub fn valid(self) -> bool {
        (2..=683).contains(&self.cols)
            && (1..=256).contains(&self.rows)
            && (1..=8192).contains(&self.width)
            && (1..=8192).contains(&self.height)
    }
}

enum Input {
    Bytes(Vec<u8>),
    Resize(Size),
}

/// Stable, non-sensitive outcomes shared with the Android status display.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum Failure {
    ChannelOpenFailed,
    ChannelRejected,
    OpenTimeout,
    SetupTimeout,
    PtyRejected,
    ShellRejected,
    TransportClosed,
    MissingExitStatus,
    ExitSignal,
    ChannelFailure,
    WriteFailed,
}

impl Failure {
    pub fn code(self) -> &'static str {
        match self {
            Self::ChannelOpenFailed => "channel_open_failed",
            Self::ChannelRejected => "channel_rejected",
            Self::OpenTimeout => "channel_open_timeout",
            Self::SetupTimeout => "setup_timeout",
            Self::PtyRejected => "pty_rejected",
            Self::ShellRejected => "shell_rejected",
            Self::TransportClosed => "disconnected",
            Self::MissingExitStatus => "missing_exit_status",
            Self::ExitSignal => "exit_signal",
            Self::ChannelFailure => "channel_failure",
            Self::WriteFailed => "write_failed",
        }
    }
}

pub enum Event {
    Ready,
    Output(Vec<u8>),
    Exit(u32),
    Failed(Failure),
}

pub struct Pty {
    tx: mpsc::Sender<Input>,
    events: mpsc::Receiver<Event>,
    cancel: CancellationToken,
}

impl Drop for Pty {
    fn drop(&mut self) {
        self.cancel.cancel();
    }
}

impl Pty {
    pub fn input_closed(&self) -> bool {
        self.tx.is_closed()
    }
    pub fn read(&mut self) -> Result<Option<Event>, std::io::Error> {
        match self.events.try_recv() {
            Ok(event) => Ok(Some(event)),
            Err(mpsc::error::TryRecvError::Empty) => Ok(None),
            Err(mpsc::error::TryRecvError::Disconnected) => {
                Err(std::io::ErrorKind::UnexpectedEof.into())
            }
        }
    }
    pub fn write(&self, bytes: &[u8]) -> bool {
        !bytes.is_empty()
            && bytes.len() <= 4096
            && self.tx.try_send(Input::Bytes(bytes.to_vec())).is_ok()
    }
    pub fn resize(&self, size: Size) -> bool {
        size.valid() && self.tx.try_send(Input::Resize(size)).is_ok()
    }
}

#[derive(Clone)]
pub struct Endpoint {
    requests: mpsc::Sender<Request>,
    session: CancellationToken,
}
pub(crate) struct Request {
    size: Size,
    rx: mpsc::Receiver<Input>,
    events: mpsc::Sender<Event>,
    cancel: CancellationToken,
}

impl Endpoint {
    pub(crate) fn channel(session: &CancellationToken) -> (Self, mpsc::Receiver<Request>) {
        let (requests, rx) = mpsc::channel(1);
        (
            Self {
                requests,
                session: session.clone(),
            },
            rx,
        )
    }
    pub fn open(&self, size: Size) -> Option<Pty> {
        if !size.valid() || self.session.is_cancelled() {
            return None;
        }
        let (tx, rx) = mpsc::channel(32);
        let (events, output) = mpsc::channel(8);
        let cancel = self.session.child_token();
        self.requests
            .try_send(Request {
                size,
                rx,
                events,
                cancel: cancel.clone(),
            })
            .ok()?;
        Some(Pty {
            tx,
            events: output,
            cancel,
        })
    }
}

async fn acknowledged(
    channel: &mut ChannelReadHalf,
    events: &mpsc::Sender<Event>,
    rejection: Failure,
) -> Result<(), Failure> {
    loop {
        match channel.wait().await {
            Some(ChannelMsg::Success) => return Ok(()),
            Some(ChannelMsg::WindowAdjusted { .. } | ChannelMsg::Open { .. }) => {}
            Some(ChannelMsg::Data { data } | ChannelMsg::ExtendedData { data, .. }) => {
                events
                    .send(Event::Output(data.to_vec()))
                    .await
                    .map_err(|_| Failure::TransportClosed)?;
            }
            Some(ChannelMsg::Failure) => return Err(rejection),
            None | Some(ChannelMsg::Close | ChannelMsg::Eof) => {
                return Err(Failure::TransportClosed);
            }
            _ => return Err(Failure::ChannelFailure),
        }
    }
}

pub(crate) async fn serve<H: client::Handler>(
    client: &client::Handle<H>,
    requests: &mut mpsc::Receiver<Request>,
) {
    while let Some(request) = requests.recv().await {
        start(client, request).await;
    }
    std::future::pending().await
}

pub(crate) async fn start<H: client::Handler>(client: &client::Handle<H>, request: Request) {
    let channel = tokio::select! {
        _ = request.cancel.cancelled() => return,
        opened = timeout(Duration::from_secs(4), client.channel_open_session()) => opened,
    };
    let channel = channel
        .map_err(|_| Failure::OpenTimeout)
        .and_then(|opened| {
            opened.map_err(|error| match error {
                russh::Error::ChannelOpenFailure(_) => Failure::ChannelRejected,
                russh::Error::Disconnect => Failure::TransportClosed,
                _ => Failure::ChannelOpenFailed,
            })
        });
    let channel = match channel {
        Ok(channel) => channel,
        Err(reason) => {
            let _ = request.events.try_send(Event::Failed(reason));
            return;
        }
    };
    tokio::spawn(async move {
        let Request {
            size,
            rx,
            events,
            cancel,
        } = request;
        let (mut reader, writer) = channel.split();
        let result = tokio::select! {
            _ = cancel.cancelled() => Ok(()),
            result = run(&mut reader, &writer, size, rx, &events) => result,
        };
        let _ = timeout(Duration::from_secs(2), writer.close()).await;
        if let Err(reason) = result {
            tokio::select! { _ = cancel.cancelled() => (), _ = events.send(Event::Failed(reason)) => () }
        }
    });
}

async fn run(
    reader: &mut ChannelReadHalf,
    writer: &ChannelWriteHalf<client::Msg>,
    size: Size,
    mut input: mpsc::Receiver<Input>,
    events: &mpsc::Sender<Event>,
) -> Result<(), Failure> {
    timeout(Duration::from_secs(5), async {
        writer
            .request_pty(
                true,
                "xterm-256color",
                size.cols,
                size.rows,
                size.width,
                size.height,
                &[],
            )
            .await
            .map_err(|_| Failure::TransportClosed)?;
        acknowledged(reader, events, Failure::PtyRejected).await?;
        writer
            .request_shell(true)
            .await
            .map_err(|_| Failure::TransportClosed)?;
        acknowledged(reader, events, Failure::ShellRejected).await
    })
    .await
    .map_err(|_| Failure::SetupTimeout)??;
    events
        .send(Event::Ready)
        .await
        .map_err(|_| Failure::TransportClosed)?;
    let receive = async {
        let mut exited = false;
        while let Some(message) = reader.wait().await {
            match message {
                ChannelMsg::Data { data } | ChannelMsg::ExtendedData { data, .. } => {
                    events
                        .send(Event::Output(data.to_vec()))
                        .await
                        .map_err(|_| Failure::TransportClosed)?;
                }
                ChannelMsg::ExitStatus { exit_status } => {
                    exited = true;
                    events
                        .send(Event::Exit(exit_status))
                        .await
                        .map_err(|_| Failure::TransportClosed)?;
                }
                ChannelMsg::ExitSignal { .. } => return Err(Failure::ExitSignal),
                ChannelMsg::Failure => return Err(Failure::ChannelFailure),
                ChannelMsg::Close => break,
                _ => {}
            }
        }
        if exited {
            Ok(())
        } else {
            Err(Failure::MissingExitStatus)
        }
    };
    let transmit = async {
        while let Some(command) = input.recv().await {
            match command {
                Input::Bytes(bytes) => writer.data_bytes(bytes).await,
                Input::Resize(s) => {
                    writer
                        .window_change(s.cols, s.rows, s.width, s.height)
                        .await
                }
            }
            .map_err(|_| Failure::WriteFailed)?;
        }
        Ok(())
    };
    tokio::select! { result = receive => result, result = transmit => result }
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::forward::openssh::OpenSsh;

    async fn open_test_pty(ssh: &OpenSsh) -> Pty {
        let cancel = CancellationToken::new();
        let (endpoint, mut requests) = Endpoint::channel(&cancel);
        let pty = endpoint
            .open(Size {
                cols: 80,
                rows: 24,
                width: 800,
                height: 480,
            })
            .unwrap();
        start(&ssh.client, requests.recv().await.unwrap()).await;
        pty
    }

    async fn first_failure(mut pty: Pty) -> Failure {
        timeout(Duration::from_secs(10), async {
            while let Some(event) = pty.events.recv().await {
                match event {
                    Event::Failed(reason) => return reason,
                    Event::Exit(code) => panic!("unexpected shell exit {code}"),
                    _ => {}
                }
            }
            panic!("missing PTY failure")
        })
        .await
        .unwrap()
    }

    #[tokio::test]
    async fn reports_pty_refusal_before_shell_start() {
        use std::io::Write;
        let ssh = OpenSsh::with_forced_command(|dir| {
            let mut config = std::fs::OpenOptions::new()
                .append(true)
                .open(dir.join("config"))
                .unwrap();
            writeln!(config, "PermitTTY no").unwrap();
            None
        })
        .await;
        assert_eq!(
            first_failure(open_test_pty(&ssh).await).await,
            Failure::PtyRejected
        );
    }

    #[tokio::test]
    async fn reports_shell_killed_by_signal_without_normal_exit() {
        let ssh = OpenSsh::with_forced_command(|dir| {
            let script = dir.join("test-shell");
            std::fs::write(&script, "kill -TERM $$\n").unwrap();
            Some(format!("exec /bin/sh {}", script.display()))
        })
        .await;
        assert_eq!(
            first_failure(open_test_pty(&ssh).await).await,
            Failure::ExitSignal
        );
    }

    #[tokio::test]
    async fn reports_lost_connection_before_exit_status() {
        let ssh = OpenSsh::with_forced_command(|_| Some("exec /bin/cat".into())).await;
        let mut pty = open_test_pty(&ssh).await;
        timeout(Duration::from_secs(8), async {
            loop {
                match pty.events.recv().await {
                    Some(Event::Ready) => break,
                    Some(Event::Output(_)) => continue,
                    _ => panic!("shell did not become ready"),
                }
            }
        })
        .await
        .unwrap();
        ssh.client
            .disconnect(russh::Disconnect::ByApplication, "test complete", "en")
            .await
            .unwrap();
        assert_eq!(first_failure(pty).await, Failure::MissingExitStatus);
    }

    #[tokio::test]
    async fn real_pty_delivers_ordered_input_resize_and_exit() {
        let ssh = OpenSsh::with_forced_command(|dir| {
            let script = dir.join("test-shell");
            std::fs::write(
                &script,
                r#"stty -echo
printf 'initial='; stty size
IFS= read -r line
printf 'received=%s;resized=' "$line"; stty size
exit 7
"#,
            )
            .unwrap();
            Some(format!("exec /bin/sh {}", script.display()))
        })
        .await;
        let cancel = CancellationToken::new();
        let (endpoint, mut requests) = Endpoint::channel(&cancel);
        let size = Size {
            cols: 80,
            rows: 24,
            width: 800,
            height: 480,
        };
        assert!(endpoint.open(Size { cols: 0, ..size }).is_none());
        let mut pty = endpoint.open(size).unwrap();
        start(&ssh.client, requests.recv().await.unwrap()).await;
        let mut output = String::new();
        let mut sent = false;
        let mut exit = None;
        timeout(Duration::from_secs(8), async {
            while let Some(event) = pty.events.recv().await {
                match event {
                    Event::Ready => {}
                    Event::Output(bytes) => {
                        output.push_str(std::str::from_utf8(&bytes).unwrap());
                        if !sent && output.contains("24 80") {
                            assert!(pty.resize(Size {
                                cols: 101,
                                rows: 31,
                                ..size
                            }));
                            assert!(pty.write(b"terminal\n"));
                            sent = true;
                        }
                    }
                    Event::Failed(reason) => panic!("unexpected PTY failure: {reason:?}"),
                    Event::Exit(code) => exit = Some(code),
                }
            }
        })
        .await
        .unwrap();
        assert!(
            sent,
            "initial PTY dimensions missing, exit={exit:?}, bytes={}",
            output.len()
        );
        assert!(
            output.contains("received=terminal;resized=31 101"),
            "missing resized echo, received={}, resized={}, exit={exit:?}",
            output.contains("received=terminal"),
            output.contains("31 101")
        );
        assert_eq!(exit, Some(7));
        cancel.cancel();
        assert!(endpoint.open(size).is_none());
    }
}
