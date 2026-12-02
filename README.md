# Financial Ledger & Digital Wallet API

A standalone backend service for user wallets that records every money movement as a balanced two-entry transaction in an append-only, hash-chained SQLite ledger with idempotent writes and on-demand snapshot reconciliation.

**Specification:** [`docs/srs.pdf`](docs/srs.pdf) · **OpenAPI 3.0.3 Contract:** [`docs/api/openapi.yaml`](docs/api/openapi.yaml) · **Status:** Stage 4 (`1.0.0`)

---

## Core Invariants

1. **Strict double-entry accounting (`BR-4`, `BR-5`, `BR-10`):** Every committed transaction has one `DEBIT` and one `CREDIT` of equal positive amount on distinct accounts of the same currency. Wallet balances stay in `0 .. 2^53 - 1`; per-currency wallet balances plus the `SYSTEM` funding account equal `0`.
2. **Integer minor units only (`BR-1`, `BR-7`, `DC-5`):** Money fields (`amount`, `balance`) are JSON integer tokens in minor units (`1 .. 1,000,000,000,000` per transaction), stored as SQLite `INTEGER` / Java `long`. Decimals, exponents, and numeric strings are rejected with `400 INVALID_AMOUNT`. Large totals, sequences, entry numbers, and cursors are returned as decimal strings (`BR-12`).
3. **Append-only audit trail (`BR-8`, `FR-4.1`, `FR-4.5`):** SQLite `BEFORE UPDATE` and `BEFORE DELETE` triggers block mutations on transactions, entries, and idempotency records. Corrections use explicit `REVERSAL` transactions. Each transaction extends a SHA-256 hash chain over canonical JSON (`ADR-0004`).
4. **Idempotent money movement (`FR-2.2`–`FR-2.10`):** Funding, transfers, and reversals require `Idempotency-Key` (`16..64` chars of `[A-Za-z0-9_-]`), scoped by authenticated principal and verified by canonical SHA-256 request fingerprint. Replays return the stored response with `Idempotency-Replayed: true`; payload mutations return `422 IDEMPOTENCY_KEY_REUSED`.
5. **Serialized ACID writer (`FR-3.1`–`FR-3.7`):** File-backed SQLite runs in `WAL` mode with `synchronous=FULL`, `foreign_keys=ON`, and `busy_timeout=5000`. One fair write lock runs every money-moving operation inside `BEGIN IMMEDIATE`; read-only snapshot connections serve concurrent reads without waiting on the write lock.

---

## Documentation Map

| Topic | Location |
|-------|----------|
| Authoritative SRS | [`docs/srs.pdf`](docs/srs.pdf) |
| Architecture overview | [`docs/design/architecture.md`](docs/design/architecture.md) |
| Data model & ER diagram | [`docs/design/data-model.md`](docs/design/data-model.md) |
| UML class & sequence diagrams | [`docs/design/uml.md`](docs/design/uml.md) |
| OpenAPI 3.0.3 specification | [`docs/api/openapi.yaml`](docs/api/openapi.yaml) |
| Architecture Decision Records | [`docs/adr/README.md`](docs/adr/README.md) (`0001`–`0013`) |
| Development plan & traceability | [`docs/plan.md`](docs/plan.md), [`docs/traceability.md`](docs/traceability.md) |
| Automated test suite | [`tests/README.md`](tests/README.md) (index by category; code in [`src/test/java`](src/test/java)) |
| Testing plan, CI & results | [`docs/testing.md`](docs/testing.md) |
| Defect log & skill evaluations | [`docs/defects.md`](docs/defects.md), [`docs/skill_evaluations.md`](docs/skill_evaluations.md) |
| Contributing & changelog | [`CONTRIBUTING.md`](CONTRIBUTING.md), [`CHANGELOG.md`](CHANGELOG.md) |

---

## User Documentation

### 1. Setup & Quick Start

