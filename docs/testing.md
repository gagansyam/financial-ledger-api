# Continuous Testing and CI Plan and Results

Stage 3/4 deliverable (SRS §11.2). It covers how the product is tested, what runs on every push and pull request, the recorded Stage 4 test/coverage results, and the SRS §6.1 performance benchmark runs. Requirements: TQ-1 to TQ-8, PC-8, PC-10, SK-3, NFR-DOC-1, NFR-PERF-1 to NFR-PERF-5, and SRS §8.1 and §11.1.

Updated: 2026-11-30 (Stage 4)

## 1. Principles

* **One fresh database per test (TQ-5).** Each test opens its own SQLite file in a JUnit `@TempDir`. `local-check`, `simulate-transfer`, and `demo.py` each start the jar on a new temporary directory and delete it afterwards; `perf_run.py` starts every load run from a fresh copy of its seeded dataset in the work directory it is given. Nothing reads or writes a developer or production database.
* **File-backed WAL everywhere it matters (DC-2).** Concurrency, crash, integration, system, and performance tests use real files in WAL mode with `synchronous=FULL`, never an in-memory database.
* **Deterministic inputs.** The clock, ID generator, and hasher sit behind provider ports (DC-4), so tests use `FixedClock` and `SequentialIds` and assert exact hashes, timestamps, and expiry. Performance datasets and load generators use the fixed seed `20261129`.
* **Assert outcomes, not timings.** Functional race and crash tests check results (exactly one success, balances equal the arithmetic, gap-free sequences, a valid hash chain, a consistent reconciliation) and never depend on wall-clock timings. Timing targets are isolated in the Stage 4 performance harness (`scripts/perf_run.py`).
* **One regression guard per significant defect (PC-10, TQ-8).** See `docs/defects.md`.

## 2. Test Layers

