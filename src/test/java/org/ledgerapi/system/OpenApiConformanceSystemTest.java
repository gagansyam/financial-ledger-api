package org.ledgerapi.system;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.dataformat.yaml.YAMLFactory;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.Statement;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.ledgerapi.LedgerApplication;
import org.ledgerapi.domain.ErrorCode;
import org.ledgerapi.testing.FixedClock;
import org.ledgerapi.testing.SequentialIds;
import org.ledgerapi.testing.TestConfigs;
import org.ledgerapi.testing.TestServer;
import org.ledgerapi.testing.TestServer.Reply;

/**
 * Checks the live server against docs/api/openapi.yaml (NFR-DOC-1, plan T-33).
 *
 * <p>Every documented operation is called once for each documented status. Each reply must use a
 * documented status, carry the documented headers and match the documented body schema, with no
 * undocumented fields. The test fails if any documented operation/status pair was not exercised or
 * if the registered routes differ from the documented paths and methods.
 */
class OpenApiConformanceSystemTest {
  private static final Path SPEC = Path.of("docs/api/openapi.yaml");
  private static final Path ROUTES = Path.of("src/main/java/org/ledgerapi/http/LedgerRoutes.java");
  private static final String UNKNOWN_ID = "00000000-0000-4000-8000-00000000ffff";
  private static final Set<String> METHODS = Set.of("get", "post", "put", "patch", "delete");

  @TempDir Path dir;
  private TestServer server;
  private JsonNode spec;
  private final Map<String, Set<String>> observed = new TreeMap<>();

  @BeforeEach
  void start() throws IOException {
    spec = new ObjectMapper(new YAMLFactory()).readTree(Files.readString(SPEC));
    server = new TestServer(dir.resolve("main"));
  }

  @AfterEach
  void stop() {
    server.close();
  }

  @Test
  void everyDocumentedOperationAndStatusMatchesTheLiveServer() throws Exception {
    health();
    String[] alice = enrol("alice", "INR", "USD");
    String[] bob = enrol("bob", "INR");
    String[] carol = enrol("carol", "EUR");
    String aliceInr = alice[2];
    String bobInr = bob[2];
    registrationErrors();
    loginErrors();
    profiles(alice, bob);
    wallets(alice, bob, aliceInr, bobInr);

    String funding = fundingCalls(aliceInr);
    String transfer = transferCalls(alice, aliceInr, bobInr);
    entries(alice, aliceInr, bobInr);
    transactions(alice, carol, transfer);
    reversals(alice, transfer);
    sessions(carol);
    reconciliation(alice);
    storageBusy(alice, aliceInr, bobInr, funding);
    throttles();
    internalError();

    Map<String, Set<String>> documented = documentedStatuses();
    assertThat(observed).as("documented operation/status pairs exercised").isEqualTo(documented);
  }

  @Test
  void documentedErrorCodesMatchTheErrorCatalogue() {
    Set<String> documented = new TreeSet<>();
    spec.at("/components/schemas/ErrorBody/properties/code/enum")
        .forEach(code -> documented.add(code.asText()));
    Set<String> implemented = new TreeSet<>();
    for (ErrorCode code : ErrorCode.values()) {
      implemented.add(code.name());
    }
    assertThat(documented).isNotEmpty().isEqualTo(implemented);
  }