**Prerequisites:** JDK 21 or later on `PATH` (Maven is installed automatically by the committed Maven Wrapper `./mvnw`, or `mvnw.cmd` on Windows), plus `curl` / Python 3.9+ for scripts.

Build, verify all quality gates, and package the shaded executable jar:

```bash
./mvnw -B verify
```

Generate a 256-bit administrator API key and its SHA-256 hex digest (the server only reads key **hashes**, never raw keys):

```bash
ADMIN_KEY=$(python3 -c 'import secrets; print(secrets.token_urlsafe(32))')
ADMIN_HASH=$(printf '%s' "$ADMIN_KEY" | sha256sum | awk '{print $1}')
```

Start the server on loopback:

```bash
LEDGER_ADMIN_KEYS="ops-admin=${ADMIN_HASH}" \
java -jar target/financial-ledger-api.jar
```

Probe health in another terminal:

```bash
curl -s http://127.0.0.1:8080/api/v1/health
# {"status":"OK","version":"1.0.0","database":"reachable"}
```

Invalid configuration or an incompatible database stops startup immediately with **exit code `2`** without echoing secret values.

### 2. Configuration Reference

All settings come from environment variables (`src/main/java/org/ledgerapi/config/ConfigLoader.java`):

| Variable | Default | Valid Values / Rule |
|----------|---------|---------------------|
| `LEDGER_LISTEN_ADDRESS` | `127.0.0.1` | Non-blank bind address (`NFR-SEC-6` defaults to loopback) |
| `LEDGER_PORT` | `8080` | `0`–`65535` (`0` selects an ephemeral loopback port) |
| `LEDGER_DB_PATH` | `data/ledger.db` | SQLite file path; parent directory is created if absent |
| `LEDGER_CURRENCIES` | `INR:2,USD:2,EUR:2` | Comma-separated `CODE:EXPONENT` (`[A-Z]{3}`, exponent `0`–`18`, unique) |
| `LEDGER_SESSION_LIFETIME_MINUTES` | `60` | `1`–`1440` (absolute session TTL) |
| `LEDGER_ARGON2_MEMORY_KIB` | `19456` | `19456`–`4194304` (19 MiB SRS minimum) |
| `LEDGER_ARGON2_ITERATIONS` | `2` | `2`–`64` |
| `LEDGER_ARGON2_PARALLELISM` | `1` | `1`–`64` |
| `LEDGER_ADMIN_KEYS` | empty | Comma-separated `principalId=sha256hex` (`[A-Za-z0-9_-]{1,64}`, 64 lowercase hex chars, unique hashes) |
| `LEDGER_TRUSTED_PROXIES` | empty | Comma-separated proxy IP addresses allowed to supply `X-Forwarded-For` |
| `LEDGER_READ_POOL_SIZE` | `8` | `1`–`64` read-only WAL snapshot connections |
| `LEDGER_LOCK_TIMEOUT_MS` | `5000` | `1`–`60000` milliseconds before returning `503 STORAGE_BUSY` |

> **Currency metadata stability (`FR-6.4`):** Persisted currencies and their exponents are checked against `LEDGER_CURRENCIES` at startup. Adding a new currency creates its `SYSTEM` account atomically; removing an existing currency or changing an exponent is refused with exit code `2`.

### 3. Authentication, Roles & Ownership

