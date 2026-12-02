# UML Diagrams

**Stage:** 2 (Design), updated at Stage 4 · **Requirement:** DC-8 · **Architecture:** [`architecture.md`](architecture.md) · **Schema:** [`data-model.md`](data-model.md)

Class names match the source tree under `src/main/java/org/ledgerapi` at release `v1.0.0`. Every class shown exists; nested records such as `TransferService.TransferRequest` appear inside their owner. A material change to any class or flow shown here must update this file in the same pull request (DC-8).

---

## 1. Class Diagram

### 1.1 Domain

```mermaid
classDiagram
    direction LR
    class ErrorCode {
        <<enumeration>>
        VALIDATION_ERROR
        INVALID_AMOUNT
        MALFORMED_ID
        MISSING_IDEMPOTENCY_KEY
        INVALID_IDEMPOTENCY_KEY
        UNSUPPORTED_CURRENCY
        UNAUTHENTICATED
        FORBIDDEN
        NOT_FOUND
        METHOD_NOT_ALLOWED
        LOGIN_ALREADY_EXISTS
        WALLET_ALREADY_EXISTS
        ALREADY_REVERSED
        PAYLOAD_TOO_LARGE
        UNSUPPORTED_MEDIA_TYPE
        INSUFFICIENT_FUNDS
        CURRENCY_MISMATCH
        SAME_WALLET_TRANSFER
        BALANCE_LIMIT_EXCEEDED
        NUMERIC_LIMIT_EXCEEDED
        IDEMPOTENCY_KEY_REUSED
        REVERSAL_NOT_ALLOWED
        TOO_MANY_REQUESTS
        STORAGE_BUSY
        DATABASE_UNAVAILABLE
        INTERNAL_ERROR
        +httpStatus() int
    }
    class LedgerException {
        +code() ErrorCode
        +details() List~FieldError~
    }
    class FieldError {
        <<record>>
        field, rule
    }
    LedgerException --> ErrorCode
    LedgerException --> "0..*" FieldError

    class User {
        <<record>>
        userId, loginName, displayName, passwordHash, createdAt
    }
    class Wallet {
        <<record>>
        walletId, userId, currency, long balance, createdAt
    }
    class Account {
        <<record>>
        accountId, AccountKind kind, currency, long balance
        +isWallet() boolean
    }
    class AccountKind {
        <<enumeration>>
        WALLET
        SYSTEM
    }
    class LedgerTransaction {
        <<record>>
        transactionId, long sequence, TransactionType type
        sourceAccountId, destinationAccountId, long amount, currency
        reference, reason, reversalOf, createdAt, previousHash, hash
        +touches(accountId) boolean
    }
    class TransactionType {
        <<enumeration>>
        FUNDING
        TRANSFER
        REVERSAL
    }
    class Entry {
        <<record>>
        long entryNumber, transactionId, accountId
        Direction direction, long amount, currency, createdAt
    }
    class Direction {
        <<enumeration>>
        DEBIT
        CREDIT
    }
    class Session {
        <<record>>
        sessionId, userId, tokenHash, createdAt, expiresAt, revokedAt
        +isActiveAt(Instant) boolean
    }
    class IdempotencyRecord {
        <<record>>
        principalId, idempotencyKey, fingerprint
        responseStatus, responseBody, transactionId, createdAt
    }
    class Principal {
        <<record>>
        Role role, id, sessionId
        +user(userId, sessionId) Principal$
        +admin(principalId) Principal$
        +isAdmin() boolean
        +idempotencyPrincipal() String
    }
    class Role {
        <<enumeration>>
        USER
        ADMIN
    }
    Account --> AccountKind
    LedgerTransaction --> TransactionType
    LedgerTransaction *-- "2" Entry
    Entry --> Direction
    Principal --> Role

    class Money {
        <<record>>
        long minorUnits, CurrencyCode currency
        +transactionAmount(long, CurrencyCode) Money$
        +walletBalance(long, CurrencyCode) Money$
        +creditWallet(Money) Money
        +debitWallet(Money) Money
    }
    class CurrencyCode {
        <<record>>
        code
        +of(String) CurrencyCode$
        +isWellFormed(String) boolean$
    }
    class LedgerRules {
        +MAX_AMOUNT long$
        +MAX_WALLET_BALANCE long$
        +isValidAmount(long) boolean$
        +apply(Account debited, Account credited, long) Postings$
    }
    class CanonicalJson {
        +canonical(Object) String$
        +write(Object) String$
    }
    class TransactionHasher {
        +canonicalInput(LedgerTransaction) String$
        +canonicalInput(HashInput) String$
    }
    class RequestFingerprint {
        +transfer(source, destination, amount, currency, reference) String$
        +funding(walletId, amount, currency) String$
        +reversal(transactionId, reason) String$
    }
    class Ids {
        +isValid(String) boolean$
        +require(field, value) String$
    }
    class Identifiers {
        +requireIdempotencyKey(String) String$
    }
    class TextRules {
        +isWellFormed(String) boolean$
        +isPlainText(text, min, max) boolean$
    }
    class Timestamps {
        +format(Instant) String$
        +parse(String) Instant$
    }
    Money --> CurrencyCode
    LedgerRules ..> Account
    TransactionHasher ..> CanonicalJson
    TransactionHasher ..> LedgerTransaction
    RequestFingerprint ..> CanonicalJson
```