  @Test
  void registeredRoutesMatchTheDocumentedPathsAndMethods() throws IOException {
    Set<String> documented = new TreeSet<>();
    spec.get("paths")
        .properties()
        .forEach(
            path ->
                path.getValue()
                    .fieldNames()
                    .forEachRemaining(
                        method -> {
                          if (METHODS.contains(method)) {
                            documented.add(method.toUpperCase() + " " + path.getKey());
                          }
                        }));

    Set<String> declared = new TreeSet<>();
    declared.add("GET /health");
    Matcher m =
        Pattern.compile("new Route\\(\\s*\"([A-Z]+)\",\\s*\"([^\"]+)\"")
            .matcher(Files.readString(ROUTES));
    while (m.find()) {
      declared.add(m.group(1) + " " + m.group(2));
    }
    assertThat(declared).as("routes declared in LedgerRoutes and HttpApi").isEqualTo(documented);

    // The running server reports the same methods for every documented path.
    Map<String, Set<String>> methodsByPath = new TreeMap<>();
    for (String op : documented) {
      String[] parts = op.split(" ", 2);
      methodsByPath.computeIfAbsent(parts[1], k -> new TreeSet<>()).add(parts[0]);
    }
    for (Map.Entry<String, Set<String>> path : methodsByPath.entrySet()) {
      Set<String> expected = new TreeSet<>(path.getValue());
      if (expected.contains("GET")) {
        expected.add("HEAD");
      }
      String concrete = path.getKey().replaceAll("\\{[^}]+}", UNKNOWN_ID);
      Reply r = server.send("DELETE", concrete, null);
      assertThat(r.status()).as("DELETE " + concrete).isEqualTo(405);
      Set<String> allowed = new TreeSet<>();
      for (String method : r.header("Allow").split(",")) {
        allowed.add(method.trim());
      }
      assertThat(allowed).as("Allow for " + path.getKey()).isEqualTo(expected);
    }
  }

  // ---- scenario steps ----------------------------------------------------------------------

  private void health() throws Exception {
    check("GET /health", server.send("GET", "/health", null));
    check("POST /health", "GET /health", server.send("POST", "/health", null));
    try (LedgerApplication degraded =
        LedgerApplication.start(
            TestConfigs.forDatabase(dir.resolve("degraded/ledger.db"), Map.of()),
            new FixedClock(Instant.parse("2026-03-01T10:00:00Z")),
            new SequentialIds(),
            () -> false)) {
      HttpResponse<String> raw =
          HttpClient.newHttpClient()
              .send(
                  HttpRequest.newBuilder(
                          URI.create("http://127.0.0.1:" + degraded.port() + "/api/v1/health"))
                      .GET()
                      .build(),
                  HttpResponse.BodyHandlers.ofString());
      check(
          "GET /health",
          new Reply(raw.statusCode(), raw.body(), new ObjectMapper().readTree(raw.body()), raw));
    }
  }

  /** Registers, logs in and creates wallets; returns userId, token and the first wallet. */
  private String[] enrol(String login, String... currencies) {
    Reply user =
        check(
            "POST /users",
            server.send(
                "POST",
                "/users",
                "{\"displayName\":\""
                    + login
                    + "\",\"loginName\":\""
                    + login
                    + "\",\"password\":\""
                    + TestServer.PASSWORD
                    + "\"}"));
    String userId = user.json().get("userId").asText();
    String token =
        check("POST /auth/login", server.login(login)).json().get("accessToken").asText();
    String first = null;
    for (String currency : currencies) {
      Reply w =
          check(
              "POST /users/{userId}/wallets",
              server.as(
                  token,
                  "POST",
                  "/users/" + userId + "/wallets",
                  "{\"currency\":\"" + currency + "\"}"));
      if (first == null) {
        first = w.json().get("walletId").asText();
      }
    }
    return new String[] {userId, token, first};
  }

  private void registrationErrors() {
    String op = "POST /users";
    check(op, server.send("POST", "/users", "{\"displayName\":\"x\",\"loginName\":\"dan\"}"));
    check(
        op,
        server.send(
            "POST",
            "/users",
            "{\"displayName\":\"A\",\"loginName\":\"alice\",\"password\":\"another long pw\"}"));
    check(op, server.send("POST", "/users", large()));
    check(op, server.send("POST", "/users", "{}", "Content-Type", "text/plain"));
  }

  private void loginErrors() {
    String op = "POST /auth/login";
    check(op, server.send("POST", "/auth/login", "{\"loginName\":\"carol\"}"));
    check(
        op,
        server.send("POST", "/auth/login", "{\"loginName\":\"carol\",\"password\":\"wrong pw\"}"));
    check(op, server.send("POST", "/auth/login", large()));
    check(op, server.send("POST", "/auth/login", "{}", "Content-Type", "text/plain"));
  }