* **Registration & login (`FR-1.1`, `FR-7.1`):** `POST /api/v1/users` creates a `USER` account (never an admin) with Argon2id password hashing (`displayName` 1–100 chars, `loginName` `^[a-z0-9_-]{3,64}$`, `password` 12–128 chars). `POST /api/v1/auth/login` verifies credentials and returns a 256-bit opaque Bearer `accessToken` stored in SQLite only as SHA-256 (`Cache-Control: no-store`). Invalid logins always return a generic `401 UNAUTHENTICATED`.
* **Session revocation (`FR-7.2`, `FR-7.3`):** Multiple device sessions can coexist for a user. `POST /api/v1/auth/logout` revokes the current token; `POST /api/v1/auth/logout-all` revokes every active session of that user. Revoked or expired tokens return `401 UNAUTHENTICATED` without affecting ledger or idempotency state.
* **Throttling (`NFR-SEC-9`):** Bounded in-memory sliding windows (15 minutes) limit failed logins to **5 per `loginName`** and **20 per source IP**, and registrations to **10 per source IP**. Exceeding any limit returns `429 TOO_MANY_REQUESTS` with `Retry-After`. `X-Forwarded-For` is trusted only when the TCP peer is in `LEDGER_TRUSTED_PROXIES`.
* **Role & ownership matrix (`FR-7.4`, `NFR-SEC-7`, `NFR-API-5`):**
  * Sending both `Authorization: Bearer ...` and `X-API-Key` is rejected with `401 UNAUTHENTICATED`.
  * **USER** sessions can create/read only their own wallets, read their own user profile, initiate transfers only from wallets they own, read transactions involving one of their wallets, and log out. Calling any `/admin/*` route or another user's resource returns `403 FORBIDDEN`.
  * **ADMIN** keys (`X-API-Key`) can fund wallets, reverse transactions, run reconciliation, read any user/wallet/transaction, and create wallets for existing users. Calling `POST /api/v1/transfers`, `POST /api/v1/auth/logout`, or `POST /api/v1/auth/logout-all` with an admin key returns `403 FORBIDDEN`.

### 4. API Walkthrough (`curl` Examples)

Every request/response uses `application/json` (UTF-8, max body 16,384 bytes; unknown fields and duplicate keys are rejected) and returns `X-Request-Id`. Base URL: `http://127.0.0.1:8080/api/v1`.