### 1.2 Provider ports and their adapters

```mermaid
classDiagram
    direction LR
    class ClockProvider {
        <<interface>>
        +now() Instant
    }
    class IdGenerator {
        <<interface>>
        +newId() String
    }
    class HashProvider {
        <<interface>>
        +sha256Hex(byte[]) String
    }
    class PasswordHasher {
        <<interface>>
        +hash(String) String
        +verify(String, String) boolean
    }
    class TokenGenerator {
        <<interface>>
        +newToken() String
    }
    class StorageProbe {
        <<interface>>
        +isReachable() boolean
    }
    class LedgerStore {
        <<interface>>
        +write(Work~T~) T
        +read(Work~T~) T
    }
    class LedgerUnit {
        <<interface>>
        +findUser / findUserByLogin / insertUser
        +insertSession / findSessionByTokenHash
        +revokeSession / revokeAllSessions
        +isCurrencySupported(currency) boolean
        +findAccount / findSystemAccount
        +findWallet / findWalletByUserAndCurrency / walletsOfUser / insertWallet
        +updateBalance(accountId, long)
        +head() LedgerHead
        +insertTransaction / findTransaction / findReversalOf
        +entriesOf(accountId, before, limit) List~Entry~
        +isTransactionVisibleTo(transactionId, userId) boolean
        +findIdempotency / insertIdempotency
        +snapshot() LedgerSnapshot
    }
    class LedgerSnapshot {
        <<record>>
        currencies, accounts, transactions, entries
    }
    class StorageException
    class StorageBusyException
    StorageBusyException --|> StorageException
    LedgerStore ..> LedgerUnit : Work runs with
    LedgerUnit ..> LedgerSnapshot

    class SystemClock
    class RandomUuidGenerator
    class Sha256HashProvider
    class Argon2idPasswordHasher
    class SecureRandomTokenGenerator
    class SqliteDatabase {
        -Connection writer
        -BlockingQueue~Connection~ readers
        -ReentrantLock writeLock
        +open(Path, int, Duration) SqliteDatabase$
        +write(Work~T~) T
        +read(Work~T~) T
        +isReachable() boolean
        +close()
    }
    class SqliteLedgerStore {
        +write(Work~T~) T
        +read(Work~T~) T
    }
    class SqliteLedgerUnit
    class SchemaMigrator {
        +migrate(SqliteDatabase, List~CurrencySpec~)
    }
    SystemClock ..|> ClockProvider
    RandomUuidGenerator ..|> IdGenerator
    Sha256HashProvider ..|> HashProvider
    Argon2idPasswordHasher ..|> PasswordHasher
    SecureRandomTokenGenerator ..|> TokenGenerator
    SqliteDatabase ..|> StorageProbe
    SqliteLedgerStore ..|> LedgerStore
    SqliteLedgerUnit ..|> LedgerUnit
    SqliteLedgerStore --> SqliteDatabase
    SqliteLedgerStore ..> SqliteLedgerUnit : creates per transaction
    SchemaMigrator --> SqliteDatabase
    SqliteDatabase ..> StorageBusyException : throws
```

