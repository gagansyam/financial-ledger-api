# Automated Test Suite

The test code lives in [`src/test/java/org/ledgerapi`](../src/test/java/org/ledgerapi), the standard Maven test location, so `./mvnw verify` compiles and runs it with no extra configuration. This page is the index: it lists every test class by category. The plan, test cases and results are in [`docs/testing.md`](../docs/testing.md), and the requirement-to-test mapping is in [`docs/traceability.md`](../docs/traceability.md).

```bash
./mvnw -B clean verify          # all 163 tests, coverage gate, formatting, architecture rules
./mvnw -B test -Dtest=LedgerFlowSystemTest   # one class
```

## Isolated test database

No test touches a shared database. Each test gets its own JUnit `@TempDir` folder holding a fresh file-backed SQLite database (`ledger.db`, WAL mode), and the folder is deleted afterwards (TQ-5). The fixtures in [`testing/`](../src/test/java/org/ledgerapi/testing) make results deterministic:

| Fixture | Purpose |
|---------|---------|
| `TestServer` | Starts the real HTTP server against a temporary database, with a test admin key |
| `ServiceFixture` | Wires the application services to a temporary database, optionally wrapping the store to inject faults |
| `FixedClock`, `SequentialIds` | Fixed time and predictable identifiers, so hashes and responses can be compared exactly |
| `FastPasswordHasher` | Cheap stand-in for Argon2id so authentication tests stay fast (`Argon2idPasswordHasherTest` covers the real one) |
| `TestConfigs` | Valid configuration objects for each test |

## Unit tests (TQ-1)

| Class | What it checks |
|-------|----------------|
| `domain/MoneyTest`, `LedgerRulesTest` | Minor-unit limits, overflow, balance and amount rules |
| `domain/CurrencyCodeTest`, `IdentifiersTest`, `TextAndIdRulesTest`, `TimestampsTest` | Value object validation |
| `domain/CanonicalJsonTest`, `RequestFingerprintTest`, `TransactionHasherTest` | Canonical JSON, idempotency fingerprints, known-answer hash vector |
| `domain/ErrorCodeTest` | Error catalogue codes and HTTP statuses |
| `http/BodySchemaTest`, `HttpSupportTest` | Body parsing, exact integer amounts, header handling |
| `config/ConfigLoaderTest` | Environment validation and fail-fast startup |
| `application/HealthServiceTest`, `AuthThrottleTest` | Health status and login/registration throttling windows |
| `infrastructure/system/Argon2idPasswordHasherTest` | Real Argon2id hashing and verification |

## Integration tests (TQ-2)

| Class | What it checks |
|-------|----------------|
| `infrastructure/sqlite/SqliteDatabaseTest` | Transactions, atomic wallet creation (FR-1.4), group commit with per-write savepoints |
| `infrastructure/sqlite/SchemaMigratorTest` | Schema creation, constraints and append-only triggers |
| `application/FaultInjectionTest` | A failure before each persistence step rolls back transfers, funding and reversals completely |
| `integration/CrashRecoveryTest` | A writer process killed mid-transfer; the reopened database is consistent and a retry posts exactly once |
| `integration/IdempotencyRestartTest` | Replays after a restart return the stored response and create nothing |
| `integration/ConcurrencyTest` | Shared source never overdraws, same key posts once, a held write lock gives `STORAGE_BUSY` with no trace |
| `integration/ReconciliationIntegrationTest` | Empty, concurrently written and very large ledgers; totals beyond 2^53 are exact |
| `integration/ReconciliationCorruptionTest` | One deliberate corruption per check; C1 to C7 each report it |

## System tests over real HTTP (TQ-3, FR-1 to FR-5)

| Requirement | Tests in `system/LedgerFlowSystemTest` and others |
|-------------|----------------------------------------------------|
| FR-1 Wallets and funding | `fundTransferAndReadBack`, `walletRules`, `fundingRules`, `registrationReturnsPublicProfileWithoutSecrets` |
| FR-2 Idempotent transfers | `replayReturnsIdenticalResponseAndReusedKeyIsRejected`, `businessRuleRejectionsLeaveNoTrace` |
| FR-3 Concurrency | `integration/ConcurrencyTest` against the same store; `http/HealthSystemTest.restartOnSameDatabaseSucceeds` |
| FR-4 Audit trail | `reversalMirrorsOriginalOnceAndOnlyOnce`, `reversalNeedingFundsTheDestinationNoLongerHasIsRejected`, `entriesArePagedNewestFirst` |
| FR-5 Reconciliation | `reconciliationReturns200WhenConsistentAndWhenInconsistent`, `reconciliationReturns500WhenSnapshotExecutionFails` |
| FR-6 Operation | `http/HealthSystemTest` (health, request IDs, 404/405 envelopes, request log) |
| FR-7 Authentication | `loginLogoutAndExpiry`, `logoutAllRevokesEverySessionOfTheUser`, `badCredentialsAreGeneric` |
| API contract (NFR-DOC-1) | `system/OpenApiConformanceSystemTest`: all 14 operations against `docs/api/openapi.yaml` |

## Negative tests (TQ-4, TQ-6)

| Class | What it checks |
|-------|----------------|
| `system/RequestValidationSystemTest` | Amounts must be integer tokens in range, structural errors with details, identifier and idempotency header rules, media type then size then authentication order, registration field rules |
| `system/LedgerFlowSystemTest` | `businessRuleRejectionsLeaveNoTrace` (insufficient funds, currency mismatch, same-wallet transfer, unknown wallet, each leaving no trace); `reversalMirrorsOriginalOnceAndOnlyOnce` (second reversal rejected) |
| `ArchitectureTest` | No `float` or `double` in the money layers |

## Security tests (SRS §8.1, NFR-SEC)

| Class | What it checks |
|-------|----------------|
| `system/RequestValidationSystemTest` | `sqlInjectionPayloadsAreTreatedAsData` (NFR-SEC-3), `authenticationHeadersMustBeUnambiguous`, `roleIsCheckedBeforeBody`, `errorsNeverLeakInternals` |
| `system/LedgerFlowSystemTest` | `foreignSourceIsForbiddenAndAdminCannotTransfer` (ownership and admin separation), expired and revoked sessions, generic bad-credential errors |
| `system/ThrottleAndLoggingSystemTest` | Login lockout after five failures, registration limit per address, `X-Forwarded-For` trusted only from a trusted proxy, logs carry no secrets |
| `http/HttpSupportTest`, `config/ConfigLoaderTest` | Request ID replacement, log sanitising of control characters, weak password-hash settings and invalid admin keys rejected without echoing them |

## Architecture (NFR-MNT-1)

`ArchitectureTest` fails the build if the domain imports anything outside the JDK, if the application layer depends on anything but the domain and provider ports, or if a provider port uses a technology type.