| Layer | SRS | Test classes | What they prove |
|-------|-----|--------------|-----------------|
| Unit | TQ-1 | `LedgerRulesTest`, `MoneyTest`, `CurrencyCodeTest`, `IdentifiersTest`, `TextAndIdRulesTest`, `CanonicalJsonTest`, `RequestFingerprintTest`, `TransactionHasherTest`, `TimestampsTest`, `ErrorCodeTest`, `BodySchemaTest`, `HttpSupportTest`, `ConfigLoaderTest`, `AuthThrottleTest`, `HealthServiceTest`, `Argon2idPasswordHasherTest` | Amount and balance limits with checked arithmetic, exact integer parsing, canonical JSON and request fingerprints, hash-chain inputs against a known-answer vector, validation rules, the error catalogue, configuration defaults and rejection, throttling windows |
| Integration | TQ-2 | `SqliteDatabaseTest` (including `walletCreationRollsBackAccountWhenWalletInsertFails` for FR-1.4 and `queuedWritesShareACommitButFailIndependently`, `anErrorInOneQueuedWriteFailsOnlyThatWrite` and `aFailedBatchCommitFailsEveryWriteInIt` for group commit), `SchemaMigratorTest`, `FaultInjectionTest`, `CrashRecoveryTest`, `ConcurrencyTest`, `IdempotencyRestartTest`, `ReconciliationIntegrationTest`, `ReconciliationCorruptionTest` | Connection pragmas, atomic commit and rollback, queued writes sharing one commit while a failing write leaves only its own changes out, append-only triggers, migration idempotence, a fault injected before each persistence step leaves no trace, a writer process killed mid-transfer recovers and a retry posts exactly once, lock timeout becomes `STORAGE_BUSY` with no partial effects, replay after restart |
| System | TQ-3 | `HealthSystemTest`, `LedgerFlowSystemTest` (including FR-5.5 200/500 reconciliation tests), `RequestValidationSystemTest`, `ThrottleAndLoggingSystemTest`, `OpenApiConformanceSystemTest` | Every FR-1 to FR-5 group and FR-7 authentication and ownership over real HTTP against the running application, plus health, restart, request logging, and live OpenAPI 3.0.3 conformance across all 14 operations |
| Negative | TQ-4 | `RequestValidationSystemTest` (including SQL injection bound-parameter test for NFR-SEC-3), `LedgerFlowSystemTest` (`businessRuleRejectionsLeaveNoTrace`, `walletRules`, `fundingRules`, `reversalMirrorsOriginalOnceAndOnlyOnce`), `ConcurrencyTest` | Zero, negative, fractional and exponent amounts, insufficient funds, malformed IDs, unknown and duplicate fields, unsupported currency, reused keys, concurrent same-key and different-key requests, duplicate reversals, balance limits |
| Precision | TQ-6 | `LedgerRulesTest`, `BodySchemaTest`, `RequestValidationSystemTest.amountMustBeAnIntegerTokenInRange`, `ReconciliationIntegrationTest.aggregateTotalsBeyondTwoToTheFiftyThreeAreExact`, `ArchitectureTest.noFloatingPointInMoneyLayers` | Integer-only amounts, overflow prevention, totals above 2^53 − 1 reported exactly as decimal strings, no `float` or `double` in the domain or application layers |
| Reconciliation | §8.1 | `ReconciliationIntegrationTest` (empty, concurrently written, very large), `ReconciliationCorruptionTest` (clean, then one deliberate corruption per check C1 to C7), `LedgerFlowSystemTest` | Each check reports its discrepancy, and a reconciliation running while transfers commit sees only consistent snapshots |
| Security | §8.1 | `RequestValidationSystemTest`, `LedgerFlowSystemTest`, `ThrottleAndLoggingSystemTest`, `HttpSupportTest`, `ConfigLoaderTest` | Ownership, admin separation, expired and revoked sessions, login and registration throttling, trusted-proxy handling, bound SQL parameters, log redaction and injection, no internal details in errors |
| Architecture | NFR-MNT-1 | `ArchitectureTest` | The domain depends on nothing outside it, the application layer only on the domain and provider ports, and provider ports are technology-free interfaces |
| OpenAPI contract | NFR-DOC-1 | `OpenApiConformanceSystemTest` | Exercises all 14 operations in `docs/api/openapi.yaml` against the running server and validates statuses, required headers, error catalogue parity, and JSON body schemas |
| Performance | §6.1, §8.1 | `scripts/perf_run.py` with `scripts/perf/LedgerPerf.java` (seed `20261129`) | Fixed-seed workloads against the packaged jar on file-backed WAL/`FULL` storage for NFR-PERF-1 to NFR-PERF-5; every load run ends with a `CONSISTENT` reconciliation and fails on any 4xx or 5xx |
| End to end | SK-3, §11.1 item 3 | `scripts/simulate_transfer.py` (skill `simulate-transfer`) | The packaged jar moves money correctly through the public API: replay, key reuse, ownership, a two-request race with exactly one success, reversal, reconciliation and logout |
| Health & Demo | SK-2, §11.2 | `scripts/local_check.py`, `scripts/demo.py` | Build, all tests and gates, start, `/health`, graceful stop, database removed; Stage 4 walkthrough of FR-1–FR-5, skills, and traceability |

Crash tests distinguish the two failure kinds the SRS names. `FaultInjectionTest` raises a known failure before the commit inside the JVM and checks the rollback. `CrashRecoveryTest` kills a separate writer process during transfers, reopens the file and checks that recovery left whole transactions only, and that retrying with the original keys posts each transfer exactly once.

### 2.1 Test Cases

Representative cases for each requirement group. Every case is an automated test, and every one passed in the run recorded in §6.1. Each test starts from an empty temporary database.

