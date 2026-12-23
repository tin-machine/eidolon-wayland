use super::test_support::*;
use super::*;
#[cfg(feature = "host-acceptance")]
use crate::host_acceptance::{Capture, Trace};
use std::io::Write;
use std::process::{Command, Stdio};
#[cfg(feature = "host-acceptance")]
use std::sync::Arc;

fn decoded_command(command: &str) -> String {
    command
        .strip_prefix("/usr/bin/python3 -I -S -c '")
        .unwrap()
        .strip_suffix('\'')
        .unwrap()
        .replace("'\\''", "'")
}
#[test]
fn typed_serve_and_recover_are_actual_fixed_bootstrap_arguments() {
    let binding = binding();
    let vectors = [
        Bootstrap::serve(binding.context().clone(), binding.pins().clone()),
        Bootstrap::recover(binding.context().clone(), binding.pins().clone(), BOOT).unwrap(),
    ];
    for vector in vectors {
        let text = command(&binding, &vector).unwrap();
        let script = decoded_command(&text);
        let mut child=Command::new("/usr/bin/python3").args(["-I","-S","-c",r#"import ast,json,sys
source=sys.stdin.read(); tree=ast.parse(source)
for node in tree.body:
 if isinstance(node,ast.Assign) and any(isinstance(t,ast.Name) and t.id=='argv' for t in node.targets):
  print(json.dumps(json.loads(ast.literal_eval(node.value.args[0]))))
"#]).stdin(Stdio::piped()).stdout(Stdio::piped()).spawn().unwrap();
        child
            .stdin
            .take()
            .unwrap()
            .write_all(script.as_bytes())
            .unwrap();
        let output = child.wait_with_output().unwrap();
        assert!(output.status.success());
        let actual: Vec<String> = serde_json::from_slice(&output.stdout).unwrap();
        assert_eq!(actual, vector.vector());
        assert!(script.contains(".local/lib/eidolon-linux-desktop-v3"));
        assert!(script.contains("validator.validate_bundle"));
        assert!(!script.contains("validate_launch_package("));
    }
}
#[test]
fn bootstrap_rejects_well_formed_replaced_identity_or_pins_before_ssh() {
    let binding = binding();
    for id in [12, 13, 6, 7, 11] {
        let mut vector =
            Bootstrap::serve(binding.context().clone(), binding.pins().clone()).vector();
        vector[id] = if id == 12 || id == 13 {
            "d".repeat(32)
        } else {
            "e".repeat(64)
        };
        let changed = Bootstrap::parse(serde_json::to_string(&vector).unwrap().as_bytes()).unwrap();
        assert!(command(&binding, &changed).is_err());
    }
    assert!(
        Bootstrap::recover(
            binding.context().clone(),
            binding.pins().clone(),
            "';echo escaped"
        )
        .is_err()
    );
    let mut v = Bootstrap::serve(binding.context().clone(), binding.pins().clone()).vector();
    v.push("extra".into());
    assert!(Bootstrap::parse(serde_json::to_string(&v).unwrap().as_bytes()).is_err());
}
#[tokio::test]
async fn output_frame_incomplete_or_event_after_terminal_never_closes_cleanly() {
    let mut owner = Owner {
        channel: None,
        protocol: Protocol::new(binding(), evidence()).unwrap(),
        cancel: CancellationToken::new(),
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
    };
    assert!(owner.data(b"{").unwrap().is_empty());
    owner.report.eof = true;
    owner.report.channel_closed = true;
    owner.report.exit_status = Some(0);
    assert!(!owner.channel_complete());
    assert!(owner.data(b"}\n").is_err());
    assert!(!owner.report.protocol_valid);
}

#[test]
fn inspect_stop_ack_requires_the_requested_validated_stop_and_complete_cleanup() {
    let mut owner = Owner {
        channel: None,
        protocol: Protocol::new(binding(), evidence()).unwrap(),
        cancel: CancellationToken::new(),
        deadline: None,
        heartbeat: Instant::now(),
        stopping: false,
        stop_deadline: None,
        frames: FrameDecoder::default(),
        boot_id: None,
        remote_socket: None,
        editor_available: true,
        report: RemoteReport::default(),
        #[cfg(feature = "host-acceptance")]
        host_capture: None,
    };
    let frame = |sequence: &str, request: &str, kind: &str, payload: serde_json::Value| {
        let binding = binding();
        let mut bytes = serde_json::json!({
            "schema":1,"protocol_revision":super::super::REVISION,
            "context":binding.context().record(),"scope":binding.scope(),
            "sequence":sequence,"request_sequence":request,
            "event":{"type":kind,"payload":payload}
        })
        .to_string()
        .into_bytes();
        bytes.push(b'\n');
        bytes
    };
    owner.data(&frame("1","0","prepared",serde_json::json!({
        "lease_ms":15000,"boot_id":BOOT,
        "remote_socket":format!("/home/fixture/.eidolon-desktop-v3/s-{}/p",binding().nonce())
    }))).unwrap();
    owner.protocol.command(Action::Stop, None).unwrap();
    owner
        .data(&frame(
            "2",
            "1",
            "stopped",
            serde_json::json!({
                "reason":"stop","process_complete":true,"pipes_eof":true,
                "remote_cleaned":true,"receipt_written":true
            }),
        ))
        .unwrap();
    assert!(
        !owner.requested_inspect_stop_complete(),
        "an unsolicited observation is not requested Stop"
    );
    owner.cancel.cancel();
    assert!(owner.requested_inspect_stop_complete());
    for reason in [
        StopReason::LeaseExpired,
        StopReason::InputEof,
        StopReason::ProcessExited,
    ] {
        owner.report.stop_reason = Some(reason);
        assert!(!owner.requested_inspect_stop_complete());
    }
    owner.report.stop_reason = Some(StopReason::Stop);
    owner.report.pipes_eof = false;
    assert!(!owner.requested_inspect_stop_complete());
    owner.report.pipes_eof = true;
    owner.fail("DESKTOP_V3_PROTOCOL_INVALID");
    assert!(!owner.requested_inspect_stop_complete());
}

#[cfg(feature = "host-acceptance")]
fn prepared_owner_with_trace() -> (Owner, Arc<Trace>, Capture) {
    use super::super::runtime::RunCapture;
    use eidolon_model::ids::CommandSeq;

    let binding = binding();
    let trace = Arc::new(Trace::default());
    let capture = RunCapture::new(binding.clone(), evidence(), CommandSeq::new(1).unwrap(), 1)
        .unwrap()
        .with_host_trace(trace.clone());
    let expected_capture = Capture::from_run(&capture);
    let mut protocol = Protocol::new(binding.clone(), evidence()).unwrap();
    let prepared = serde_json::json!({
        "schema": 1, "protocol_revision": super::super::REVISION,
        "context": binding.context().record(), "scope": binding.scope(),
        "sequence": "1", "request_sequence": "0",
        "event": {"type": "prepared", "payload": {
            "lease_ms": 15000, "boot_id": BOOT,
            "remote_socket": format!("/home/fixture/.eidolon-desktop-v3/s-{}/p", binding.nonce()),
        }},
    });
    protocol.accept(prepared.to_string().as_bytes()).unwrap();
    let mut owner = Owner {
        channel: None,
        protocol,
        cancel: CancellationToken::new(),
        deadline: None,
        heartbeat: Instant::now() + HEARTBEAT_INTERVAL,
        stopping: false,
        stop_deadline: None,
        frames: FrameDecoder::default(),
        boot_id: None,
        remote_socket: None,
        editor_available: true,
        report: RemoteReport::default(),
        host_capture: None,
    };
    owner.observe_with(Arc::new(capture));
    (owner, trace, expected_capture)
}

#[cfg(feature = "host-acceptance")]
#[tokio::test]
async fn cancellation_records_first_stop_trigger_while_heartbeat_is_in_flight() {
    let (mut owner, trace, expected_capture) = prepared_owner_with_trace();
    owner.protocol.command(Action::Heartbeat, None).unwrap();
    let ack_deadline = Instant::now() + HEARTBEAT_TIMEOUT;
    owner.deadline = Some(ack_deadline);
    owner.cancel.cancel();
    // The owner observes cancellation before waiting on the absent channel.
    assert!(matches!(owner.next().await, Err("STALE")));
    let stop_deadline = owner.stop_deadline.expect("cancellation started Stop");
    owner.stop().await.unwrap();
    assert_eq!(owner.stop_deadline, Some(stop_deadline));
    assert_eq!(owner.deadline, Some(ack_deadline));
    assert_eq!(owner.protocol.in_flight(), Some(Action::Heartbeat));

    let snapshot = trace.snapshot();
    assert!(!snapshot.overflow);
    let [_, stop] = snapshot.events.as_slice() else {
        panic!("expected capture creation and exactly one Stop observation");
    };
    assert_eq!(stop.kind, "owner_stop_requested");
    assert_eq!(stop.capture.as_ref(), Some(&expected_capture));
    assert_eq!(
        stop.data,
        serde_json::json!({"trigger": "cancellation_token", "in_flight": "heartbeat"}),
    );
}

#[cfg(feature = "host-acceptance")]
async fn assert_cancellation_recorded_before_cleanup(
    mut owner: Owner,
    trace: &Trace,
    capture: &Capture,
) {
    assert!(owner.stopping);
    assert_eq!(owner.stop_deadline, None);
    let snapshot = trace.snapshot();
    assert!(!snapshot.overflow);
    let [_, stop] = snapshot.events.as_slice() else {
        panic!("expected one Stop observation before cleanup");
    };
    assert_eq!(stop.kind, "owner_stop_requested");
    assert_eq!(stop.capture.as_ref(), Some(capture));
    assert_eq!(
        stop.data,
        serde_json::json!({"trigger": "cancellation_token", "in_flight": null}),
    );

    // There is no SSH channel in this fixture, so Stop enqueue returns STALE.
    assert_eq!(owner.stop().await, Err("STALE"));
    assert!(owner.stop_deadline.is_some());
    assert_eq!(trace.snapshot().events.len(), 2);
}

#[cfg(feature = "host-acceptance")]
#[tokio::test]
async fn inspect_cancellation_records_first_stop_before_cleanup() {
    let (mut owner, trace, capture) = prepared_owner_with_trace();
    owner.cancel.cancel();
    assert_eq!(owner.inspect().await, Err("CANCELLED"));
    assert_cancellation_recorded_before_cleanup(owner, &trace, &capture).await;
}

#[cfg(feature = "host-acceptance")]
#[tokio::test]
async fn start_cancellation_records_first_stop_before_cleanup() {
    let (mut owner, trace, capture) = prepared_owner_with_trace();
    let binding = binding();
    owner.protocol.command(Action::Inspect, None).unwrap();
    let catalog = serde_json::json!({
        "schema": 1, "protocol_revision": super::super::REVISION,
        "context": binding.context().record(), "scope": binding.scope(),
        "sequence": "2", "request_sequence": "1",
        "event": {
            "type": "catalog",
            "payload": super::super::catalog_payload(&binding, &evidence()).unwrap(),
        },
    });
    owner
        .protocol
        .accept(catalog.to_string().as_bytes())
        .unwrap();
    let selection = owner.selection("gtk3-desktop").unwrap();
    owner.cancel.cancel();
    assert_eq!(owner.start(&selection).await, Err("CANCELLED"));
    assert_cancellation_recorded_before_cleanup(owner, &trace, &capture).await;
}

#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn capacity_rejection_returns_without_a_pending_owner_or_catalog() {
    use super::super::runtime::{Inspection, RunCapture, serve};
    use eidolon_model::ids::CommandSeq;
    use std::sync::Arc;

    let b = binding();
    let tag = b.scope();
    let ssh = crate::forward::openssh::OpenSsh::with_forced_command(move |_| {
        Some(format!("echo full {tag}"))
    })
    .await;
    let files = Temp::new();
    let router = Arc::new(crate::forward::Router::new(b.session()));
    let capture = RunCapture::new(b, evidence(), CommandSeq::new(1).unwrap(), 1).unwrap();
    let (_sender, rx) = tokio::sync::mpsc::channel(1);
    let outcome = serve(
        &ssh.client,
        &router,
        Inspection {
            capture: Arc::new(capture),
            files: &files.0,
            android_boot_count: Some(4),
        },
        rx,
        &CancellationToken::new(),
        |report| assert!(!report.transport.journal_pending),
        |_, _, _| panic!("rejected admission published a catalog"),
    )
    .await;
    assert_eq!(outcome.report.error, Some("STATE_LIMIT"));
    assert!(outcome.report.actor_finished);
    assert!(!outcome.report.cleanup_pending);
    assert!(outcome.handoff.is_none());
    assert!(super::super::journal::pending(&files.0).unwrap().is_none());
}
