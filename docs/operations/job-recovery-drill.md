# Notification job recovery drill

Run from the repository root with Docker available and dependencies installed.

```sh
npm run test:operations
npm run test:integration -- durable-notification-service.postgres --testTimeout=60000 --hookTimeout=60000
```

The integration wrapper creates a loopback-only PostgreSQL 16 container with temporary storage, applies all three migration sets and removes the container on exit. Run the whole notification file so the lease, retry and target-version tests run alongside the drill. Never point this suite at a shared database. It truncates tables.

## What to observe

The overlapping job runtimes test uses two production schedulers in one process, separate database pools and fake push providers. A third pool reads the same job and delivery metrics as HTTP.

1. The first provider pauses after receiving its key. Active claims rise to one. The notification task has no successful completion yet, so stale is one.
2. The second scheduler runs without sending while the lease is valid. A successful empty sweep counts as scheduler progress. Check claim counts and backlog age separately.
3. Abort the first scheduler and begin draining it. The test backdates the claim six minutes to cross the five-minute lease without sleeping. Active claims fall to zero.
4. Trigger the survivor. It sends once with the original key. Stale is zero. Release the first provider with a late invalidation. The first worker reports one lost lease. PostgreSQL retains sent status, two attempts, provider ID push-1 and an unrevoked subscription.

## Recovery and rollback

For a stalled worker, inspect job failures and oldest pending age, stop new sweeps on the unhealthy instance and start a replacement against the same database. Allow leases to expire naturally. Confirm completion age falls and the backlog drains. Investigate dead letters before any replay. Never backdate locks outside the disposable test. If the replacement fails, drain it and restore the previous jobs image with its original configuration. Leave migration 0055 and delivery rows intact. The local drill needs no service rollback.

This simulates interruption with an abort and a delayed response. It does not kill an OS process, contact external providers, prove provider deduplication or qualify production failover, backup recovery or live alerts. A provider can accept a request before a worker loses its lease.