  private void profiles(String[] alice, String[] bob) {
    String op = "GET /users/{userId}";
    check(op, server.as(alice[1], "GET", "/users/" + alice[0], null));
    check(op, server.as(alice[1], "GET", "/users/not-a-uuid", null));
    check(op, server.send("GET", "/users/" + alice[0], null));
    check(op, server.as(alice[1], "GET", "/users/" + bob[0], null));
    check(op, server.admin("GET", "/users/" + UNKNOWN_ID, null));
  }

  private void wallets(String[] alice, String[] bob, String aliceInr, String bobInr) {
    String op = "POST /users/{userId}/wallets";
    String path = "/users/" + alice[0] + "/wallets";
    check(op, server.as(alice[1], "POST", path, "{\"currency\":\"XYZ\"}"));
    check(op, server.send("POST", path, "{\"currency\":\"EUR\"}"));
    check(
        op, server.as(alice[1], "POST", "/users/" + bob[0] + "/wallets", "{\"currency\":\"EUR\"}"));
    check(op, server.admin("POST", "/users/" + UNKNOWN_ID + "/wallets", "{\"currency\":\"EUR\"}"));
    check(op, server.as(alice[1], "POST", path, "{\"currency\":\"INR\"}"));
    check(op, server.as(alice[1], "POST", path, large()));
    check(op, server.as(alice[1], "POST", path, "{}", "Content-Type", "text/plain"));

    op = "GET /wallets/{walletId}";
    check(op, server.as(alice[1], "GET", "/wallets/" + aliceInr, null));
    check(op, server.as(alice[1], "GET", "/wallets/123", null));
    check(op, server.send("GET", "/wallets/" + aliceInr, null));
    check(op, server.as(alice[1], "GET", "/wallets/" + bobInr, null));
    check(op, server.admin("GET", "/wallets/" + UNKNOWN_ID, null));
  }

  private String fundingCalls(String aliceInr) {
    String op = "POST /admin/wallets/{walletId}/funding";
    String path = "/admin/wallets/" + aliceInr + "/funding";
    String body = "{\"amount\":10000,\"currency\":\"INR\"}";
    Reply funded = check(op, server.fund(aliceInr, 10_000, "INR"));
    check(op, server.admin("POST", path, body));
    check(op, server.send("POST", path, body, "Idempotency-Key", TestServer.newKey()));
    String alice = server.login("alice").json().get("accessToken").asText();
    check(op, server.as(alice, "POST", path, body, "Idempotency-Key", TestServer.newKey()));
    check(
        op,
        server.admin(
            "POST",
            "/admin/wallets/" + UNKNOWN_ID + "/funding",
            body,
            "Idempotency-Key",
            TestServer.newKey()));
    check(op, server.admin("POST", path, large(), "Idempotency-Key", TestServer.newKey()));
    check(
        op,
        server.admin(
            "POST",
            path,
            body,
            "Content-Type",
            "text/plain",
            "Idempotency-Key",
            TestServer.newKey()));
    check(
        op,
        server.admin(
            "POST",
            path,
            "{\"amount\":10000,\"currency\":\"USD\"}",
            "Idempotency-Key",
            TestServer.newKey()));
    return funded.json().get("transactionId").asText();
  }

