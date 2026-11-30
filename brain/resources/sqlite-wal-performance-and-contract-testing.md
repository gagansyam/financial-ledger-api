---
title: "SQLite WAL Performance Under Synchronous Full and Live OpenAPI Contract Testing"
date: 2026-11-30
tags: [sqlite, wal, performance, openapi, testing, stage-4, resource]
source: "SQLite WAL Documentation (https://www.sqlite.org/wal.html); OpenAPI 3.0.3 Specification (https://spec.openapis.org/oas/v3.0.3)"
status: resource
---

# SQLite WAL Performance Under Synchronous Full and Live OpenAPI Contract Testing

## 1. Summary & Core Concept
Stage 4 review verifies two orthogonal system properties under production conditions: sustained throughput/latency on file-backed SQLite WAL (`NFR-PERF-1` to `NFR-PERF-5`) and exact runtime alignment between the HTTP server and `docs/api/openapi.yaml` (`NFR-DOC-1`).

Under `journal_mode=WAL` and `synchronous=FULL`, SQLite decouples concurrent readers from the single serialized writer, allowing point-lookup wallet reads to scale cleanly on read-only snapshot connections while every committed write executes a durable `fdatasync()` to the WAL file before returning HTTP `201`.

## 2. Key Mechanisms & Empirical Bounds
* **Durability floor (`fsync`):** With `synchronous=FULL` every commit waits for an fsync of the WAL. On one serialized writer the commit rate is capped by the disk's fsync rate, and with `20` closed-loop clients Little's Law (`L = lambda * W`) turns that cap into queueing delay: the wait grows with the number of clients queued behind the lock, not with SQL work.
* **Group commit:** The writer that holds the lock drains every write queued behind it into one `BEGIN IMMEDIATE` transaction, runs each in its own `SAVEPOINT`, and commits once. One fsync then covers the whole batch, so throughput rises with load and the wait stops growing with the queue. A rejected write rolls back to its savepoint, so it consumes no sequence number and does not touch its neighbours; callers return only after the shared commit, so no acknowledged write can be lost (ADR-0013).
* **Prepared statement caching & WAL checkpoint pacing:** Caching `PreparedStatement`s per connection, sizing SQLite's page cache (`cache_size = -65536`), and raising `wal_autocheckpoint` from `1000` to `10000` remove repeated SQL parsing and frequent checkpoint pauses without weakening `synchronous=FULL` or `BEGIN IMMEDIATE`.
* **Live OpenAPI 3.0.3 conformance (`NFR-DOC-1`):** Static YAML syntax checks do not catch runtime drift in response headers, nullable fields, or integer-vs-string numeric formatting (`BR-12`). Driving every declared `(METHOD, path)` and status in `docs/api/openapi.yaml` against the running Javalin server and validating bodies and headers against the schemas catches that drift.

## 3. Pitfalls & Failure Modes
* **Benchmarking on `tmpfs` or lowering `synchronous=FULL`:** Running benchmarks in memory or with `synchronous=NORMAL`/`OFF` artificially inflates throughput while violating `FR-3.4` and `NFR-REL-1` post-201 durability.
* **WAL checkpoint tail latency:** Sustained high-volume writes trigger SQLite auto-checkpoints that spike `p99`/`max` latency even when median latency is low.
* **Counting only successful requests:** A latency percentile over successful responses hides failures. If sessions expire mid-run (a host suspend moves the wall clock that session expiry uses), the run fills with `401` responses and the p95 of the rest still looks fine. Every load phase must also require zero 4xx and 5xx responses.
* **Trusting a virtual machine's monotonic clock:** Latencies come from the monotonic clock, which a VM can run at a steady offset from real time. Measure the wall/monotonic rate over the run, scale results to real time, and treat a sudden departure from that rate as a suspend.
* **Batching without savepoints:** One transaction per batch with no savepoints would let one rejected transfer roll back every other transfer in the batch.
* **Stale error catalogues or undocumented fields:** Adding a new error code or response field without updating `openapi.yaml` causes silent client contract breakage unless verified by automated conformance tests in `./mvnw verify`.

## 4. Relevance to Financial Ledger API
* Grounds ADR-0013 (group commit) and `T-31` (`NFR-PERF-1` to `NFR-PERF-5`): `scripts/perf_run.py`, `docs/perf/`, `docs/testing.md` §7.
* Grounds `T-33` (`NFR-DOC-1`) in `OpenApiConformanceSystemTest`.

## 5. Wikilinks
* [[index]]
* [[areas/concurrency-acid]]
* [[areas/ledger-architecture]]
* [[resources/sqlite-wal-locking-mechanics]]
* [[resources/rest-api-design-financial-services]]