```bash
BASE="http://127.0.0.1:8080/api/v1"

# 1. Health check (unauthenticated)
curl -fsS "$BASE/health"

# 2. Register Alice and Bob, then log in
ALICE_ID=$(curl -fsS -X POST "$BASE/users" \
  -H "Content-Type: application/json" \
  -d '{"displayName":"Alice","loginName":"alice_demo","password":"correct horse battery"}' \
  | python3 -c "import json,sys; print(json.load(sys.stdin)['userId'])")

BOB_ID=$(curl -fsS -X POST "$BASE/users" \
  -H "Content-Type: application/json" \
  -d '{"displayName":"Bob","loginName":"bob_demo","password":"correct horse battery"}' \
  | python3 -c "import json,sys; print(json.load(sys.stdin)['userId'])")

ALICE_TOKEN=$(curl -fsS -X POST "$BASE/auth/login" \
  -H "Content-Type: application/json" \
  -d '{"loginName":"alice_demo","password":"correct horse battery"}' \
  | python3 -c "import json,sys; print(json.load(sys.stdin)['accessToken'])")

# 3. Create INR wallets (balance starts at 0)
ALICE_WALLET=$(curl -fsS -X POST "$BASE/users/$ALICE_ID/wallets" \
  -H "Authorization: Bearer $ALICE_TOKEN" \
  -H "Content-Type: application/json" \
  -d '{"currency":"INR"}' \
  | python3 -c "import json,sys; print(json.load(sys.stdin)['walletId'])")

BOB_TOKEN=$(curl -fsS -X POST "$BASE/auth/login" \
  -H "Content-Type: application/json" \
  -d '{"loginName":"bob_demo","password":"correct horse battery"}' \
  | python3 -c "import json,sys; print(json.load(sys.stdin)['accessToken'])")

BOB_WALLET=$(curl -fsS -X POST "$BASE/users/$BOB_ID/wallets" \
  -H "Authorization: Bearer $BOB_TOKEN" \
  -H "Content-Type: application/json" \
  -d '{"currency":"INR"}' \
  | python3 -c "import json,sys; print(json.load(sys.stdin)['walletId'])")

# 4. Read user profile with wallets in one snapshot
curl -fsS -H "Authorization: Bearer $ALICE_TOKEN" "$BASE/users/$ALICE_ID"

# 5. Admin funds Alice's wallet with 10,000 minor units (INR 100.00)
curl -fsS -X POST "$BASE/admin/wallets/$ALICE_WALLET/funding" \
  -H "X-API-Key: $ADMIN_KEY" \
  -H "Idempotency-Key: demo-fund-alice-0001" \
  -H "Content-Type: application/json" \
  -d '{"amount":10000,"currency":"INR"}'

# 6. Alice transfers 2,500 minor units to Bob (idempotent)
TX_ID=$(curl -fsS -X POST "$BASE/transfers" \
  -H "Authorization: Bearer $ALICE_TOKEN" \
  -H "Idempotency-Key: demo-transfer-000001" \
  -H "Content-Type: application/json" \
  -d "{\"sourceWalletId\":\"$ALICE_WALLET\",\"destinationWalletId\":\"$BOB_WALLET\",\"amount\":2500,\"currency\":\"INR\",\"reference\":\"rent-nov\"}" \
  | python3 -c "import json,sys; print(json.load(sys.stdin)['transactionId'])")

# 7. Idempotent replay (returns stored 201 and header Idempotency-Replayed: true)
curl -fsSi -X POST "$BASE/transfers" \
  -H "Authorization: Bearer $ALICE_TOKEN" \
  -H "Idempotency-Key: demo-transfer-000001" \
  -H "Content-Type: application/json" \
  -d "{\"sourceWalletId\":\"$ALICE_WALLET\",\"destinationWalletId\":\"$BOB_WALLET\",\"amount\":2500,\"currency\":\"INR\",\"reference\":\"rent-nov\"}"

# 8. Mutated payload with same key -> HTTP 422 IDEMPOTENCY_KEY_REUSED
curl -s -o /dev/null -w "%{http_code}\n" -X POST "$BASE/transfers" \
  -H "Authorization: Bearer $ALICE_TOKEN" \
  -H "Idempotency-Key: demo-transfer-000001" \
  -H "Content-Type: application/json" \
  -d "{\"sourceWalletId\":\"$ALICE_WALLET\",\"destinationWalletId\":\"$BOB_WALLET\",\"amount\":2600,\"currency\":\"INR\",\"reference\":\"rent-nov\"}"

# 9. Read wallet balance & cursor-paginated entries
curl -fsS -H "Authorization: Bearer $ALICE_TOKEN" "$BASE/wallets/$ALICE_WALLET"
curl -fsS -H "Authorization: Bearer $ALICE_TOKEN" "$BASE/wallets/$ALICE_WALLET/entries?limit=25"

# 10. Admin reverses the transfer (omitting body fingerprints as reason = null)
curl -fsS -X POST "$BASE/admin/transactions/$TX_ID/reversal" \
  -H "X-API-Key: $ADMIN_KEY" \
  -H "Idempotency-Key: demo-reverse-0000001"

# 11. Transaction lookup now shows reversedBy populated
curl -fsS -H "Authorization: Bearer $ALICE_TOKEN" "$BASE/transactions/$TX_ID"

# 12. Admin reconciliation (single snapshot, C1-C7)
curl -fsS -H "X-API-Key: $ADMIN_KEY" "$BASE/admin/reconciliation"

# 13. Logout revokes Alice's session
curl -fsS -o /dev/null -w "%{http_code}\n" -X POST "$BASE/auth/logout" \
  -H "Authorization: Bearer $ALICE_TOKEN"
```

### 5. Idempotency Scope & Key Rotation

* **Scope:** `(principalId, Idempotency-Key)`, where `principalId` is `user:<userId>` for end-user sessions and `admin:<principalId>` for administrator keys (`ADR-0005`). Multiple sessions belonging to the same user share the same idempotency namespace (`FR-7.2`).
* **Retention:** Records are committed inside the same `BEGIN IMMEDIATE` transaction as ledger writes, never deleted (`BR-8`), and remain valid across server restarts, session revocations (`FR-7.3`), and subsequent wallet balance changes (`FR-2.6`). Failed/rejected requests never record a key, so the client may fix the request and reuse the key.
* **Admin key rotation (`SRS §4.6`, `NFR-REL-4`):** To rotate an administrator's raw API key without breaking idempotency history, keep the same `principalId` in `LEDGER_ADMIN_KEYS` and replace only its `<sha256hex>` digest (or temporarily include both `<principalId>=<newHash>` and an overlap principal if needed; note `ConfigLoader` enforces unique hashes and allows multiple entries).

