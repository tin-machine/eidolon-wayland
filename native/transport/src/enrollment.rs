//! Short-lived SSH client for an explicitly selected Linux endpoint.
use crate::{credentials, host_key};
use russh::{
    ChannelMsg, client,
    keys::{Algorithm, PrivateKeyWithHashAlg, PublicKey, PublicKeyOrCertificate},
};
use serde::Deserialize;
use serde_json::{Value, json};
use std::{
    net::Ipv4Addr,
    sync::{Arc, Mutex},
    time::Duration,
};

#[derive(Deserialize)]
#[serde(tag = "action", rename_all = "snake_case", deny_unknown_fields)]
enum Action {
    Discover,
    Install {
        pin: String,
        public_key: String,
    },
    Verify {
        pin: String,
        path: String,
    },
    Reconcile {
        pin: String,
        files: std::path::PathBuf,
        storage: eidolon_model::linux_desktop_v3::ProfileStorageId,
        records: Vec<crate::linux_desktop::systemd::removal::RecordLocation>,
    },
}
#[derive(Deserialize)]
struct Request {
    host: Ipv4Addr,
    port: u16,
    username: String,
    #[serde(flatten)]
    action: Action,
}

struct Peer {
    pin: Option<PublicKey>,
    observed: Arc<Mutex<Option<PublicKey>>>,
}
impl client::Handler for Peer {
    type Error = russh::Error;
    async fn check_server_key(
        &mut self,
        key: &PublicKeyOrCertificate,
    ) -> Result<bool, Self::Error> {
        if key.certificate().is_some() || key.public_key().algorithm() != Algorithm::Ed25519 {
            return Ok(false);
        }
        let public = key.public_key();
        *self.observed.lock().unwrap() = Some(PublicKey::new(public.key_data().clone(), ""));
        Ok(self
            .pin
            .as_ref()
            .is_some_and(|pin| pin.key_data() == public.key_data()))
    }
}

// Never replace an existing authorization or strip options from an existing key.
// flock serializes Eidolon's writers without renaming the user's authorized_keys.
const INSTALL: &str = r#"set -eu
umask 077
IFS= read -r pub
dir="$HOME/.ssh"
f="$dir/authorized_keys"
mkdir -p -- "$dir"
(
flock -x -w 5 9
[ ! -L "$f" ] && { [ ! -e "$f" ] || [ -f "$f" ]; } || exit 1
[ -e "$f" ] || : > "$f"
[ -r "$f" ]
if awk -v blob="${pub#* }" '/^[[:space:]]*#/ {next} { for (i=1;i<NF;i++) if ($i=="ssh-ed25519" && $(i+1)==blob) seen=1 } END {exit !seen}' "$f"; then exit 0; else [ "$?" -eq 1 ] || exit 1; fi
printf '\n%s\n' "$pub" >> "$f"
) 9<"$dir""#;