| ID | Requirement | Input / action | Expected result | Automated test |
|----|-------------|----------------|-----------------|----------------|
| TC-01 | FR-1 | Admin funds an INR wallet, the owner transfers part of it, both are read back | `201` for funding and transfer; two entries per transaction, hash chained to the previous one; balances updated exactly | `LedgerFlowSystemTest.fundTransferAndReadBack` |
| TC-02 | FR-1.4 | Wallet insert fails after its ledger account was inserted | Whole creation rolls back; no orphan account | `SqliteDatabaseTest.walletCreationRollsBackAccountWhenWalletInsertFails` |
| TC-03 | FR-2 | Send the same transfer twice with the same `Idempotency-Key` | Second call returns the stored `201` body with `Idempotency-Replayed: true`; one transaction only | `LedgerFlowSystemTest.replayReturnsIdenticalResponseAndReusedKeyIsRejected` |
| TC-04 | FR-2 | Reuse the key with a different amount | `422 IDEMPOTENCY_KEY_REUSED`; nothing posted | `LedgerFlowSystemTest.replayReturnsIdenticalResponseAndReusedKeyIsRejected` |
| TC-05 | FR-2 | Restart the service, then replay earlier keys | Stored responses returned; no new rows | `IdempotencyRestartTest.replaysAfterRestartAndStateChangesCreateNothing` |
| TC-06 | FR-3 | Many concurrent debits from one wallet whose total exceeds its balance | Balance never negative; ledger stays balanced | `ConcurrencyTest.sharedSourceNeverOverdraws` |
| TC-07 | FR-3 | The same key sent from several threads at once | Exactly one transaction posted | `ConcurrencyTest.sameKeyConcurrentlyPostsOnce` |
| TC-08 | FR-3 | Another connection holds the write lock past the timeout | `StorageBusyException` (`503 STORAGE_BUSY`); a later retry with the same key posts normally | `ConcurrencyTest.heldWriteLockBecomesStorageBusyAndLeavesNoTrace` |
| TC-09 | FR-3, NFR-REL-1 | Failure injected before each persistence step of transfer, funding and reversal | Complete rollback; no partial entries | `FaultInjectionTest` |
| TC-10 | NFR-REL-1 | Writer process killed during transfers, then database reopened and keys retried | Only whole transactions remain; each transfer posted exactly once | `CrashRecoveryTest.killedWriterRecoversAndRetryIsExactlyOnce` |
| TC-11 | FR-4 | Reverse a transfer, then reverse it again | First: mirrored entries, `201`; second: `409 ALREADY_REVERSED` | `LedgerFlowSystemTest.reversalMirrorsOriginalOnceAndOnlyOnce` |
| TC-12 | FR-4 | Read wallet entries with a page size | Newest first; cursor returns the next page without gaps | `LedgerFlowSystemTest.entriesArePagedNewestFirst` |
| TC-13 | FR-5 | Clean ledger, then one deliberate corruption per check | Clean: `CONSISTENT`; each corruption reported by C1 to C7 | `ReconciliationCorruptionTest` |
| TC-14 | FR-5.5 | Reconciliation on consistent, inconsistent and failing snapshots | `200` with status for the first two, `500` when the snapshot fails | `LedgerFlowSystemTest.reconciliationReturns200WhenConsistentAndWhenInconsistent`, `reconciliationReturns500WhenSnapshotExecutionFails` |
| TC-15 | Negative | Transfer above balance, across currencies, to the same wallet, to an unknown wallet | `422 INSUFFICIENT_FUNDS`, `422 CURRENCY_MISMATCH`, `422 SAME_WALLET_TRANSFER`, `404 NOT_FOUND`; nothing written | `LedgerFlowSystemTest.businessRuleRejectionsLeaveNoTrace` |
| TC-16 | Negative, TQ-6 | Amounts as decimals, strings, exponents or out of range | `400 INVALID_AMOUNT` | `RequestValidationSystemTest.amountMustBeAnIntegerTokenInRange` |
| TC-17 | Security, NFR-SEC-3 | SQL injection payloads in login names and fields | Stored and compared as plain data; ledger stays `CONSISTENT` | `RequestValidationSystemTest.sqlInjectionPayloadsAreTreatedAsData` |
| TC-18 | Security, FR-7 | User transfers from another user's wallet; admin key used for a transfer | `403 FORBIDDEN` in both cases | `LedgerFlowSystemTest.foreignSourceIsForbiddenAndAdminCannotTransfer` |
| TC-19 | Security, FR-7 | Five failed logins for one name | Next attempt `429 TOO_MANY_REQUESTS` until the window passes | `ThrottleAndLoggingSystemTest.fifthFailureLocksTheLoginNameUntilTheWindowPasses` |
| TC-20 | FR-7 | Log out, then use the old token; use an expired token | `401 UNAUTHENTICATED` | `LedgerFlowSystemTest.loginLogoutAndExpiry` |
| TC-21 | NFR-DOC-1 | Call all 14 documented operations on the live server | Statuses, headers, error codes and bodies match `docs/api/openapi.yaml` | `OpenApiConformanceSystemTest` |

