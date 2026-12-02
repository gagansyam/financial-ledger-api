# Second Brain Execution & Session Log

This file chronologically tracks all agent operations, setup procedures, knowledge updates, and milestone sessions.

---

## 2026-11-09 — Stage 1 Initialization & Repository Setup

* **Author:** Antigravity AI Assistant & Developer
* **Goal:** Initialize Git repository, establish Obsidian PARA Second Brain, author `AGENTS.md`, implement `brain-ingest` Agent Skill, ingest 10 architectural research notes, and setup CI skeleton.
* **Actions Taken:**
  * Initialized Git repository on `main` branch with `.gitignore`.
  * Scaffolded Obsidian vault: `brain/inbox/`, `brain/projects/`, `brain/areas/`, `brain/resources/`, `brain/archive/`.
  * Authored `AGENTS.md` specifying double-entry invariants, PARA structure, and verification commands.
  * Authored `brain/index.md` entry point.
  * Created `scripts/validate_skills.py` and `scripts/validate_brain.py` for CI checks.
  * Authored `skills/brain-ingest/SKILL.md` conforming to agentskills.io format.
* **Status:** Initial scaffolding active. Ingesting initial 10 research notes next.


---

## 2026-11-16 — Stage 1 Sign-Off & Remote Push

* **Author:** Antigravity AI Assistant & Developer
* **Goal:** Connect remote repository, resolve PAT workflow scope via SSH, author Stage 1 Review Note (SB-2), and log Skill Evaluation (TQ-7).
* **Actions Taken:**
  * Switched Git remote from HTTPS to verified SSH (`git@github.com:gagansyam/financial-ledger-api.git`).
  * Pushed initial commits and `.github/workflows/ci.yml` successfully to GitHub `main`.
  * Authored `brain/projects/stage-1-review.md` satisfying SB-2.
  * Authored `docs/skill_evaluations.md` satisfying TQ-7.
  * Re-ran validation scripts with zero errors.
* **Status:** Stage 1 officially 100% complete. Ready for Stage 2 (Architecture & Design).

---

## 2026-11-20 — Stage 2 Architecture and Design

* **Author:** Developer
* **Goal:** Produce the SRS §11.2 Stage 2 deliverables and align the repository with the submitted SRS (Java 21, Maven).
* **Actions Taken:**
  * `brain-ingest`: four notes added to `brain/inbox/`: hexagonal architecture and provider ports, canonical JSON and hash chains, Argon2id password hashing and session tokens, authentication and sessions.
  * `brain-refine`: the three reference notes went to `resources/` and the authentication note to `areas/`. `sqlite-wal-locking-mechanics` was updated with the single-writer design. The inbox is now empty, the index is updated and `validate_brain.py` passes.
  * `brain-query`: used to draft ADR-0001 to ADR-0012. Every ADR cites at least one note, checked by `validate_adrs.py`.
  * Wrote the architecture, data model, UML and OpenAPI documents, the plan, the traceability matrix, CONTRIBUTING and CHANGELOG.
  * Built the Java foundation skeleton (48 tests, coverage gate passing).
  * `local-check`: build, tests, server start, `/health` probe, graceful stop and database removal all PASS.
  * Wrote [[projects/stage-2-design]] and [[projects/stage-2-review]] (SB-2).
* **Status:** Stage 2 complete, pending PR review. Next is Stage 3 (implementation and testing) from `docs/plan.md`.

---

## 2026-11-25 — Stage 3 Testing and CI

* **Author:** Developer
* **Goal:** Produce the SRS §11.2 Stage 3 deliverables.
* **Actions Taken:**
  * `brain-ingest`: [[resources/crash-safety-and-deterministic-testing]] from the SQLite atomic commit document and Fowler on non-deterministic tests.
  * `brain-refine`: moved it to `resources/`, linked from [[areas/concurrency-acid]] and the index; inbox empty; `validate_brain.py` passes.
  * `brain-query`: answered how the `simulate-transfer` race must be built (recorded in [[projects/stage-3-testing]]); it led to fixing defect D-2.
  * Added `simulate-transfer` to CI, tests for empty, concurrent and large-total reconciliation and for replays after restart, and fixed the stop-step check (D-3).
  * Wrote `docs/testing.md`, `docs/defect_log.md`, the Stage 3 skill evaluations, the traceability update and [[projects/stage-3-review]] (SB-2).
* **Status:** Stage 3 complete, pending PR review. Next is Stage 4 (Review).

---

## 2026-11-30 — Stage 4 Review, Performance, Conformance and Release Preparation