  private String transferCalls(String[] alice, String aliceInr, String bobInr) {
    String op = "POST /transfers";
    String body = transferBody(aliceInr, bobInr, 2_500);
    String key = TestServer.newKey();
    Reply created =
        check(op, server.as(alice[1], "POST", "/transfers", body, "Idempotency-Key", key));
    assertThat(created.header("Idempotency-Replayed")).isNull();
    Reply replay =
        check(op, server.as(alice[1], "POST", "/transfers", body, "Idempotency-Key", key));
    assertThat(replay.header("Idempotency-Replayed")).isEqualTo("true");
    assertThat(replay.body()).isEqualTo(created.body());
    check(op, server.as(alice[1], "POST", "/transfers", body));
    check(op, server.send("POST", "/transfers", body, "Idempotency-Key", TestServer.newKey()));
    check(op, server.admin("POST", "/transfers", body, "Idempotency-Key", TestServer.newKey()));
    check(
        op,
        server.as(
            alice[1],
            "POST",
            "/transfers",
            transferBody(aliceInr, UNKNOWN_ID, 1),
            "Idempotency-Key",
            TestServer.newKey()));
    check(
        op,
        server.as(alice[1], "POST", "/transfers", large(), "Idempotency-Key", TestServer.newKey()));
    check(
        op,
        server.as(
            alice[1],
            "POST",
            "/transfers",
            body,
            "Content-Type",
            "text/plain",
            "Idempotency-Key",
            TestServer.newKey()));
    check(
        op,
        server.as(
            alice[1],
            "POST",
            "/transfers",
            transferBody(aliceInr, bobInr, 1_000_000_000_000L),
            "Idempotency-Key",
            TestServer.newKey()));
    return created.json().get("transactionId").asText();
  }

  private void entries(String[] alice, String aliceInr, String bobInr) {
    String op = "GET /wallets/{walletId}/entries";
    Reply page =
        check(op, server.as(alice[1], "GET", "/wallets/" + aliceInr + "/entries?limit=1", null));
    assertThat(page.json().get("nextBefore").isNull()).isFalse();
    check(op, server.as(alice[1], "GET", "/wallets/" + aliceInr + "/entries?limit=0", null));
    check(op, server.send("GET", "/wallets/" + aliceInr + "/entries", null));
    check(op, server.as(alice[1], "GET", "/wallets/" + bobInr + "/entries", null));
    check(op, server.admin("GET", "/wallets/" + UNKNOWN_ID + "/entries", null));
  }

  private void transactions(String[] alice, String[] carol, String transfer) {
    String op = "GET /transactions/{transactionId}";
    check(op, server.as(alice[1], "GET", "/transactions/" + transfer, null));
    check(op, server.as(alice[1], "GET", "/transactions/bad", null));
    check(op, server.send("GET", "/transactions/" + transfer, null));
    check(op, server.as(carol[1], "GET", "/transactions/" + transfer, null));
    check(op, server.admin("GET", "/transactions/" + UNKNOWN_ID, null));
  }

  private void reversals(String[] alice, String transfer) {
    String op = "POST /admin/transactions/{transactionId}/reversal";
    String path = "/admin/transactions/" + transfer + "/reversal";
    String body = "{\"reason\":\"customer request\"}";
    Reply reversal =
        check(op, server.admin("POST", path, body, "Idempotency-Key", TestServer.newKey()));
    Reply reversed =
        check(
            "GET /transactions/{transactionId}",
            server.admin("GET", "/transactions/" + transfer, null));
    assertThat(reversed.json().get("reversedBy").asText())
        .isEqualTo(reversal.json().get("transactionId").asText());
    check(op, server.admin("POST", path, null, "Idempotency-Key", TestServer.newKey()));
    check(
        op,
        server.admin(
            "POST",
            "/admin/transactions/" + reversal.json().get("transactionId").asText() + "/reversal",
            null,
            "Idempotency-Key",
            TestServer.newKey()));
    check(op, server.admin("POST", path, body));
    check(op, server.send("POST", path, body, "Idempotency-Key", TestServer.newKey()));
    check(op, server.as(alice[1], "POST", path, body, "Idempotency-Key", TestServer.newKey()));
    check(
        op,
        server.admin(
            "POST",
            "/admin/transactions/" + UNKNOWN_ID + "/reversal",
            null,
            "Idempotency-Key",
            TestServer.newKey()));
    check(op, server.admin("POST", path, large(), "Idempotency-Key", TestServer.newKey()));
    check(
        op,
        server.admin(
            "POST",
            path,
            body,
            "Content-Type",
            "text/plain",
            "Idempotency-Key",
            TestServer.newKey()));
  }

