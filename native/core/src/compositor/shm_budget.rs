//! leaseをSmithay InnerPoolへ預け、遅延unmap/close後まで実mappingを計上する。
use eidolon_model::limits;
use serde::Serialize;
use smithay::reexports::wayland_server::backend::ClientId;
use std::{
    collections::HashMap,
    sync::{Arc, Mutex},
};

#[derive(Clone, Copy, Debug, Default, PartialEq, Eq, Serialize)]
pub struct Usage {
    pub bytes: usize,
    pub pools: usize,
}
#[derive(Clone, Copy, Debug, PartialEq, Eq, Serialize)]
#[serde(rename_all = "snake_case")]
pub enum PoolLimit {
    ClientPoolCount,
    ClientBytes,
    CompositorBytes,
}

#[derive(Clone, Copy, Debug, PartialEq, Eq, Serialize)]
pub struct PoolRejection {
    pub limit: PoolLimit,
    pub limit_value: usize,
    pub operation: &'static str,
    pub requested_bytes: usize,
    pub additional_bytes: usize,
    pub client: Usage,
    pub compositor: Usage,
}

impl std::fmt::Display for PoolRejection {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        let (label, used) = match self.limit {
            PoolLimit::ClientPoolCount => ("client pool count", self.client.pools),
            PoolLimit::ClientBytes => ("client bytes", self.client.bytes),
            PoolLimit::CompositorBytes => ("compositor bytes", self.compositor.bytes),
        };
        let limit = self.limit_value;
        write!(
            f,
            "SHM pool budget exceeded: {label} {used}/{limit}; {} requested {} bytes (+{})",
            self.operation, self.requested_bytes, self.additional_bytes
        )
    }
}

#[derive(Debug)]
pub enum PoolError {
    InvalidRequest,
    Limit(PoolRejection),
}

#[derive(Default)]
struct Book {
    total: Usage,
    clients: HashMap<ClientId, Usage>,
}
impl Book {
    fn check(
        &self,
        client: &ClientId,
        requested: usize,
        previous: Option<usize>,
    ) -> Result<(), PoolError> {
        let used = self.clients.get(client).copied().unwrap_or_default();
        let additional = requested
            .checked_sub(previous.unwrap_or(0))
            .filter(|_| requested != 0)
            .ok_or(PoolError::InvalidRequest)?;
        let (limit, limit_value) = if previous.is_none() && used.pools >= limits::CLIENT_SHM_POOLS {
            (PoolLimit::ClientPoolCount, limits::CLIENT_SHM_POOLS)
        } else if additional > limits::CLIENT_SHM_BYTES.saturating_sub(used.bytes) {
            (PoolLimit::ClientBytes, limits::CLIENT_SHM_BYTES)
        } else if additional > limits::TOTAL_SHM_BYTES.saturating_sub(self.total.bytes) {
            (PoolLimit::CompositorBytes, limits::TOTAL_SHM_BYTES)
        } else {
            return Ok(());
        };
        Err(PoolError::Limit(PoolRejection {
            limit,
            limit_value,
            operation: if previous.is_some() {
                "resize"
            } else {
                "create"
            },
            requested_bytes: requested,
            additional_bytes: additional,
            client: used,
            compositor: self.total,
        }))
    }
}
#[derive(Clone, Default)]
pub struct PoolBudget(Arc<Mutex<Book>>);

impl PoolBudget {
    pub fn usage(&self) -> Usage {
        self.0.lock().unwrap().total
    }

    pub fn client_usage(&self, client: &ClientId) -> Usage {
        self.0
            .lock()
            .unwrap()
            .clients
            .get(client)
            .copied()
            .unwrap_or_default()
    }

    pub fn reserve(&self, client: ClientId, bytes: usize) -> Result<Arc<PoolLease>, PoolError> {
        let mut book = self.0.lock().unwrap();
        book.check(&client, bytes, None)?;
        let used = book.clients.get(&client).copied().unwrap_or_default();
        book.total.bytes += bytes;
        book.total.pools += 1;
        book.clients.insert(
            client.clone(),
            Usage {
                bytes: used.bytes + bytes,
                pools: used.pools + 1,
            },
        );
        Ok(Arc::new(PoolLease {
            budget: self.clone(),
            client,
            bytes: Mutex::new(bytes),
        }))
    }
}

