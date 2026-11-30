---
title: "Stage 4 Tracker: Review, Performance, Conformance and Release"
date: 2026-11-30
tags: [stage-4, review, performance, release, tracker]
status: completed
---

# Stage 4 Tracker: Review, Performance, Conformance and Release

SRS §11.2 Stage 4 deliverables: live FR-1–FR-5 HTTP demonstration, live `simulate-transfer`, `local-check`, and `brain-query`, walk-through from brain note to ADR, requirement, code, and test, performance runs (`NFR-PERF-1`–`5`), OpenAPI live conformance (`NFR-DOC-1`), user/developer documentation (`NFR-DOC-2`), release version `1.0.0` + `CHANGELOG.md`, and final Stage 4 review/skill/traceability records.

## 1. Deliverables

| Deliverable | Location | Status |
|-------------|----------|--------|
| Performance harness and SRS §6.1 recorded run (T-31) | `scripts/perf_run.py`, `scripts/perf/LedgerPerf.java`, `docs/perf/`, `docs/testing.md` §7 | Done; `NFR-PERF-1`–`5` all PASS (seed `20261129`, transfer p95 49.60 ms, read p95 11.09 ms, 971.5 tx/s, all runs `CONSISTENT`, 0 4xx/5xx) |
| Group commit and storage tuning, `WAL`/`FULL` kept (ADR-0013, `D-5`) | `SqliteDatabase.java`, `SqliteLedgerStore.java`, `SqliteLedgerUnit.java` | Done (up to 64 writes per commit in savepoints, prepared statement reuse, 64 MiB cache, `wal_autocheckpoint=10000`) |
| User and developer documentation (T-32, `NFR-DOC-2`, `NFR-SEC-8`) | `README.md` | Done; all 13 `curl` steps in §4 ran verbatim against the packaged jar |
| Live OpenAPI 3.0.3 conformance suite (T-33, `NFR-DOC-1`) | `src/test/java/org/ledgerapi/system/OpenApiConformanceSystemTest.java` | Done; all 14 operations exercised and schema-checked in `./mvnw verify` |
| Gap-closure tests (`FR-1.4`, `FR-5.5`, `NFR-SEC-3`) & `AGENTS.md` §5 | `SqliteDatabaseTest`, `LedgerFlowSystemTest`, `RequestValidationSystemTest`, `AGENTS.md` | Done |
| Demo script, version `1.0.0`, changelog (T-34) | `scripts/demo.py`, `pom.xml`, `docs/api/openapi.yaml`, `CHANGELOG.md` | Done (`DEMO OVERALL: PASS`; git tag `v1.0.0` pending teammate PR reviews/merge) |
| Stage 4 evaluations, defect links & final traceability (`SK-7`) | `docs/skill_evaluations.md`, `docs/defect_log.md`, `docs/traceability.md` | Done |
| Stage 4 review note (`SB-2`, `PC-2`) | [[projects/stage-4-review]] | Done |

## 2. Brain Query for Stage 4 Constraints and Acceptance

```
Question: What constraints govern Stage 4 performance benchmarking, OpenAPI contract conformance, and release acceptance under NFR-PERF-1..5, NFR-DOC-1, and SRS §11.1?
Answer: Production performance runs must use the packaged jar over loopback HTTP/1.1 against a file-backed SQLite database in WAL mode with synchronous=FULL, foreign keys, 5000 ms busy timeout, and single-writer BEGIN IMMEDIATE serialization rather than in-memory or relaxed durability modes [[resources/sqlite-wal-locking-mechanics]], [[resources/sqlite-wal-performance-and-contract-testing]], ADR-0003, SRS FR-3.4. Because synchronous=FULL invokes host fdatasync on every commit, 20 closed-loop clients behind one writer queue on fsync latency (Little's law) unless several writes share one commit [[resources/sqlite-wal-performance-and-contract-testing]], [[areas/concurrency-acid]]. Every benchmark workload must end with single-snapshot reconciliation reporting CONSISTENT [[resources/reconciliation-algorithms-accounting]], ADR-0010, SRS §6.1. Live contract conformance must exercise every OpenAPI operation against the running server, verifying decimal-string totals/sequences/cursors (BR-12), integer minor-unit amounts (BR-1), and stable error envelopes [[resources/rest-api-design-financial-services]], [[resources/integer-currency-minor-units]], ADR-0006, SRS NFR-DOC-1. Final release acceptance requires passing CI, consistent simulate-transfer, verified documentation, reproducible performance records, valid second-brain/skill evaluations, and human PR review before tagging v1.0.0 (SRS §11.1, PC-7, PC-9).
Sources: [[resources/sqlite-wal-locking-mechanics]], [[resources/sqlite-wal-performance-and-contract-testing]], [[resources/reconciliation-algorithms-accounting]], [[resources/rest-api-design-financial-services]], [[resources/integer-currency-minor-units]], [[areas/concurrency-acid]], ADR-0003, ADR-0006, ADR-0010, SRS FR-3.4, §6.1, NFR-DOC-1, PC-7, PC-9, §11.1
Gaps: none
```

## 3. Links

* [[index]]
* [[projects/stage-3-testing]]
* [[projects/stage-3-review]]
* [[projects/stage-4-review]]
* [[resources/sqlite-wal-performance-and-contract-testing]]
* [[areas/concurrency-acid]]
* [[areas/ledger-architecture]]