## 3. Quality Gates in `./mvnw verify`

| Gate | Tool | Fails the build when |
|------|------|----------------------|
| Formatting | Spotless (google-java-format) | any file differs from the formatted version |
| Compiler | `javac -Xlint:all,-processing,-serial -Werror` | any warning in those categories |
| Toolchain and dependency rules | Maven Enforcer | Java is older than 21, Maven is older than 3.9, or transitive dependency versions do not converge |
| Tests | Surefire | any test fails |
| Coverage | JaCoCo `check` | line coverage of `org/ledgerapi/domain/**` + `org/ledgerapi/application/**` is below 85% (NFR-MNT-2) |
| Architecture | `ArchitectureTest` | a layer imports something it must not |

## 4. Continuous Integration

`.github/workflows/ci.yml` runs on every push to `main` and every pull request to `main`. A newer run on the same ref cancels the older one.

| Job | Runs on | Steps |
|-----|---------|-------|
| Build and test | `ubuntu-latest`, `windows-latest` (NFR-POR-1) | Temurin 21, `./mvnw -B verify` (all gates above), then `python scripts/simulate_transfer.py` against the jar just built, then uploads the Surefire and JaCoCo reports |
| Brain, skills, ADRs and lint | `ubuntu-latest` | `validate_skills.py`, `validate_brain.py`, `validate_adrs.py`, `flake8 scripts/`, and a grep that fails on floating-point types in the domain and application packages |
| Secret scan | `ubuntu-latest` | gitleaks over the full history |

Every job starts from a fresh checkout and every database it creates lives in a temporary directory on the runner (TQ-5). Branch protection is not enabled on `main`, so a green run is checked by the reviewer before merging rather than enforced by GitHub (PC-8).

## 5. Running Locally

```bash
./mvnw -B verify                               # everything CI's build job runs, except simulate-transfer
./mvnw -B -q spotless:apply                    # fix formatting
./mvnw -B test -Dtest=OpenApiConformanceSystemTest  # one class
python3 scripts/local_check.py                 # skill local-check
python3 scripts/simulate_transfer.py --build   # skill simulate-transfer
python3 scripts/perf_run.py --workdir /tmp/ledger-perf --out docs/perf  # NFR-PERF-1..5, after ./mvnw -B package
python3 scripts/demo.py                        # Stage 4 walkthrough
python3 scripts/validate_skills.py && python3 scripts/validate_brain.py && python3 scripts/validate_adrs.py
```

## 6. Automated Test Results (2026-11-30, Stage 4)

### 6.1 `./mvnw -B clean verify`

`BUILD SUCCESS` (version `1.0.0`). **163 tests** across 30 test classes, 0 failures, 0 errors, 0 skipped. All coverage checks met.

