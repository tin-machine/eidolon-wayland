//! Interactive PTY on the already authenticated Termux connection.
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

pub enum Event {
    Ready,
    Output(Vec<u8>),
    Exit(u32),
    Failed,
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
) -> Result<(), ()> {
    loop {
        match channel.wait().await {
            Some(ChannelMsg::Success) => return Ok(()),
            Some(ChannelMsg::WindowAdjusted { .. } | ChannelMsg::Open { .. }) => {}
            Some(ChannelMsg::Data { data } | ChannelMsg::ExtendedData { data, .. }) => {
                events
                    .send(Event::Output(data.to_vec()))
                    .await
                    .map_err(|_| ())?;
            }
            _ => return Err(()),
        }
    }
}

pub(crate) async fn start<H: client::Handler>(client: &client::Handle<H>, request: Request) {
    let channel = tokio::select! {
        _ = request.cancel.cancelled() => return,
        opened = timeout(Duration::from_secs(4), client.channel_open_session()) => opened,
    };
    let Ok(Ok(channel)) = channel else {
        let _ = request.events.try_send(Event::Failed);
        return;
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
        if result.is_err() {
            tokio::select! { _ = cancel.cancelled() => (), _ = events.send(Event::Failed) => () }
        }
    });
}

async fn run(
    reader: &mut ChannelReadHalf,
    writer: &ChannelWriteHalf<client::Msg>,
    size: Size,
    mut input: mpsc::Receiver<Input>,
    events: &mpsc::Sender<Event>,
) -> Result<(), ()> {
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
            .map_err(|_| ())?;
        acknowledged(reader, events).await?;
        writer.request_shell(true).await.map_err(|_| ())?;
        acknowledged(reader, events).await
    })
    .await
    .map_err(|_| ())??;
    events.send(Event::Ready).await.map_err(|_| ())?;
    let receive = async {
        while let Some(message) = reader.wait().await {
            match message {
                ChannelMsg::Data { data } | ChannelMsg::ExtendedData { data, .. } => {
                    events
                        .send(Event::Output(data.to_vec()))
                        .await
                        .map_err(|_| ())?;
                }
                ChannelMsg::ExitStatus { exit_status } => {
                    events
                        .send(Event::Exit(exit_status))
                        .await
                        .map_err(|_| ())?;
                }
                ChannelMsg::ExitSignal { .. } | ChannelMsg::Failure => return Err(()),
                _ => {}
            }
        }
        Ok(())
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
            .map_err(|_| ())?;
        }
        Ok(())
    };
    tokio::select! { result = receive => result, result = transmit => result }
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::forward::openssh::OpenSsh;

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
                    Event::Failed => panic!("PTY requests rejected"),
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
