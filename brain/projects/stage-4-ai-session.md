---
title: "Stage 4 AI Session Notes"
date: 2026-11-30
tags: [stage-4, ai-session, review, pc-9]
status: completed
---

# Stage 4 AI Session Notes

Session record for PC-9. Tracker: [[projects/stage-4-release]]. Review: [[projects/stage-4-review]].

An AI coding assistant was used during Stage 4. Its changes reached `main` through the Stage 4 pull requests, apart from the direct pushes listed in [[projects/stage-4-review]], and were checked with `./mvnw -B verify` and `scripts/demo.py`; CI ran on Linux and Windows for every PR (two PRs were merged with a red Windows run from `T-D2`). The pull requests were merged without an approving GitHub review. No API keys, passwords or tokens were pasted into it; the local test configuration uses throwaway values only.

## Session 1: Merging the Stage 4 work (T-31, T-33)
* **Goal:** combine two Stage 4 drafts (group commit on our branch, gap tests, contract test and docs on the other) into one tree without losing either side.
* **Outcome:** one OpenAPI conformance test (`OpenApiConformanceSystemTest`) with the stronger checks of both, one performance harness (`scripts/perf_run.py`), group commit kept together with cached prepared statements. A `TransferService` change that dropped the missing-account check was rejected.
* **Human check:** `./mvnw -B verify` green; invariants in `AGENTS.md` §1 re-read against `SqliteDatabase`; ADR-0013 written.

## Session 2: Performance runs (T-31)
* **Goal:** fixed-seed runs for `NFR-PERF-1` to `NFR-PERF-5`.
* **Outcome:** the first full run was rejected by us (401 responses after a laptop suspend, `D-6`); the harness was fixed to fail on any 4xx/5xx. The recorded run passes all five targets, every reconciliation `CONSISTENT` (`docs/testing.md` §7).
* **Human check:** numbers in `docs/testing.md` compared with `docs/perf/perf-results.json`.

## Session 3: Review pass (T-34)
* **Goal:** grade the release against SRS §11.1 and §11.2 and fix gaps.
* **Outcome:** added §11.2 rows to `docs/traceability.md`, isolated an `Error` thrown by one queued write to that write only, added a test for a failed batch commit, fixed PR reviewer choices so nobody reviews their own commits.
* **Human check:** full build and demo before merge, CI on every PR; the live demo explanation (PC-9).