| Coverage (full bundle) | Covered | Total | Percent |
|------------------------|---------|-------|---------|
| Instructions | 11080 | 11550 | 95.9% |
| Branches | 741 | 844 | 87.8% |
| Lines | 2331 | 2442 | 95.5% |

| Test class | Tests |
|------------|-------|
| `ArchitectureTest` | 4 |
| `application.AuthThrottleTest` | 4 |
| `application.FaultInjectionTest` | 7 |
| `application.HealthServiceTest` | 5 |
| `config.ConfigLoaderTest` | 6 |
| `domain.CanonicalJsonTest` | 10 |
| `domain.CurrencyCodeTest` | 2 |
| `domain.ErrorCodeTest` | 4 |
| `domain.IdentifiersTest` | 2 |
| `domain.LedgerRulesTest` | 5 |
| `domain.MoneyTest` | 5 |
| `domain.RequestFingerprintTest` | 2 |
| `domain.TextAndIdRulesTest` | 5 |
| `domain.TimestampsTest` | 2 |
| `domain.TransactionHasherTest` | 5 |
| `http.BodySchemaTest` | 5 |
| `http.HealthSystemTest` | 7 |
| `http.HttpSupportTest` | 5 |
| `infrastructure.sqlite.SchemaMigratorTest` | 11 |
| `infrastructure.sqlite.SqliteDatabaseTest` | 12 |
| `infrastructure.system.Argon2idPasswordHasherTest` | 3 |
| `integration.ConcurrencyTest` | 4 |
| `integration.CrashRecoveryTest` | 3 |
| `integration.IdempotencyRestartTest` | 1 |
| `integration.ReconciliationCorruptionTest` | 8 |
| `integration.ReconciliationIntegrationTest` | 3 |
| `system.LedgerFlowSystemTest` | 15 |
| `system.OpenApiConformanceSystemTest` | 3 |
| `system.RequestValidationSystemTest` | 10 |
| `system.ThrottleAndLoggingSystemTest` | 5 |

### 6.2 Skills, Validators and the Contract Mutation Check

`simulate-transfer` (25/25 steps), `local-check` and `demo.py` all report `PASS`; `validate_skills.py` (5 skills), `validate_brain.py` (31 notes), `validate_adrs.py` (13 ADRs) and `flake8 scripts/` pass. Outputs are in `docs/skill_evaluations.md` (Stage 4).

| Skill | Path | Evaluated in | Latest result (Stage 4, on `1.0.0`) |
|-------|------|--------------|-------------------------------------|
| `brain-ingest` | `skills/brain/brain-ingest/SKILL.md` | Stages 1, 2, 3, 4 | PASSED |
| `brain-refine` | `skills/brain/brain-refine/SKILL.md` | Stages 2, 3, 4 | PASSED; inbox empty, `validate_brain.py` 31 notes |
| `brain-query` | `skills/brain/brain-query/SKILL.md` | Stages 2, 3, 4 | PASSED; every citation resolves to a vault note |
| `local-check` | `skills/local-check/SKILL.md` | Stages 2, 3, 4 | PASSED; build, tests, start, `/health`, graceful stop, database removed |
| `simulate-transfer` | `skills/simulate-transfer/SKILL.md` | Stages 3, 4 | PASSED; 25/25 steps, exactly one race winner, reconciliation `CONSISTENT` |

`OpenApiConformanceSystemTest` was checked against two deliberate spec mutations. Removing the documented `404` from `GET /users/{userId}` failed it with `returned undocumented status 404`; removing `Wallet.balance` failed it with `$.balance is not documented`. The restored spec is byte-identical to the original and the test passes.


## 7. Performance Results (`NFR-PERF-1` to `NFR-PERF-5`, SRS §6.1)

Every number below comes from one run, recorded in [`perf/perf-results.json`](perf/perf-results.json) and [`perf/console.log`](perf/console.log) (2026-11-30, 14:37 to 14:50). The datasets it started from are described in [`perf/datasets.json`](perf/datasets.json).