  private void sessions(String[] carol) {
    String spare =
        check("POST /auth/login", server.login("carol")).json().get("accessToken").asText();
    for (String op : List.of("POST /auth/logout", "POST /auth/logout-all")) {
      String path = op.substring(5);
      check(op, server.send("POST", path, null));
      check(op, server.admin("POST", path, null));
    }
    check("POST /auth/logout", server.as(spare, "POST", "/auth/logout", null));
    check("POST /auth/logout-all", server.as(carol[1], "POST", "/auth/logout-all", null));
    assertThat(server.as(carol[1], "GET", "/users/" + carol[0], null).status()).isEqualTo(401);
  }

  private void reconciliation(String[] alice) {
    String op = "GET /admin/reconciliation";
    Reply report = check(op, server.reconcile());
    assertThat(report.json().get("status").asText()).isEqualTo("CONSISTENT");
    check(op, server.send("GET", "/admin/reconciliation", null));
    check(op, server.as(alice[1], "GET", "/admin/reconciliation", null));
  }

  /** A second SQLite connection holds the write lock, so money-moving calls report 503. */
  private void storageBusy(String[] alice, String aliceInr, String bobInr, String funding)
      throws Exception {
    ExecutorService pool = Executors.newFixedThreadPool(3);
    try (Connection c = DriverManager.getConnection("jdbc:sqlite:" + server.database);
        Statement s = c.createStatement()) {
      s.execute("BEGIN IMMEDIATE");
      List<Future<Reply>> calls = new ArrayList<>();
      calls.add(
          pool.submit(
              () ->
                  server.as(
                      alice[1],
                      "POST",
                      "/transfers",
                      transferBody(aliceInr, bobInr, 1),
                      "Idempotency-Key",
                      TestServer.newKey())));
      calls.add(pool.submit(() -> server.fund(aliceInr, 1, "INR")));
      calls.add(
          pool.submit(
              () ->
                  server.admin(
                      "POST",
                      "/admin/transactions/" + funding + "/reversal",
                      null,
                      "Idempotency-Key",
                      TestServer.newKey())));
      List<Reply> replies = new ArrayList<>();
      for (Future<Reply> call : calls) {
        replies.add(call.get(30, TimeUnit.SECONDS));
      }
      s.execute("ROLLBACK");
      check("POST /transfers", replies.get(0));
      check("POST /admin/wallets/{walletId}/funding", replies.get(1));
      check("POST /admin/transactions/{transactionId}/reversal", replies.get(2));
    } finally {
      pool.shutdownNow();
    }
  }

  private void throttles() {
    Reply r = null;
    for (int i = 0; i < 30 && (r == null || r.status() != 429); i++) {
      r =
          server.send(
              "POST",
              "/users",
              "{\"displayName\":\"x\",\"loginName\":\"extra-"
                  + i
                  + "\",\"password\":\""
                  + TestServer.PASSWORD
                  + "\"}");
    }
    check("POST /users", r);
    r = null;
    for (int i = 0; i < 30 && (r == null || r.status() != 429); i++) {
      r =
          server.send(
              "POST", "/auth/login", "{\"loginName\":\"bob\",\"password\":\"not the password\"}");
    }
    check("POST /auth/login", r);
  }

  /**
   * A corrupted cached balance gives a 200 INCONSISTENT report; reconciliation that cannot read the
   * ledger reports 500 INTERNAL_ERROR (FR-5.5).
   */
  private void internalError() throws Exception {
    try (Connection c = DriverManager.getConnection("jdbc:sqlite:" + server.database);
        Statement s = c.createStatement()) {
      s.execute("UPDATE account SET balance = balance + 1 WHERE kind = 'WALLET'");
      Reply report = check("GET /admin/reconciliation", server.reconcile());
      assertThat(report.json().get("status").asText()).isEqualTo("INCONSISTENT");
      assertThat(report.json().get("discrepancies")).isNotEmpty();
      s.execute("ALTER TABLE ledger_entry RENAME TO ledger_entry_moved");
    }
    check("GET /admin/reconciliation", server.reconcile());
  }

  // ---- contract checking -------------------------------------------------------------------

  private Reply check(String op, Reply reply) {
    return check(op, op, reply);
  }

