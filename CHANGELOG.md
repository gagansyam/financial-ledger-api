# Changelog

All notable changes are recorded here. The format follows [Keep a Changelog](https://keepachangelog.com/en/1.1.0/) and versions follow Semantic Versioning.

## [Unreleased]

### Changed
- The brain workflow skills moved to `skills/brain/` (`brain-ingest`, `brain-refine`, `brain-query`); `validate_skills.py` accepts one group folder level.
- `docs/defect_log.md` renamed to `docs/defects.md`.

### Added
- `tests/README.md`: index of the automated test suite by category (unit, integration, system, negative, security) and the isolated test database fixtures.
- `docs/testing.md` §2.1 test cases and a skill evaluation results table in §6.2.

### Fixed
- `docs/testing.md` §6.1 lists 12 tests for `SqliteDatabaseTest`, matching the 163-test run.
- `docs/design/uml.md` and `docs/design/architecture.md` now match the `1.0.0` source tree (`DC-8`); eight sequence diagrams that failed to render are fixed.
- Stage 4 records, `CONTRIBUTING.md` and `docs/testing.md` state the actual review, CI, tag and branch protection status.

## [1.0.0] - 2026-11-30

### Added
- Group commit for serialized writes (ADR-0013): queued writes share one `BEGIN IMMEDIATE` transaction and one fsync, each in its own savepoint, with `synchronous=FULL` kept; prepared statements are cached per connection.
- Performance harness (`scripts/perf_run.py` with `scripts/perf/LedgerPerf.java`, fixed seed `20261129`) for `NFR-PERF-1` to `NFR-PERF-5`; results in `docs/perf/` and `docs/testing.md` §7.
- Live OpenAPI 3.0.3 conformance suite (`OpenApiConformanceSystemTest`) exercising all 14 operations, response headers, error catalogue parity, and schema constraints (`NFR-DOC-1`).
- Complete user and developer guide in `README.md` covering configuration, authentication/ownership, verified `curl` API walkthrough, idempotency rotation, TLS 1.2+ deployment, integrity threat boundaries, and build gates (`NFR-DOC-2`, `NFR-SEC-8`).
- Stage 4 end-to-end demonstration script (`scripts/demo.py`) covering HTTP FR-1–FR-5, `simulate-transfer`, `local-check`, `brain-query`, and traceability walk-through.
- Gap-closure verification tests for atomic wallet+account rollback (`FR-1.4`), reconciliation HTTP `200`/`500` handling (`FR-5.5`), and bound-parameter SQL injection safety (`NFR-SEC-3`).
- Stage 4 second-brain notes (`stage-4-release`, `stage-4-review`, `sqlite-wal-performance-and-contract-testing`), Stage 4 skill evaluations, and final traceability audit.
- Stage 3 testing and CI: `docs/testing.md` (plan and results), `docs/defect_log.md`, Stage 3 skill evaluations and traceability update.
- `simulate-transfer` skill; CI runs it on Linux and Windows after `./mvnw verify`.
- Tests for reconciliation on empty, concurrently written and very large ledgers (totals beyond 2^53 - 1), and for funding, transfer and reversal replays after a restart.
- Stage 2 design: architecture, data model, UML class and sequence diagrams, OpenAPI 3 contract (`docs/design/`, `docs/api/`).
- ADR-0001 to ADR-0012, each citing brain notes, plus `scripts/validate_adrs.py`.
- Development plan and requirements traceability matrix (`docs/plan.md`, `docs/traceability.md`).
- Skills `brain-refine`, `brain-query` and `local-check` with `scripts/local_check.py`.
- Java 21 / Maven foundation: configuration, SQLite storage with WAL and a single serialized writer, schema V1 with append-only triggers, error catalogue, request ids, structured request log and `GET /api/v1/health`.
- CI for Linux and Windows builds, repository checks and a secret scan.

### Fixed
- `CrashRecoveryTest` retries its reopens after killing the worker, which failed on the `windows-latest` image `20261123` (T-D2).
- `simulate-transfer` race now needs exactly one success out of two competing debits and fails on `503` (D-2).
- `local-check` and `simulate-transfer` report a graceful stop only when the server logged its shutdown (D-3).

### Changed
- Bumped Maven and OpenAPI version to `1.0.0` for Stage 4 release delivery (`PC-7`).
- Updated `AGENTS.md` development and CI commands to match the Java 21 / Maven toolchain and Stage 4 verification scripts.
- The submitted SRS (`docs/srs.pdf`) is the authoritative specification; the technology stack is Java 21 with Maven.
- Brain and skill validators check frontmatter and reject secrets.

## [stage-1] - 2026-11-16

### Added
- Second brain vault with 10 research notes, `brain-ingest` skill, SRS baseline and CI validation.