### 7.1 Environment and Configuration

| Item | Value |
|------|-------|
| Command | `python3 scripts/perf_run.py --workdir "$WORK" --out "$WORK/out"`, with `WORK` a temporary directory on the ext4 root file system (the copied log shows it as `$WORK`; defaults; nothing else running from this project, no Maven during the run) |
| Fixed seed | `20261129` (base and large datasets, transfer and read load) |
| Code under test | `b2f425f` plus the Stage 4 working tree (group commit, ADR-0013); shaded jar from `./mvnw -B package`, SHA-256 `4ba9426c…b925f96`. The `perf/T-31-performance-runs` branch contains this code; the only later change to `src/main` makes an `Error` thrown by one queued write fail only that write (failure path only, not on the measured path) |
| CPU / RAM | 13th Gen Intel Core i7-1360P, 16 logical CPUs / 7.6 GiB |
| OS / storage | WSL2, kernel `6.18.58.1-microsoft-standard-WSL2`, glibc 2.39; `ext4` on `/dev/sdd` (virtual disk), work directory on that file system |
| JDK | OpenJDK `21.0.13.1`, default JVM options |
| Stack | Javalin `6.7.0`, sqlite-jdbc `3.53.2.1` |
| SQLite | `WAL`, `synchronous=FULL`, `foreign_keys=ON`, `busy_timeout=5000`, `cache_size=-65536`, `temp_store=MEMORY`, `wal_autocheckpoint=10000`, one writer with group commit |
| Load settings | 20 closed-loop clients, 30 s warm-up, 120 s measured, 3 repeats for PERF-3 and PERF-5 |
| Session lifetime | `LEDGER_SESSION_LIFETIME_MINUTES=1440`, set by the harness only, so no session can expire inside a run (the default of 60 minutes is unchanged) |
| Base dataset | 10,000 users, 20,000 wallets, 50,000 transactions, 100,000 entries; 134,479,872 bytes |
| Large dataset | 10,000 users, 20,000 wallets, 500,000 transactions, 1,000,000 entries; 1,240,768,512 bytes |

A run fails if any request returns a 4xx or 5xx, or if any reconciliation is not `CONSISTENT`.

**Machine load.** The laptop was also running other work, so before each measured phase the harness waits until the 1-minute load average is at most 3.0, then records it:

| Phase | Load average before (1, 5, 15 min) |
|-------|------------------------------------|
| PERF-1/2 transfer | 2.64, 4.58, 4.60 |
| PERF-1 wallet read | 2.74, 4.10, 4.43 |
| PERF-3 reconciliation | 2.80, 5.17, 4.97 |
| PERF-5 startup | 2.66, 5.10, 4.94 |
| PERF-4 large dataset | 2.15, 4.74, 4.83 |

**Clock.** Under WSL2 the monotonic clock ran 2.92% slower than wall time during the run (wall 1.0292 s per monotonic second, measured by the harness over the whole run). Latency is timed with `System.nanoTime()`, so the verdicts use each value converted to real time (latency and seconds multiplied by 1.0292, throughput divided by it). The drift left after this correction was at most 0.20 s per phase, so the host was not suspended during any phase.

### 7.2 Results and Verdicts