* **Author:** Santosh (SantoshReddy0603), with Gagan, Sankalp and Sairangareddy
* **Goal:** Produce the SRS §11.2 Stage 4 deliverables (`T-31`–`T-34`) and prepare `1.0.0` for review and tagging.
* **Actions Taken:**
  * Checked `docs/traceability.md` against SRS §8.1 and §11.1 and closed the gaps it found: tests for `FR-1.4`, `FR-5.5` and `NFR-SEC-3`, and the `AGENTS.md` §5 commands.
  * Added `OpenApiConformanceSystemTest` (`T-33`, `NFR-DOC-1`), which checks all 14 operations against the live server; two spec mutations both made it fail.
  * Wrote the user and developer guide in `README.md` (`T-32`) and ran all 13 `curl` steps against the packaged jar.
  * Added `scripts/demo.py`, set `pom.xml` and `docs/api/openapi.yaml` to `1.0.0` and updated `CHANGELOG.md` (`T-34`).
  * Built `scripts/perf_run.py` and `scripts/perf/LedgerPerf.java` (`T-31`). The first measurement queued transfers behind one fsync each (`D-5`); added group commit (ADR-0013) with `synchronous=FULL` kept. A later run passed despite 401 responses after a host suspend (`D-6`); the harness now fails on any 4xx/5xx and corrects for the WSL2 clock. The recorded run (seed `20261129`) passes `NFR-PERF-1`–`5`, all `CONSISTENT`.
  * `brain-ingest` → `brain-refine`: added [[resources/sqlite-wal-performance-and-contract-testing]], linked from [[areas/concurrency-acid]], [[areas/ledger-architecture]] and [[index]]; inbox empty.
  * `brain-query`: recorded the Stage 4 constraints answer in [[projects/stage-4-release]].
  * Re-evaluated all 5 skills (`SK-7`) in `docs/skill_evaluations.md`, updated `docs/defect_log.md` and `docs/traceability.md`, and wrote [[projects/stage-4-release]], [[projects/stage-4-review]] (`SB-2`, `PC-2`) and the AI session notes in [[projects/stage-4-ai-session]] (`PC-9`).
  * Windows CI on the Stage 4 PRs failed in `CrashRecoveryTest` on the new `windows-latest` image (`T-D2` in `docs/defect_log.md`); fixed in `c1c9d08` and `b91fc3a` before merge.
* **Status:** Stage 4 released (163 tests, 95.9% instructions / 87.8% branches / 95.5% lines): PRs #15 to #19 merged into `main` and tagged `v1.0.0` (`f8cf464`), CI green on Linux and Windows. The PRs were merged without an approving GitHub review. Next is the live demo.

## 2026-12-02 — Design Documents Synced with v1.0.0 (DC-8)

* **Author:** Sankalp (Sankalp-G2006), Gagan (gagansyam), Sairangareddy (Sairangareddy2006) and Santosh (SantoshReddy0603)
* **Goal:** Make the design documents describe the released code, as `DC-8` requires, and correct Stage 4 records that overstated the review and CI state.
* **Actions Taken:**
  * Redrew the class diagrams in `docs/design/uml.md` from the 81 classes in `src/main/java`; removed the `<<planned>>` markers and the `AuthFilter`, `RequestParser` and `Sqlite*Repository` names, which never existed in code.
  * Fixed eight sequence diagrams that did not render (a `;` inside a message ends the statement in Mermaid) and renamed their participants and calls to the real ones.
  * Updated the component diagram and package table in `docs/design/architecture.md`.
  * Corrected [[projects/stage-4-review]], [[projects/stage-4-ai-session]], `CONTRIBUTING.md`, `docs/testing.md` and `docs/traceability.md`: PRs #16 and #17 were merged with a red Windows run, some commits reached `main` without a PR, only `v1.0.0` is tagged, and branch protection is not enabled.
* **Status:** All 14 Mermaid diagrams render; validators pass. `PC-7` and `PC-9` stay Partial until the PRs get approving reviews.

## 2026-12-03 — Repository Layout Matched to the Stage 2 and Stage 3 Briefs

* **Author:** Sankalp (Sankalp-G2006), Gagan (gagansyam), Sairangareddy (Sairangareddy2006) and Santosh (SantoshReddy0603)
* **Goal:** Put every Stage 2 and Stage 3 deliverable at the path the course briefs name.
* **Actions Taken:**
  * Moved `brain-ingest`, `brain-refine` and `brain-query` to `skills/brain/`; `validate_skills.py` now finds skills one group folder deep.
  * Renamed `docs/defect_log.md` to `docs/defects.md` and updated every reference.
  * Added `tests/README.md`, an index of the suite in `src/test/java` by category, and test cases TC-01 to TC-21 plus a skill results table in `docs/testing.md`.
  * Corrected the `SqliteDatabaseTest` count in `docs/testing.md` §6.1 (12, not 10).
* **Status:** All 5 skills, 13 ADRs and 31 notes validate. See [[projects/stage-2-review]] and [[projects/stage-3-review]].