  /** Validates {@code reply} against the responses documented for {@code documentedAs}. */
  private Reply check(String op, String documentedAs, Reply reply) {
    String status = Integer.toString(reply.status());
    JsonNode operation = operation(documentedAs);
    JsonNode response = operation.path("responses").path(status);
    assertThat(response.isMissingNode())
        .as("%s returned undocumented status %s: %s", op, status, reply.body())
        .isFalse();
    response = resolve(response);
    observed.computeIfAbsent(documentedAs, k -> new TreeSet<>()).add(status);

    assertThat(reply.header("X-Request-Id")).as("%s %s X-Request-Id", op, status).isNotBlank();
    JsonNode headers = response.path("headers");
    if (reply.header("Idempotency-Replayed") != null) {
      assertThat(headers.has("Idempotency-Replayed")).as("%s replay header", op).isTrue();
    }
    headers
        .properties()
        .forEach(
            header -> {
              String name = header.getKey();
              String value = reply.header(name);
              if (value == null && name.equals("Idempotency-Replayed")) {
                return;
              }
              assertThat(value).as("%s %s %s", op, status, name).isNotBlank();
              List<String> errors = new ArrayList<>();
              JsonNode headerSchema = resolve(resolve(header.getValue()).path("schema"));
              if (headerSchema.path("type").asText().equals("integer")) {
                assertThat(value).as("%s %s %s", op, status, name).matches("[0-9]+");
                validate(
                    JsonNodeFactory.instance.numberNode(Long.parseLong(value)),
                    headerSchema,
                    name,
                    errors);
              } else {
                validate(JsonNodeFactory.instance.textNode(value), headerSchema, name, errors);
              }
              assertThat(errors).as("%s %s header %s", op, status, name).isEmpty();
            });

    JsonNode schema = response.path("content").path("application/json").path("schema");
    if (schema.isMissingNode()) {
      assertThat(reply.body()).as("%s %s has no documented body", op, status).isEmpty();
      return reply;
    }
    assertThat(reply.header("Content-Type"))
        .as("%s %s content type", op, status)
        .startsWith("application/json");
    assertThat(reply.json()).as("%s %s JSON body", op, status).isNotNull();
    List<String> errors = new ArrayList<>();
    validate(reply.json(), schema, "$", errors);
    assertThat(errors).as("%s %s body %s", op, status, reply.body()).isEmpty();
    return reply;
  }

  private JsonNode operation(String op) {
    String[] parts = op.split(" ", 2);
    JsonNode operation = spec.path("paths").path(parts[1]).path(parts[0].toLowerCase());
    assertThat(operation.isMissingNode()).as("documented operation " + op).isFalse();
    return operation;
  }

  private Map<String, Set<String>> documentedStatuses() {
    Map<String, Set<String>> documented = new TreeMap<>();
    spec.get("paths")
        .properties()
        .forEach(
            path ->
                path.getValue()
                    .properties()
                    .forEach(
                        method -> {
                          if (METHODS.contains(method.getKey())) {
                            Set<String> statuses = new TreeSet<>();
                            method
                                .getValue()
                                .get("responses")
                                .fieldNames()
                                .forEachRemaining(statuses::add);
                            documented.put(
                                method.getKey().toUpperCase() + " " + path.getKey(), statuses);
                          }
                        }));
    return documented;
  }

  private JsonNode resolve(JsonNode node) {
    while (node.has("$ref")) {
      String ref = node.get("$ref").asText();
      assertThat(ref).startsWith("#/");
      JsonNode target = spec.at(ref.substring(1));
      assertThat(target.isMissingNode()).as("unresolved " + ref).isFalse();
      node = target;
    }
    return node;
  }