pub struct PoolLease {
    budget: PoolBudget,
    client: ClientId,
    bytes: Mutex<usize>,
}
impl PoolLease {
    /// resize失敗時はclient切断・実unmapまで多めに計上する。成功とみなして戻さない。
    pub fn grow(&self, next: usize) -> Result<(), PoolError> {
        let mut bytes = self.bytes.lock().unwrap();
        let mut book = self.budget.0.lock().unwrap();
        book.check(&self.client, next, Some(*bytes))?;
        let additional = next - *bytes;
        book.total.bytes += additional;
        book.clients.get_mut(&self.client).unwrap().bytes += additional;
        *bytes = next;
        Ok(())
    }
}
impl Drop for PoolLease {
    fn drop(&mut self) {
        let bytes = *self.bytes.get_mut().unwrap();
        let mut book = self.budget.0.lock().unwrap();
        book.total.bytes -= bytes;
        book.total.pools -= 1;
        let used = book.clients.get_mut(&self.client).unwrap();
        used.bytes -= bytes;
        used.pools -= 1;
        if used.pools == 0 {
            book.clients.remove(&self.client);
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::compositor::protocol::{ClientState, ProtocolState};
    use smithay::reexports::wayland_server::Display;
    use std::os::unix::net::UnixStream;

    fn client(display: &Display<ProtocolState>) -> (ClientId, UnixStream) {
        let (server, peer) = UnixStream::pair().unwrap();
        let client = display
            .handle()
            .insert_client(server, Arc::new(ClientState::default()))
            .unwrap();
        (client.id(), peer)
    }

    #[test]
    fn nine_window_pools_fit_but_count_stays_bounded_until_last_reference_drops() {
        let display = Display::<ProtocolState>::new().unwrap();
        let (client, _peer) = client(&display);
        let budget = PoolBudget::default();
        // Nine observed foot pools are about 3 MiB each.
        let mut leases = (0..9)
            .map(|_| budget.reserve(client.clone(), 3 * 1024 * 1024).unwrap())
            .collect::<Vec<_>>();
        let retained = leases[0].clone();
        for _ in leases.len()..limits::CLIENT_SHM_POOLS {
            leases.push(budget.reserve(client.clone(), 1).unwrap());
        }
        let PoolError::Limit(rejection) = budget.reserve(client.clone(), 1).err().unwrap() else {
            panic!("expected count rejection")
        };
        assert_eq!(rejection.limit, PoolLimit::ClientPoolCount);
        assert_eq!(rejection.client.pools, limits::CLIENT_SHM_POOLS);
        leases.last().unwrap().grow(2).unwrap();
        leases.remove(0);
        assert!(budget.reserve(client.clone(), 1).is_err());
        drop(retained);
        leases.push(budget.reserve(client, 1).unwrap());
        drop(leases);
        assert_eq!(budget.usage(), Usage::default());
    }

    #[test]
    fn larger_pool_count_never_expands_client_or_global_byte_allowance() {
        let display = Display::<ProtocolState>::new().unwrap();
        let (first, _a) = client(&display);
        let (second, _b) = client(&display);
        let (third, _c) = client(&display);
        let budget = PoolBudget::default();
        let a = budget
            .reserve(first.clone(), limits::CLIENT_SHM_BYTES)
            .unwrap();
        assert!(budget.reserve(first, 1).is_err());
        let PoolError::Limit(rejection) = a.grow(limits::CLIENT_SHM_BYTES + 1).unwrap_err() else {
            panic!("expected byte rejection")
        };
        assert_eq!(rejection.limit, PoolLimit::ClientBytes);
        assert_eq!(rejection.operation, "resize");
        assert_eq!(rejection.client.bytes, limits::CLIENT_SHM_BYTES);
        assert_eq!(rejection.additional_bytes, 1);
        assert_eq!(rejection.requested_bytes, limits::CLIENT_SHM_BYTES + 1);
        let rest = limits::TOTAL_SHM_BYTES - limits::CLIENT_SHM_BYTES;
        let b = budget.reserve(second, rest).unwrap();
        assert_eq!(budget.usage().bytes, limits::TOTAL_SHM_BYTES);
        let PoolError::Limit(rejection) = budget.reserve(third.clone(), 1).err().unwrap() else {
            panic!("expected total rejection")
        };
        assert_eq!(rejection.limit, PoolLimit::CompositorBytes);
        assert_eq!(rejection.compositor.bytes, limits::TOTAL_SHM_BYTES);
        assert_eq!(rejection.client, Usage::default());
        drop(a);
        let c = budget.reserve(third, 1).unwrap();
        assert_eq!(budget.usage().bytes, rest + 1);
        drop((b, c));
        assert_eq!(budget.usage(), Usage::default());
    }
}