### 1.3 Application, configuration and HTTP

```mermaid
classDiagram
    direction TB
    class Main {
        +main(String[])$
    }
    class LedgerApplication {
        +start(AppConfig) LedgerApplication$
        +port() int
        +close()
    }
    class AppConfig {
        <<record>>
        listenAddress, port, databasePath
        currencies, sessionLifetime, passwordHash
        adminKeys, trustedProxies, readPoolSize, lockTimeout
    }
    class ConfigLoader {
        +fromEnvironment() AppConfig$
        +load(Map) AppConfig$
    }
    class ConfigException
    Main ..> ConfigLoader
    Main ..> LedgerApplication
    ConfigLoader ..> AppConfig
    ConfigLoader ..> ConfigException : throws

    class LedgerServices {
        <<record>>
        health, users, auth, throttle, wallets
        transfers, funding, reversals, transactions, reconciliation
    }
    class HealthService {
        +check() HealthReport
    }
    class AuthService {
        +login(loginName, password, clientIp) LoginResult
        +authenticateSession(token) Principal
        +authenticateAdmin(rawKey) Principal
        +logout(Principal)
        +logoutAll(Principal)
    }
    class AuthThrottle {
        +checkLogin(loginName, ip)
        +recordLoginFailure(loginName, ip)
        +acquireRegistration(ip)
    }
    class UserService {
        +register(displayName, loginName, password) User
        +get(Principal, userId) UserProfile
    }
    class WalletService {
        +create(Principal, userId, currency) Wallet
        +get(Principal, walletId) Wallet
        +entries(Principal, walletId, before, limit) EntryPage
    }
    class TransferService {
        +transfer(Principal, key, TransferRequest) MoneyResult
    }
    class FundingService {
        +fund(Principal, key, walletId, amount, currency) MoneyResult
    }
    class ReversalService {
        +reverse(Principal, key, transactionId, reason) MoneyResult
    }
    class TransactionService {
        +get(Principal, transactionId) String
    }
    class ReconciliationService {
        +reconcile() Report
    }
    class IdempotencyGuard {
        +fingerprint(canonicalInput) String
        +replay(LedgerUnit, principal, key, fingerprint) Optional~MoneyResult~
        +record(LedgerUnit, principal, key, fingerprint, LedgerTransaction) MoneyResult
    }
    class TransactionPoster {
        +post(LedgerUnit, Posting) LedgerTransaction
    }
    class MoneyResult {
        <<record>>
        status, body, replayed, committed
    }
    class TransactionRepresentation {
        +of(LedgerTransaction, reversedBy) Map$
        +json(LedgerTransaction, reversedBy) String$
    }
    class TooManyRequestsException {
        +retryAfterSeconds() long
    }
    class Problems
    class BuildInfo {
        +version() String$
    }
    LedgerServices *-- HealthService
    LedgerServices *-- AuthService
    LedgerServices *-- AuthThrottle
    LedgerServices *-- UserService
    LedgerServices *-- WalletService
    LedgerServices *-- TransferService
    LedgerServices *-- FundingService
    LedgerServices *-- ReversalService
    LedgerServices *-- TransactionService
    LedgerServices *-- ReconciliationService
    AuthService --> AuthThrottle
    AuthThrottle ..> TooManyRequestsException : throws
    TransferService --> IdempotencyGuard
    TransferService --> TransactionPoster
    FundingService --> IdempotencyGuard
    FundingService --> TransactionPoster
    ReversalService --> IdempotencyGuard
    ReversalService --> TransactionPoster
    IdempotencyGuard ..> TransactionRepresentation
    IdempotencyGuard ..> MoneyResult
    TransactionService ..> TransactionRepresentation
    TransferService ..> Problems
    LedgerApplication ..> LedgerServices : wires
    LedgerApplication ..> BuildInfo

    class HttpApi {
        +REQUEST_LOGGER String$
        +create(HealthService) Javalin$
        +create(LedgerServices, trustedProxies) Javalin$
    }
    class LedgerRoutes {
        TRANSACTION_LOGGER String$
        routes() List~Route~
    }
    class Endpoint {
        builder(AuthService, Access, Action) Builder$
        +handle(Context)
    }
    class BodySchema {
        of() BodySchema$
        field(name, Kind) BodySchema
        validate(byte[], optional) Validated
    }
    class JsonBody {
        parse(byte[]) JsonBody$
        get(name) Optional~Member~
    }
    class ClientAddress {
        resolve(peer, forwardedHeaders) String
    }
    class RouteTable {
        +add(method, pathPattern)
        +allowedMethods(path) Set~String~
    }
    class RequestIds {
        +resolve(List~String~ supplied) String$
    }
    class LogSanitizer {
        +path(String) String$
    }
    class ErrorResponses {
        +envelope(ErrorCode, message, details) Map$
        +write(Context, ErrorCode, message, details)$
    }
    class HealthHandler {
        +handle(Context)
    }
    HttpApi --> LedgerRoutes
    HttpApi --> RouteTable
    HttpApi --> RequestIds
    HttpApi --> LogSanitizer
    HttpApi --> ErrorResponses
    HttpApi --> HealthHandler
    LedgerRoutes --> "1..*" Endpoint
    LedgerRoutes --> ClientAddress
    LedgerRoutes --> LedgerServices
    Endpoint --> BodySchema
    Endpoint --> AuthService : authenticates
    BodySchema --> JsonBody
    HealthHandler --> HealthService
    LedgerApplication --> HttpApi
```