| Requirement | Target | Measured (monotonic clock) | Real time (used for the verdict) | Errors | Reconciliation after the run | Verdict |
|-------------|--------|----------------------------|----------------------------------|--------|------------------------------|---------|
| `NFR-PERF-1` transfer latency | p95 ≤ 100 ms | 116,585 transfers; p50 14.99 ms, **p95 49.60 ms**, p99 82.84 ms, max 240.50 ms | p95 **51.05 ms** | 0 failures, 0 4xx/5xx | `CONSISTENT`, 364,154 entries, 0 discrepancies | **PASS** |
| `NFR-PERF-1` wallet-read latency | p95 ≤ 50 ms | 406,592 reads; p50 5.37 ms, **p95 11.09 ms**, p99 15.85 ms, max 58.46 ms | p95 **11.41 ms** | 0 failures, 0 4xx/5xx | `CONSISTENT`, 100,000 entries, 0 discrepancies | **PASS** |
| `NFR-PERF-2` throughput | ≥ 100 tx/s, no unexpected errors | **971.5 tx/s** | **943.9 tx/s** | 0 failures, 0 4xx/5xx | `CONSISTENT` (same run as transfer latency) | **PASS** |
| `NFR-PERF-3` reconciliation, 100,000 entries, 3 runs | each < 10 s | 1.307 s, 1.042 s, 1.111 s | **1.345 s, 1.072 s, 1.143 s** | 0 | all 3 `CONSISTENT`, 100,000 entries | **PASS** |
| `NFR-PERF-4` 10k users, 20k wallets, 1M entries | works without code changes | 30 s transfer load (5 s warm-up): 32,036 transfers, 1,067.9 tx/s, p95 27.50 ms | p95 28.30 ms | 0 failures, 0 4xx/5xx | `CONSISTENT`, 1,069,718 entries, 0 discrepancies (18.93 s) | **PASS** |
| `NFR-PERF-5` startup on the 1M-entry dataset, 3 runs | each < 5 s | 2.774 s, 1.856 s, 1.967 s | **2.855 s, 1.910 s, 2.025 s** | 0 | `GET /health` returned 200 each time | **PASS** |

### 7.3 Why Transfers Now Meet `NFR-PERF-1`

With one `fsync` per committed transfer, 20 writers queue behind the disk: by Little's law the mean wait is about 20 clients ÷ commit rate. Group commit (ADR-0013) keeps one writer and `synchronous=FULL` but commits up to 64 queued transfers in one `BEGIN IMMEDIATE` transaction, each in its own savepoint, so one `fsync` covers the whole batch and a failed transfer rolls back only its own savepoint. A request still gets its `201` only after the batch that holds it is durable, so `FR-3.4` and `NFR-REL-1` are unchanged.

### 7.4 Runs Not Recorded

Two earlier full runs on 2026-11-30 used the same jar and datasets and are not used for any number above:

* **Run 1 was discarded.** The host was suspended during the wallet-read phase, the 60-minute sessions expired by the wall clock, and 22,142 reads returned 401. The harness of the time counted only successful requests and still reported PASS. Recorded as defect D-6 in [`defects.md`](defects.md); the harness now fails any run with a 4xx or 5xx, uses a 24-hour session lifetime, and checks for suspends.
* **Run 2 was superseded.** It was clean (no errors, all `CONSISTENT`), but it showed the monotonic clock running about 3% slow. Converted to real time, its first startup measurement was just over the 5 s target, so it would not have passed `NFR-PERF-5`. The clock-rate correction above was added and the run was repeated as the run reported here.

## 8. Known Limits

* **Shared, virtualised host.** The run was on a WSL2 virtual disk on a laptop that had other work running (load averages above). The results show these limits on this machine; a dedicated host would give different absolute numbers.
* **Clock correction.** The real-time values assume the monotonic clock ran at a steady rate over the run. Drift after correction stayed within 0.20 s per phase.
* **Session lifetime for performance runs.** The harness sets a 24-hour session lifetime so that a run cannot cross an expiry. Production keeps the 60-minute default.
* On Windows the scripts cannot send a termination signal, so `terminate()` is a hard kill; the stop step says so. Graceful shutdown (FR-6.3) is checked on the Linux runner, and the in-process close path is covered on both platforms by `HealthSystemTest.restartOnSameDatabaseSucceeds`.
* Durability under power loss depends on the host honouring fsync (assumption A-3). Kill tests prove crash recovery for a process, not for the disk.