const WAYPIPE: &str = r#"set -eu
IFS= read -r p
if [ -z "$p" ]; then p=$(command -v waypipe); fi
case "$p" in /*) ;; *) exit 1;; esac
[ -f "$p" ] && [ -x "$p" ]
sum=$(sha256sum < "$p")
printf '%s\n%s\n' "$p" "${sum%% *}""#;

async fn command(
    ssh: &client::Handle<Peer>,
    script: &'static str,
    input: &str,
) -> Result<String, &'static str> {
    let mut channel = ssh.channel_open_session().await.map_err(|_| "SSH_IO")?;
    let command = format!("/bin/sh -c '{}'", script.replace('\'', "'\\''"));
    channel.exec(true, command).await.map_err(|_| "SSH_IO")?;
    channel
        .data(format!("{input}\n").as_bytes())
        .await
        .map_err(|_| "SSH_IO")?;
    channel.eof().await.map_err(|_| "SSH_IO")?;
    let mut output = Vec::new();
    let mut status = None;
    while let Some(msg) = channel.wait().await {
        match msg {
            ChannelMsg::Data { data } if output.len() + data.len() <= 2048 => {
                output.extend_from_slice(&data)
            }
            ChannelMsg::Data { .. } | ChannelMsg::Failure | ChannelMsg::ExitSignal { .. } => {
                return Err("REMOTE_FAILED");
            }
            ChannelMsg::ExitStatus { exit_status } => status = Some(exit_status),
            ChannelMsg::Close => break,
            _ => {}
        }
    }
    if status != Some(0) {
        return Err("REMOTE_FAILED");
    }
    String::from_utf8(output).map_err(|_| "REMOTE_FAILED")
}

async fn run(req: Request, secret: &[u8]) -> Result<Value, &'static str> {
    if req.port == 0
        || req.username.is_empty()
        || req.username.len() > 64
        || !req
            .username
            .bytes()
            .all(|b| b.is_ascii_alphanumeric() || matches!(b, b'_' | b'-'))
    {
        return Err("INVALID");
    }
    let pin = match &req.action {
        Action::Discover => None,
        Action::Install { pin, .. }
        | Action::Verify { pin, .. }
        | Action::Reconcile { pin, .. } => Some(host_key::parse_key(pin).map_err(|_| "INVALID")?),
    };
    let mut config = crate::session::ssh_config();
    config.preferred.key = vec![Algorithm::Ed25519].into();
    let observed = Arc::new(Mutex::new(None));
    let peer = Peer {
        pin,
        observed: observed.clone(),
    };
    let socket = std::net::SocketAddrV4::new(req.host, req.port);
    let connection = client::connect(Arc::new(config), socket, peer).await;
    let seen = observed.lock().unwrap().take();
    if matches!(req.action, Action::Discover) {
        let key = seen
            .ok_or("UNREACHABLE")?
            .to_openssh()
            .map_err(|_| "INVALID")?;
        return Ok(json!({"code":"OK","host_key":key}));
    }
    let mut ssh = connection.map_err(|_| {
        if seen.is_some() {
            "PIN_CHANGED"
        } else {
            "UNREACHABLE"
        }
    })?;
    if matches!(req.action, Action::Verify { .. } | Action::Reconcile { .. }) {
        let key = credentials::decode(secret).map_err(|_| "INVALID")?;
        let identity = PrivateKeyWithHashAlg::new(Arc::new(key), None);
        if !ssh
            .authenticate_publickey(&req.username, identity)
            .await
            .map_err(|_| "SSH_IO")?
            .success()
        {
            return Err("KEY_REJECTED");
        }
    }
    match req.action {
        Action::Install { public_key, .. } => {
            let key = host_key::parse_key(&public_key).map_err(|_| "INVALID")?;
            let line = PublicKey::new(key.key_data().clone(), "")
                .to_openssh()
                .map_err(|_| "INVALID")?;
            let password = std::str::from_utf8(secret).map_err(|_| "INVALID")?;
            if password.is_empty() || password.len() > 1024 {
                return Err("INVALID");
            }
            if !ssh
                .authenticate_password(req.username, password)
                .await
                .map_err(|_| "SSH_IO")?
                .success()
            {
                return Err("PASSWORD_REJECTED");
            }
            command(&ssh, INSTALL, &line)
                .await
                .map_err(|_| "INSTALL_FAILED")?;
            Ok(json!({"code":"OK"}))
        }
        Action::Verify { path, .. } => {
            if path.len() > 1024
                || (!path.is_empty() && !path.starts_with('/'))
                || path.chars().any(char::is_control)
            {
                return Err("INVALID");
            }
            let Ok(output) = command(&ssh, WAYPIPE, &path).await else {
                return Ok(json!({"code":"WAYPIPE"}));
            };
            let mut lines = output.lines();
            match (lines.next(), lines.next(), lines.next()) {
                (Some(p), Some(sum), None)
                    if p.starts_with('/')
                        && !p.chars().any(char::is_control)
                        && sum.len() == 64
                        && sum.bytes().all(|b| b.is_ascii_hexdigit()) =>
                {
                    Ok(json!({"code":"OK","path":p,"sha256":sum}))
                }
                _ => Ok(json!({"code":"WAYPIPE"})),
            }
        }
        Action::Reconcile {
            pin,
            files,
            storage,
            records,
        } => {
            let identity = command(
                &ssh,
                "set -eu; IFS= read -r unused; id -u; cat /proc/sys/kernel/random/boot_id",
                "",
            )
            .await?;
            crate::linux_desktop::systemd::removal::reconcile(
                &ssh,
                &identity,
                &pin,
                &req.username,
                &files,
                &storage,
                records,
            )
            .await?;
            Ok(json!({"code":"OK"}))
        }
        Action::Discover => unreachable!(),
    }
}

pub fn execute(request: &str, secret: &[u8], runtimes_stopped: bool) -> Value {
    let Ok(req) = serde_json::from_str::<Request>(request) else {
        return json!({"code":"INVALID"});
    };
    if matches!(req.action, Action::Reconcile { .. }) && !runtimes_stopped {
        return json!({"code":"LOCAL_BUSY"});
    }
    let Ok(runtime) = tokio::runtime::Builder::new_current_thread()
        .enable_all()
        .build()
    else {
        return json!({"code":"SSH_IO"});
    };
    runtime
        .block_on(async {
            tokio::time::timeout(Duration::from_secs(18), run(req, secret))
                .await
                .unwrap_or(Err("TIMEOUT"))
        })
        .unwrap_or_else(|code| json!({"code":code}))
}

#[cfg(test)]
mod tests {
    use super::*;
    use russh::{
        keys::PrivateKey,
        server::{self, Server as _},
    };
    use std::sync::atomic::{AtomicUsize, Ordering};

    #[derive(Clone, Default)]
    struct CountAuth(Arc<AtomicUsize>);
    impl server::Server for CountAuth {
        type Handler = Self;
        fn new_client(&mut self, _: Option<std::net::SocketAddr>) -> Self {
            self.clone()
        }
        fn handle_session_error(&mut self, _: russh::Error) {}
    }
    impl server::Handler for CountAuth {
        type Error = russh::Error;
        async fn auth_password(&mut self, _: &str, _: &str) -> Result<server::Auth, russh::Error> {
            self.0.fetch_add(1, Ordering::SeqCst);
            Ok(server::Auth::reject())
        }
    }

    #[tokio::test]
    async fn discovery_and_pin_mismatch_send_no_password() {
        let listener = tokio::net::TcpListener::bind((Ipv4Addr::LOCALHOST, 0))
            .await
            .unwrap();
        let port = listener.local_addr().unwrap().port();
        let host = PrivateKey::random(&mut rand::rng(), Algorithm::Ed25519).unwrap();
        let pin = host.public_key().to_openssh().unwrap();
        let mut server = CountAuth::default();
        let attempts = server.0.clone();
        let task = tokio::spawn(async move {
            let config = server::Config {
                keys: vec![host],
                auth_rejection_time: Duration::ZERO,
                ..Default::default()
            };
            let _ = server.run_on_socket(Arc::new(config), &listener).await;
        });
        let req = |action| Request {
            host: Ipv4Addr::LOCALHOST,
            port,
            username: "fixture".into(),
            action,
        };
        assert_eq!(
            run(req(Action::Discover), &[]).await.unwrap()["host_key"],
            pin
        );
        let candidate = credentials::public_key(&credentials::generate().unwrap()).unwrap();
        let install = |pin| {
            req(Action::Install {
                pin,
                public_key: candidate.clone(),
            })
        };
        assert_eq!(
            run(install(candidate.clone()), b"fixture").await,
            Err("PIN_CHANGED")
        );
        assert_eq!(attempts.load(Ordering::SeqCst), 0);
        assert_eq!(
            run(install(pin), b"fixture").await,
            Err("PASSWORD_REJECTED")
        );
        assert_eq!(attempts.load(Ordering::SeqCst), 1);
        task.abort();
    }

    #[test]
    fn repeat_registration_preserves_existing_keys_and_restrictions() {
        use std::{
            fs,
            io::Write,
            process::{Command, Stdio},
        };
        let dir = std::env::temp_dir().join(format!(
            "eidolon-key-registration-{:016x}",
            rand::random::<u64>()
        ));
        fs::create_dir(&dir).unwrap();
        let ssh = dir.join(".ssh");
        fs::create_dir(&ssh).unwrap();
        let file = ssh.join("authorized_keys");
        let key = credentials::public_key(&credentials::generate().unwrap()).unwrap();
        let second = credentials::public_key(&credentials::generate().unwrap()).unwrap();
        let restricted = format!("# {second} previously disabled\nrestrict {key} workstation");
        fs::write(&file, &restricted).unwrap();
        let install = |public: &str| {
            let mut child = Command::new("/bin/sh")
                .args(["-c", INSTALL])
                .env("HOME", &dir)
                .stdin(Stdio::piped())
                .spawn()
                .unwrap();
            writeln!(child.stdin.take().unwrap(), "{public}").unwrap();
            assert!(child.wait().unwrap().success());
        };
        install(&key);
        assert_eq!(fs::read_to_string(&file).unwrap(), restricted);
        install(&second);
        install(&second);
        assert_eq!(
            fs::read_to_string(&file).unwrap(),
            format!("{restricted}\n{second}\n")
        );
        fs::remove_dir_all(dir).unwrap();
    }
}