### 6. Error Envelope & Codes

All errors follow `{"error":{"code":"...","message":"..."}}` with optional `"details":[{"field":"...","rule":"..."}]` (`NFR-DOC-3`):

| HTTP | Code | Meaning |
|------|------|---------|
| `400` | `VALIDATION_ERROR` | Malformed JSON, unknown/duplicate/missing field, bad type, text length/control char, or bad query param |
| `400` | `INVALID_AMOUNT` | Zero, negative, decimal, exponent, string, or out-of-range amount (`1 .. 10^12`) |
| `400` | `MALFORMED_ID` | Path or body identifier is not lowercase UUID v4 |
| `400` | `MISSING_IDEMPOTENCY_KEY` | Required `Idempotency-Key` header is missing |
| `400` | `INVALID_IDEMPOTENCY_KEY` | Duplicate header or outside `^[A-Za-z0-9_-]{16,64}$` |
| `400` | `UNSUPPORTED_CURRENCY` | Currency is well-formed `[A-Z]{3}` but not in `LEDGER_CURRENCIES` |
| `401` | `UNAUTHENTICATED` | Missing, malformed, ambiguous, expired, or revoked credential, or wrong login credentials |
| `403` | `FORBIDDEN` | Insufficient role or failed server-side resource ownership check |
| `404` | `NOT_FOUND` | Unknown route or target user/wallet/transaction does not exist |
| `405` | `METHOD_NOT_ALLOWED` | Valid route called with an unsupported HTTP method (includes `Allow` header) |
| `409` | `LOGIN_ALREADY_EXISTS` | Duplicate `loginName` on `POST /users` |
| `409` | `WALLET_ALREADY_EXISTS` | User already owns a wallet in that currency |
| `409` | `ALREADY_REVERSED` | Target transaction was already reversed |
| `413` | `PAYLOAD_TOO_LARGE` | Request body exceeds `16,384` bytes |
| `415` | `UNSUPPORTED_MEDIA_TYPE` | Non-empty request body without `application/json` UTF-8 `Content-Type` |
| `422` | `INSUFFICIENT_FUNDS` | Debited wallet has insufficient balance |
| `422` | `CURRENCY_MISMATCH` | Wallet currency does not match request/source/destination currency |
| `422` | `SAME_WALLET_TRANSFER` | Source and destination wallets are identical |
| `422` | `BALANCE_LIMIT_EXCEEDED` | Credited wallet balance would exceed `9,007,199,254,740,991` (`2^53 - 1`) |
| `422` | `NUMERIC_LIMIT_EXCEEDED` | System account balance would overflow signed 64-bit integer range |
| `422` | `IDEMPOTENCY_KEY_REUSED` | `Idempotency-Key` already committed with a different request fingerprint |
| `422` | `REVERSAL_NOT_ALLOWED` | Attempted reversal of a `REVERSAL` transaction |
| `429` | `TOO_MANY_REQUESTS` | Auth or registration rate window exceeded (includes `Retry-After`) |
| `500` | `INTERNAL_ERROR` | Unexpected server/database execution failure |
| `503` | `STORAGE_BUSY` | Write lock timeout (includes `Retry-After: 1`; safe to retry with same key) |
| `503` | `DATABASE_UNAVAILABLE` | `GET /health` database probe failed (`status: DEGRADED`) |

### 7. Security, TLS Deployment & Integrity Limitations