  /** A small OpenAPI 3.0 schema check; response objects may not carry undocumented fields. */
  private void validate(JsonNode value, JsonNode schemaRef, String at, List<String> errors) {
    JsonNode schema = resolve(schemaRef);
    if (value.isNull()) {
      if (!schema.path("nullable").asBoolean(false)) {
        errors.add(at + " is null but not nullable");
      }
      return;
    }
    for (JsonNode part : schema.path("allOf")) {
      validateShape(value, resolve(part), at, errors);
    }
    validateShape(value, schema, at, errors);
    if (value.isObject() && (schema.has("properties") || schema.has("allOf"))) {
      Set<String> declared = new TreeSet<>();
      collectProperties(schema, declared);
      for (Iterator<String> it = value.fieldNames(); it.hasNext(); ) {
        String name = it.next();
        if (!declared.contains(name)) {
          errors.add(at + "." + name + " is not documented");
        }
      }
    }
  }

  private void collectProperties(JsonNode schema, Set<String> into) {
    schema.path("properties").fieldNames().forEachRemaining(into::add);
    for (JsonNode part : schema.path("allOf")) {
      collectProperties(resolve(part), into);
    }
  }

  private void validateShape(JsonNode value, JsonNode schema, String at, List<String> errors) {
    String type = schema.path("type").asText("");
    switch (type) {
      case "object" -> {
        if (!value.isObject()) {
          errors.add(at + " is not an object");
          return;
        }
      }
      case "array" -> {
        if (!value.isArray()) {
          errors.add(at + " is not an array");
          return;
        }
        if (schema.has("minItems") && value.size() < schema.get("minItems").asInt()) {
          errors.add(at + " has fewer than minItems");
        }
        if (schema.has("maxItems") && value.size() > schema.get("maxItems").asInt()) {
          errors.add(at + " has more than maxItems");
        }
        int i = 0;
        for (JsonNode item : value) {
          validate(item, schema.get("items"), at + "[" + i++ + "]", errors);
        }
      }
      case "string" -> {
        if (!value.isTextual()) {
          errors.add(at + " is not a string");
          return;
        }
        String text = value.asText();
        if (schema.has("pattern")
            && !Pattern.compile(schema.get("pattern").asText()).matcher(text).find()) {
          errors.add(at + " '" + text + "' does not match " + schema.get("pattern").asText());
        }
        int length = text.codePointCount(0, text.length());
        if (schema.has("maxLength") && length > schema.get("maxLength").asInt()) {
          errors.add(at + " is longer than maxLength");
        }
        if (schema.has("minLength") && length < schema.get("minLength").asInt()) {
          errors.add(at + " is shorter than minLength");
        }
      }
      case "integer" -> {
        if (!value.isIntegralNumber()) {
          errors.add(at + " is not an integer token");
          return;
        }
        if (schema.has("minimum") && value.asLong() < schema.get("minimum").asLong()) {
          errors.add(at + " is below minimum");
        }
        if (schema.has("maximum") && value.asLong() > schema.get("maximum").asLong()) {
          errors.add(at + " is above maximum");
        }
      }
      case "boolean" -> {
        if (!value.isBoolean()) {
          errors.add(at + " is not a boolean");
        }
      }
      case "" -> {
        // allOf-only or untyped schema: checked through its parts
      }
      default -> errors.add(at + " uses unsupported type " + type);
    }
    if (schema.has("enum")) {
      boolean listed = false;
      for (JsonNode option : schema.get("enum")) {
        listed |= option.asText().equals(value.asText());
      }
      if (!listed) {
        errors.add(at + " '" + value.asText() + "' is not in the enum");
      }
    }
    for (JsonNode required : schema.path("required")) {
      if (!value.has(required.asText())) {
        errors.add(at + " is missing required " + required.asText());
      }
    }
    schema
        .path("properties")
        .properties()
        .forEach(
            property -> {
              if (value.has(property.getKey())) {
                validate(
                    value.get(property.getKey()),
                    property.getValue(),
                    at + "." + property.getKey(),
                    errors);
              }
            });
  }

  private static String transferBody(String from, String to, long amount) {
    return "{\"sourceWalletId\":\""
        + from
        + "\",\"destinationWalletId\":\""
        + to
        + "\",\"amount\":"
        + amount
        + ",\"currency\":\"INR\"}";
  }

  private static String large() {
    char[] filler = new char[17_000];
    Arrays.fill(filler, 'a');
    return "{\"displayName\":\"" + new String(filler) + "\"}";
  }
}
