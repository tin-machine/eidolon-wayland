//! Reconcile a disconnected host after the Android owner has destroyed the runtime.
//! Remote operations are observations only. Each journal is locked and validated again locally.
use super::{
    Journal, JournalRecord, JournalStage, boot_identity, exchange, unit::retirement_check,
};
use eidolon_model::linux_desktop_v3::{Hash, ProfileStorageId, host_user_binding};
use russh::client;
use serde::Deserialize;
use std::path::Path;
use tokio_util::sync::CancellationToken;

#[derive(Deserialize)]
#[serde(deny_unknown_fields)]
pub(crate) struct RecordLocation {
    slot: u8,
    app: Hash,
}

pub(super) fn requires_remote_check(
    record: &JournalRecord,
    boot: &str,
) -> Result<bool, &'static str> {
    if record.remote_retired()
        || record.stage() == JournalStage::Reserved
        || record.boot_id() != boot
    {
        return Ok(false);
    }
    // With an unacknowledged start, an absent unit on the same boot may still appear later.
    record.invocation().ok_or("SYSTEMD_START_OUTCOME_UNKNOWN")?;
    Ok(true)
}

pub(crate) async fn reconcile<H: client::Handler>(
    ssh: &client::Handle<H>,
    identity: &str,
    pin: &str,
    user: &str,
    files: &Path,
    storage: &ProfileStorageId,
    records: Vec<RecordLocation>,
) -> Result<(), &'static str> {
    const INVALID: &str = "SYSTEMD_JOURNAL_INVALID";
    let mut fields = identity.lines();
    let uid = fields
        .next()
        .and_then(|s| s.parse::<u32>().ok())
        .filter(|uid| *uid > 0)
        .ok_or(INVALID)?;
    let boot = fields.next().filter(|s| boot_identity(s)).ok_or(INVALID)?;
    if fields.next().is_some() || !files.is_absolute() || records.is_empty() || records.len() > 64 {
        return Err(INVALID);
    }
    let hash = Hash::parse(&super::hash(pin.as_bytes())).map_err(|_| INVALID)?;
    let owner = host_user_binding(&hash, user).map_err(|_| INVALID)?;
    let cancel = CancellationToken::new();
    for location in records {
        let root = match location.slot {
            0 => files.to_owned(),
            1 => files.join("eidolon-termux"),
            n @ 2..=eidolon_model::limits::LAST_WORKSPACE => {
                files.join(format!("eidolon-workspace-{n}"))
            }
            _ => return Err(INVALID),
        };
        let mut journal = Journal::open(&root, &owner, storage, location.app.as_str())?;
        let record = journal.record().ok_or("STALE")?;
        let generation = record.generation().ok_or(INVALID)?;
        if requires_remote_check(record, boot)? {
            let reply = exchange(
                ssh,
                retirement_check(generation, uid, boot),
                &cancel,
                || Ok(()),
            )
            .await
            .map_err(|_| "SYSTEMD_RETIREMENT_UNCONFIRMED")?;
            if reply != b"retired\n" {
                return Err("SYSTEMD_RETIREMENT_UNCONFIRMED");
            }
        }
        journal.stopping(generation)?;
        journal.retire(generation, true, true)?;
    }
    Ok(())
}