* **Non-loopback TLS (`NFR-SEC-6`, `NFR-SEC-8`):** By default the service binds strictly to `127.0.0.1` over plain HTTP for local use and testing. For any deployment reachable across a network, terminate **HTTPS with TLS 1.2 or later** and valid certificate verification at a reverse proxy in front of the service (`LEDGER_LISTEN_ADDRESS=127.0.0.1` behind the proxy), and add the proxy IP to `LEDGER_TRUSTED_PROXIES` only if forwarding `X-Forwarded-For`. Never place Bearer tokens or `X-API-Key` credentials in URLs or query strings.
* **Audit-trail threat boundary (`SRS §2.7`):** Database triggers block ordinary `UPDATE`/`DELETE` statements, and reconciliation (`C1`–`C7`) detects balance tampering, sequence/entry gaps, and broken hashes. Neither protects against a privileged host/database operator who drops triggers and rewrites an entire self-consistent hash chain, nor detects truncation of a valid suffix without an external chain-head checkpoint.
* **Crash vs. power-loss durability (`A-3`, `NFR-REL-1`):** SQLite `WAL` with `synchronous=FULL` requests host `fsync` before returning `201`. Process-kill crash tests verify recovery from abrupt process termination; physical power-loss durability additionally depends on the host OS and storage controller honoring `fsync`.

---

## Developer Documentation

### 1. Build, Quality Gates & Coverage Scope (`ADR-0011`)

```bash
./mvnw -B verify               # Enforcer, Spotless, compile (-Werror), all JUnit tests, JaCoCo gate, shaded jar
./mvnw -B -q spotless:apply    # Auto-format Java sources with google-java-format 1.28.0
./mvnw -B test -Dtest=OpenApiConformanceSystemTest   # Run a single test class
```

| Gate | Configuration (`pom.xml`) | Rule |
|------|---------------------------|------|
| Toolchain & convergence | `maven-enforcer-plugin` `3.6.2` | Java ≥ 21, Maven ≥ 3.9, dependency convergence enforced |
| Formatting | `spotless-maven-plugin` `2.46.1` | Google Java Format `1.28.0`, unused imports removed |
| Static checks | `maven-compiler-plugin` `3.14.1` | `--release 21`, `-Xlint:all,-processing,-serial -Werror` |
| Coverage gate (`NFR-MNT-2`) | `jacoco-maven-plugin` `0.8.14` | **Included:** `org/ledgerapi/domain/**` and `org/ledgerapi/application/**` (**≥ 85% line coverage**). **Excluded from gate:** `config`, `provider`, `infrastructure`, `http`, `Main`, `LedgerApplication` (covered by integration & HTTP system tests; full-bundle report also generated at `target/site/jacoco/`) |
| Packaging | `maven-shade-plugin` `3.6.2` | Builds runnable `target/financial-ledger-api.jar` (`org.ledgerapi.Main`) |

### 2. Architecture & Provider Ports (`ADR-0002`, `NFR-MNT-1`)

Source packages under `src/main/java/org/ledgerapi/` obey strict inward dependencies enforced by `ArchitectureTest`:

* `domain`: Pure value types (`Money`, `CurrencyCode`, `CanonicalJson`, `RequestFingerprint`, `TransactionHasher`, `LedgerRules`, `ErrorCode`, `Timestamps`, `TextRules`, `Ids`). Depends on JDK standard library only; zero HTTP, JDBC, SQLite, or floating-point types.
* `application`: Use-case services (`UserService`, `AuthService`, `AuthThrottle`, `WalletService`, `FundingService`, `TransferService`, `ReversalService`, `TransactionService`, `ReconciliationService`, `HealthService`, `TransactionPoster`, `IdempotencyGuard`). Depends only on `domain` and `provider`.
* `provider`: Technology-free interfaces (`LedgerStore`, `LedgerUnit`, `LedgerSnapshot`, `ClockProvider`, `IdGenerator`, `HashProvider`, `PasswordHasher`, `TokenGenerator`, `StorageProbe`). Tests swap deterministic implementations (`FixedClock`, `SequentialIds`, `FastPasswordHasher`) without changing business code.
* `infrastructure.sqlite`: `SqliteDatabase`, `SchemaMigrator` (executes `src/main/resources/db/V1__initial_schema.sql`), `SqliteLedgerStore`, `SqliteLedgerUnit` (bound SQL parameters only).
* `infrastructure.system`: `SystemClock`, `RandomUuidGenerator`, `Sha256HashProvider`, `Argon2idPasswordHasher` (BouncyCastle), `SecureRandomTokenGenerator`.
* `http`: Javalin `HttpApi`, `LedgerRoutes`, `Endpoint`, `BodySchema`, `JsonBody`, `HealthHandler`, `ErrorResponses`, `RequestIds`, `ClientAddress`, `LogSanitizer`, `RouteTable`.