The three diagrams show one model; they are split only for readability. Services depend on the `LedgerStore` and `LedgerUnit` ports, never on SQLite classes: `SqliteLedgerStore` runs each `Work` against a fresh `SqliteLedgerUnit` bound to the connection that `SqliteDatabase` hands out. `domain` has no outward arrows except to the JDK; `application` depends on `domain` and the provider ports; `infrastructure` implements the ports; `http` depends on `application` ([ADR-0002](../adr/0002-layered-hexagonal-architecture.md)). `LedgerApplication` is the only class that names concrete adapters.

---

## 2. Sequence Diagrams

### 2.1 New transfer (FR-2.3, FR-3.1, FR-4.5)

```mermaid
sequenceDiagram
    autonumber
    actor C as Client (USER)
    participant H as Endpoint (LedgerRoutes)
    participant T as TransferService
    participant D as LedgerStore (SqliteDatabase)
    participant I as IdempotencyGuard
    participant P as TransactionPoster
    C->>H: POST /api/v1/transfers<br/>Bearer, Idempotency-Key, JSON
    H->>H: media type, bounded body read, X-Request-Id
    H->>H: AuthService.authenticateSession → principal user:<id>
    H->>H: BodySchema.validate (ids, key, amount token)
    H->>T: transfer(principal, key, request)
    T->>T: fingerprint = SHA-256(RequestFingerprint.transfer(...))
    T->>D: write(unit -> execute(...))
    D->>D: tryLock(lockTimeout), queued writes run in one<br/>BEGIN IMMEDIATE, each in its own SAVEPOINT (ADR-0013)
    T->>D: unit.findWallet(source)
    alt source missing / not owned
        T-->>H: 404 NOT_FOUND / 403 FORBIDDEN (savepoint rolled back)
    end
    T->>I: replay(unit, principal, key, fingerprint)
    I-->>T: empty
    T->>T: destination exists, different wallets, currency, LedgerRules.apply (funds, limit)
    T->>P: post(unit, posting)
    P->>D: unit.head() → last sequence, last hash, last entry number
    P->>P: hash = SHA-256(TransactionHasher.canonicalInput)
    P->>D: insertTransaction (transaction + 2 entries)
    P->>D: updateBalance × 2
    T->>I: record(unit, principal, key, fingerprint, tx)
    D->>D: RELEASE savepoint, COMMIT batch, unlock
    T-->>H: MoneyResult(201, body)
    H-->>C: 201 Created + transaction JSON
    H->>H: log ledger.transaction {transactionId, sequence}
```

