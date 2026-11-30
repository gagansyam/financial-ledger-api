# ADR-0013: Group Commit for Serialized Writes

**Status:** Accepted
**Date:** 2026-11-29
**Requirements:** NFR-PERF-1, NFR-PERF-2, FR-3.1, FR-3.2, FR-3.4, FR-3.6, NFR-REL-1, BR-11

## Context

ADR-0003 serializes every write through one writer connection and commits each one on its own. With `synchronous=FULL` every commit waits for an fsync of the WAL, so the writer spends most of each transfer waiting on the disk while up to 19 other clients queue behind the lock. Under the SRS reference load (20 closed-loop clients, 10,000 users, 100,000 entries) the per-commit fsync, not SQL work, set transfer latency: by Little's law the queue length multiplies the commit time, and p95 sat above the 100 ms target of NFR-PERF-1 ([[resources/sqlite-wal-performance-and-contract-testing]], [[resources/sqlite-wal-locking-mechanics]]).

The durable options are to make each commit cheaper or to share one commit between several writes. Lowering `synchronous` is ruled out by FR-3.4 and NFR-REL-1: a 201 must never be lost on power failure.

## Decision

`SqliteDatabase.write(work)` uses group commit:

1. A caller adds its work to a FIFO queue, then waits for the fair write lock as before (same lock timeout and `503 STORAGE_BUSY` mapping).
2. The caller that holds the lock takes up to `MAX_BATCH` (64) queued works in order and runs them in one `BEGIN IMMEDIATE` transaction. Each work runs inside its own `SAVEPOINT`. A work that throws rolls back to its savepoint, so its changes, including any sequence or entry number it read as `MAX()+1`, disappear and the next work in the batch sees the ledger as if it never ran (BR-11, FR-3.6). Its caller gets its own exception.
3. After the last work the batch commits once, with one fsync. If the commit fails, the transaction rolls back and every work in the batch fails; none of them was reported as committed.
4. A caller returns only after the commit that holds its changes, so nothing is acknowledged before it is durable. A work stays one atomic unit: the idempotency record and the transaction it records are written by the same work, inside the same savepoint and commit (ADR-0005).
5. A caller that times out while its work is still queued withdraws it and gets `StorageBusyException` with nothing written. If its work was already taken into a running batch, it waits for that batch and gets the real outcome.
6. Works in a batch run one after another on the single writer in queue order, so commit order still equals lock order (FR-3.2) and A-2 single-writer reasoning is unchanged.

The same change caches prepared statements per connection and sets `cache_size=-65536`, `temp_store=MEMORY` and `wal_autocheckpoint=10000`; WAL, `synchronous=FULL`, foreign keys and the 5000 ms busy timeout stay as in ADR-0003.

## Alternatives Considered

| Option | Why not chosen |
|--------|----------------|
| `synchronous=NORMAL` | Loses the latest acknowledged commits on power failure (NFR-REL-1). |
| Batch by delaying commits for a fixed time window | Adds latency at low load; draining whatever is queued costs nothing when one client is active. |
| Several writer connections | SQLite still has one writer; contention moves into `busy_timeout` retries and loses FIFO ordering (ADR-0003). |
| One transaction per batch without savepoints | A business rejection (insufficient funds, key reuse) in one work would roll back every other work in the batch. |

## Consequences

* One fsync is shared by every write queued at commit time, so throughput grows with load while each write stays atomic and durable. Measured results are in `docs/testing.md` (Performance) and `docs/perf/`.
* A write can wait for writes queued ahead of it in the same batch; under heavy load this is still shorter than waiting for each of their commits.
* A commit failure fails the whole batch. The callers see a storage error and nothing was written, so a retry with the same idempotency key is safe.
* Verified by `SqliteDatabaseTest.queuedWritesShareACommitButFailIndependently` (30 queued writes share one commit; a rejected or failing write leaves only its own changes out), `anErrorInOneQueuedWriteFailsOnlyThatWrite` (an `Error` in one write fails only that write) and `aFailedBatchCommitFailsEveryWriteInIt` (a failed commit fails every write in the batch and stores nothing) together with the existing rollback, lock-timeout, crash-recovery and contended-transfer tests, which check gap-free numbering and the hash chain, and by `scripts/perf_run.py` runs that end with a CONSISTENT reconciliation.

## Brain Notes

* [[resources/sqlite-wal-performance-and-contract-testing]]
* [[resources/sqlite-wal-locking-mechanics]]
* [[areas/concurrency-acid]]