### 3. Database Settings (`ADR-0003`, `ADR-0007`, `ADR-0013`)

* **Writer connection:** `journal_mode=WAL`, `synchronous=FULL`, `foreign_keys=ON`, `busy_timeout=5000`, `TransactionMode.IMMEDIATE`, guarded by fair `ReentrantLock(true)` with configurable `lockTimeout`.
* **Group commit (`ADR-0013`):** writes queued while the writer is busy run in one `BEGIN IMMEDIATE` transaction (up to 64), each in its own `SAVEPOINT`, and share one commit and fsync. A rejected write rolls back only its savepoint; a caller gets its response only after the commit holding its changes.
* **All connections:** `cache_size=-65536` (64 MiB), `temp_store=MEMORY`, prepared statements cached per connection; the writer also sets `wal_autocheckpoint=10000`.
* **Reader pool:** Read-only connections (`TransactionMode.DEFERRED`, `synchronous=FULL`, `foreign_keys=ON`, `busy_timeout=5000`) serving isolated WAL snapshots without acquiring the write lock.
* **Schema V1:** `schema_info`, `currency`, `app_user`, `user_session`, `account`, `wallet`, `ledger_transaction`, `ledger_entry`, `idempotency_record`, plus `CHECK` constraints, composite `(account_id, currency)` foreign keys, partial unique `SYSTEM` index, and append-only triggers.

### 4. Test Suites, Benchmarks & Validators

* **JUnit 5 suites (`./mvnw -B verify`):** Unit (`TQ-1`), SQLite integration / fault injection / multi-process crash kill / contention (`TQ-2`, `FR-3.8`), HTTP system & negative (`TQ-3`, `TQ-4`), live OpenAPI 3.0.3 conformance (`OpenApiConformanceSystemTest`, `NFR-DOC-1`), architecture rules (`ArchitectureTest`), and reconciliation C1–C7 clean + corrupted DB tests (`FR-5.6`). Every test creates a fresh temporary database in `@TempDir` (`TQ-5`).
* **End-to-end & performance scripts:**
  ```bash
  python3 scripts/local_check.py                     # SK-2: build, verify, start, /health, stop, cleanup
  python3 scripts/simulate_transfer.py               # SK-3: end-to-end money movement, race, reversal, recon
  python3 scripts/perf_run.py --workdir /tmp/ledger-perf --out docs/perf  # T-31: NFR-PERF-1..5, seed 20261129
  python3 scripts/demo.py                            # Stage 4 full demo & traceability walkthrough
  ```
* **Second Brain & governance validators:**
  ```bash
  python3 scripts/validate_brain.py                  # PARA layout, frontmatter, status, [[wikilinks]]
  python3 scripts/validate_skills.py                 # SK-1 / SK-8 frontmatter & secret scan across skills/
  python3 scripts/validate_adrs.py                   # SB-3 ADR numbering, sections & brain citations
  ```

### 5. Second Brain & Agent Skills

`brain/` is an Obsidian PARA vault rooted at [`brain/index.md`](brain/index.md) with chronological entries in [`brain/log.md`](brain/log.md). All five registered skills under `skills/` follow the `agentskills.io` format: `brain-ingest`, `brain-refine`, `brain-query`, `local-check`, and `simulate-transfer`.
