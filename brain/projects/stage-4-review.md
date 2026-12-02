---
title: "Stage 4 Review: Release Verification, Performance and Documentation"
date: 2026-11-30
tags: [stage-4, review, release, performance, sdlc]
status: completed
---

# Stage 4 Review: Release Verification, Performance and Documentation

Review note for SB-2 and PC-2. Tracker: [[projects/stage-4-release]]. Evidence: `docs/testing.md` §6–§7, `docs/perf/perf-results.json`, `docs/skill_evaluations.md` (Stage 4), `docs/defect_log.md`, `docs/traceability.md`, `README.md`, `scripts/demo.py`, `scripts/perf_run.py`.

## 1. What Worked
* **Checking traceability first.** Comparing `docs/traceability.md` with SRS §8.1 and §11.1 at the start of Stage 4 found missing tests for `FR-1.4` (wallet and account created atomically), `FR-5.5` (reconciliation returns 200 for both results and 500 on a read fault) and `NFR-SEC-3` (bound SQL parameters), plus stale commands in `AGENTS.md`. All four were closed before the release work.
* **Live contract test (`T-33`).** `OpenApiConformanceSystemTest` reads `docs/api/openapi.yaml` with Jackson's YAML parser and checks every status, header, error code and body of all 14 operations against a running server. Two deliberate spec mutations (removing a documented `404`, removing `Wallet.balance`) both made it fail, so it does catch drift.
* **Group commit (ADR-0013, fixes `D-5`).** The first performance run showed transfers queued behind one `fsync` each. Committing up to 64 queued writes in one transaction, each in its own savepoint, kept `synchronous=FULL` and the single writer and brought transfer p95 to 49.60 ms (51.05 ms in real time) at 971.5 tx/s, with every reconciliation `CONSISTENT`.
* **All five performance requirements pass** in one fixed-seed run (seed `20261129`): wallet-read p95 11.09 ms, reconciliation of 100,000 entries in 1.04–1.31 s, startup on the 1M-entry database in 1.86–2.77 s, and a `CONSISTENT` 1,069,718-entry reconciliation after load (`docs/testing.md` §7).
* **Documentation checked by running it.** All 13 `curl` steps in `README.md` §4 ran verbatim against the packaged jar, and `scripts/demo.py` ends with `DEMO OVERALL: PASS`.

## 2. What Did Not Work
* **The first performance run passed when it should have failed (`D-6`).** The laptop slept during the wallet-read phase, sessions expired by the wall clock, and 22,142 reads returned 401, yet the read check said PASS because the harness counted only successful requests. The run was discarded. The harness now fails on any 4xx or 5xx, uses a 24-hour session lifetime for performance runs only, and checks wall time against the monotonic clock to detect a suspend.
* **The virtual machine's clock.** The WSL2 monotonic clock ran about 3% slow, so `nanoTime` under-reports latency. A second, clean run was superseded once this was found, because one of its startup times would have been just over 5 s in real time. Verdicts now use values converted to real time.
* **A busy host.** Other work kept the load average between 2 and 5, so the harness waits for the 1-minute load to fall to 3.0 before each phase and records it.
* **GitHub workflow (`PC-5`, `PC-7`, `PC-9`).** Issues #4 to #14 and one PR per task (#15 to #19) were opened, merged into `main` and tagged `v1.0.0`. PRs #15, #18 and #19 were green when merged; #16 and #17 were merged while their last Windows run was still red from `T-D2`, whose fix was already on `main`, and the merged release commit `f8cf464` passed all four jobs. The `T-D2` fixes (`c1c9d08`, `b91fc3a`) and the release record (`a7fd3dd`) were pushed to `main` without a PR, as were the Stage 1 to 3 branch merges. Each PR had a requested reviewer but was merged without an approving review, so the review part of `PC-7` is only partly met.
* **Windows CI broke on a runner image update (`T-D2`).** `CrashRecoveryTest` reopened the database right after killing its worker, while the new `windows-latest` image still held the worker's file mappings. The test now retries those opens on SQLite I/O errors; fixed on `main` before the Stage 4 PRs were merged.

## 3. Follow-Up Actions
* Get an approving review on each pull request before merging it (`PC-7`).
* Run the live demonstration with `python3 scripts/demo.py`.
* Re-run `scripts/perf_run.py` on the grading machine if absolute numbers are needed there; keep `synchronous=FULL`.

## 4. Traceability
* **SRS deliverables:** §11.2 Stage 4, §6.1 `NFR-PERF-1`–`5`, §8.1 `TQ-1`–`8`, §11.1 items 1–9.
* **Requirements:** `FR-1.4`, `FR-5.5`, `NFR-DOC-1`, `NFR-DOC-2`, `NFR-PERF-1`–`5`, `NFR-SEC-3`, `NFR-SEC-8`, `SK-7`, `PC-2`, `PC-7`, `PC-9`, `PC-10`.
* **Notes:** [[index]], [[projects/stage-3-review]], [[projects/stage-4-release]], [[resources/sqlite-wal-performance-and-contract-testing]], [[areas/concurrency-acid]].