### 2.2 Replay and key reuse (FR-2.6, FR-2.7)

```mermaid
sequenceDiagram
    autonumber
    actor C as Client
    participant T as TransferService
    participant D as LedgerStore (SqliteDatabase)
    participant I as IdempotencyGuard
    C->>T: same principal + key (retry)
    T->>T: fingerprint
    T->>D: write(work): lock, BEGIN IMMEDIATE
    T->>T: ownership check
    T->>I: replay(unit, principal, key, fingerprint)
    alt fingerprint equal
        I-->>T: stored (201, original body)
        D->>D: COMMIT (nothing written)
        T-->>C: 201 original body + Idempotency-Replayed: true<br/>(new X-Request-Id)
    else fingerprint differs
        I-->>T: throws IDEMPOTENCY_KEY_REUSED
        D->>D: savepoint rolled back
        T-->>C: 422 IDEMPOTENCY_KEY_REUSED
    end
```

A replay is answered before any balance or reversal check, so it succeeds even if the balance has since changed (SRS §4.4). It writes no `ledger.transaction` log record (NFR-OBS-2).

### 2.3 Concurrent debits on one wallet (FR-3.2, FR-3.3)

```mermaid
sequenceDiagram
    autonumber
    actor A as Request A (key k1)
    actor B as Request B (key k2)
    participant L as Fair write lock
    participant DB as SQLite (writer)
    Note over A,B: source balance 100, each debits 60
    A->>L: tryLock
    B->>L: tryLock (waits, fair queue)
    L-->>A: acquired
    A->>DB: BEGIN IMMEDIATE, balance 100 ≥ 60, post, COMMIT
    A->>L: unlock
    L-->>B: acquired
    B->>DB: BEGIN IMMEDIATE, balance 40 < 60
    DB-->>B: ROLLBACK
    B-->>B: 422 INSUFFICIENT_FUNDS (no sequence consumed)
```

### 2.4 Lock timeout (FR-3.5)

```mermaid
sequenceDiagram
    autonumber
    actor C as Client
    participant T as Service
    participant L as Fair write lock
    C->>T: POST (money-moving)
    T->>L: tryLock(LEDGER_LOCK_TIMEOUT_MS)
    L-->>T: false (held by long writer)
    T-->>T: StorageBusyException (work never ran)
    T-->>C: 503 STORAGE_BUSY, Retry-After: 1 (HttpApi)
    Note over C: nothing was written, retry with the same key is safe
```

### 2.5 Funding (FR-1.7)

```mermaid
sequenceDiagram
    autonumber
    actor A as Administrator
    participant H as Endpoint (LedgerRoutes)
    participant F as FundingService
    participant D as LedgerStore (SqliteDatabase)
    A->>H: POST /admin/wallets/{walletId}/funding<br/>X-API-Key, Idempotency-Key, {amount, currency}
    H->>H: AuthService.authenticateAdmin: SHA-256(key) matches LEDGER_ADMIN_KEYS → admin:<principalId>
    H->>F: fund(principal, key, walletId, amount, currency)
    F->>F: fingerprint
    F->>D: write: lock, BEGIN IMMEDIATE
    F->>F: IdempotencyGuard.replay
    F->>F: wallet exists (404), currency supported (400), matches (422), limit (422)
    F->>D: TransactionPoster.post: DEBIT SYSTEM[currency], CREDIT wallet
    F->>D: record idempotency, COMMIT
    F-->>A: 201 FUNDING transaction
```

### 2.6 Reversal (FR-4.2–FR-4.4)

```mermaid
sequenceDiagram
    autonumber
    actor A as Administrator
    participant R as ReversalService
    participant D as LedgerStore (SqliteDatabase)
    A->>R: POST /admin/transactions/{id}/reversal {reason?}
    R->>R: fingerprint
    R->>D: write: lock, BEGIN IMMEDIATE
    R->>R: IdempotencyGuard.replay
    R->>D: load original
    alt missing
        R-->>A: 404 NOT_FOUND
    else original is REVERSAL
        R-->>A: 422 REVERSAL_NOT_ALLOWED
    else already reversed
        R-->>A: 409 ALREADY_REVERSED
    else
        R->>R: mirror: source ↔ destination, same amount/currency
        R->>R: debited wallet funds (SYSTEM exempt), credited limit
        R->>D: post REVERSAL (reversal_of = id), record key, COMMIT
        R-->>A: 201 REVERSAL transaction
    end
```

### 2.7 Login and authenticated request (FR-7.1–FR-7.4)

```mermaid
sequenceDiagram
    autonumber
    actor U as User device
    participant H as Endpoint (LedgerRoutes)
    participant S as AuthService
    participant D as LedgerStore (SqliteDatabase)
    U->>H: POST /auth/login {loginName, password}
    H->>S: login(name, password, clientIp)
    S->>S: AuthThrottle.checkLogin(name, IP)
    S->>D: read app_user by login_name
    S->>S: Argon2id verify (dummy hash if user missing)
    alt invalid
        S->>S: AuthThrottle.recordLoginFailure
        S-->>U: 401 UNAUTHENTICATED (generic)
    else valid
        S->>S: token = SecureRandomTokenGenerator (32 bytes, base64url)
        S->>D: write: INSERT user_session(token_hash = SHA-256(token))
        S-->>U: 200 {accessToken, tokenType: Bearer, expiresAt, userId}
    end
    U->>H: GET /wallets/{id}, Authorization: Bearer token
    H->>S: authenticateSession(token)
    S->>D: read session by SHA-256(token), not expired, not revoked
    S-->>H: principal user:<userId>
    H->>H: WalletService.get: wallet.userId = userId else 403
```

### 2.8 Reconciliation (FR-5.1–FR-5.5)

```mermaid
sequenceDiagram
    autonumber
    actor A as Administrator
    participant R as ReconciliationService
    participant D as LedgerStore (reader connection)
    A->>R: GET /admin/reconciliation
    R->>D: read(unit -> unit.snapshot()): one deferred snapshot
    D-->>R: LedgerSnapshot: currencies, accounts, transactions, entries (ordered)
    R->>R: Checker: C1 structure, C2 balanced totals (BigInteger)
    R->>R: C3 stored = credits − debits, C4 bounds
    R->>R: C5 conservation + one SYSTEM per currency
    R->>R: C6 gap-free numbering + recompute hash chain
    R->>R: C7 reversal integrity
    R-->>A: 200 {status, checkedAt, snapshotSequence, counts, totals, discrepancies}
    Note over R: corrupt data ⇒ INCONSISTENT, failure to execute ⇒ 500
```

### 2.9 Startup and graceful shutdown (FR-6.2, FR-6.3)

```mermaid
sequenceDiagram
    autonumber
    participant M as Main
    participant L as LedgerApplication
    participant D as SqliteDatabase
    participant S as SchemaMigrator
    participant J as Javalin
    M->>M: ConfigLoader.fromEnvironment() (exit 2 if invalid)
    M->>L: start(config)
    L->>D: open(path, readPoolSize, lockTimeout)
    L->>S: migrate(db, currencies)
    S->>D: write: apply V1..Vn, sync currencies + SYSTEM accounts
    L->>L: wire LedgerServices (SqliteLedgerStore, Argon2id, AuthThrottle, ...)
    L->>J: HttpApi.create(services, trustedProxies), start(listenAddress, port)
    Note over M: SIGTERM → shutdown hook
    M->>L: close()
    L->>J: stop() (drain in-flight requests)
    L->>D: close() (waits for write lock)
```
