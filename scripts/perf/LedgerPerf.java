/*
 * Performance tooling for NFR-PERF-1 to NFR-PERF-5 (plan T-31). Run it with the source launcher and
 * the packaged jar on the class path; scripts/perf_run.py drives it:
 *
 *   java -cp target/financial-ledger-api.jar scripts/perf/LedgerPerf.java seed ...
 *   java -cp target/financial-ledger-api.jar scripts/perf/LedgerPerf.java load ...
 *
 * "seed" builds a dataset through the production services (same validation, hash chain,
 * idempotency records and SQLite settings as the server), so the result reconciles CONSISTENT.
 * "load" runs closed-loop HTTP clients against a running server and reports latency percentiles
 * of successful requests, with failures counted separately (NFR-PERF-1).
 */

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.TreeMap;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicLong;
import org.ledgerapi.application.FundingService;
import org.ledgerapi.application.IdempotencyGuard;
import org.ledgerapi.application.TransactionPoster;
import org.ledgerapi.application.TransferService;
import org.ledgerapi.application.TransferService.TransferRequest;
import org.ledgerapi.application.UserService;
import org.ledgerapi.application.WalletService;
import org.ledgerapi.config.AppConfig;
import org.ledgerapi.config.ConfigLoader;
import org.ledgerapi.domain.Principal;
import org.ledgerapi.domain.User;
import org.ledgerapi.infrastructure.sqlite.SchemaMigrator;
import org.ledgerapi.infrastructure.sqlite.SqliteDatabase;
import org.ledgerapi.infrastructure.sqlite.SqliteLedgerStore;
import org.ledgerapi.infrastructure.system.Argon2idPasswordHasher;
import org.ledgerapi.infrastructure.system.Sha256HashProvider;
import org.ledgerapi.infrastructure.system.SystemClock;
import org.ledgerapi.provider.IdGenerator;
import org.ledgerapi.provider.LedgerStore;

public final class LedgerPerf {
  static final String LOGIN_PREFIX = "perf-user-";
  static final String[] CURRENCIES = {"INR", "USD"};
  static final long FUNDING_AMOUNT = 1_000_000_000_000L;
  static final ObjectMapper JSON = new ObjectMapper();

  public static void main(String[] args) throws Exception {
    if (args.length == 0) {
      System.err.println("usage: LedgerPerf seed|load [--name value ...]");
      System.exit(2);
    }
    Map<String, String> options = options(Arrays.copyOfRange(args, 1, args.length));
    switch (args[0]) {
      case "seed" -> Seeder.run(options);
      case "load" -> Load.run(options);
      default -> {
        System.err.println("unknown command " + args[0]);
        System.exit(2);
      }
    }
  }

  static Map<String, String> options(String[] args) {
    Map<String, String> options = new HashMap<>();
    for (int i = 0; i + 1 < args.length; i += 2) {
      if (!args[i].startsWith("--")) {
        throw new IllegalArgumentException("expected --name value, got " + args[i]);
      }
      options.put(args[i].substring(2), args[i + 1]);
    }
    return options;
  }

  static String required(Map<String, String> options, String name) {
    String value = options.get(name);
    if (value == null) {
      throw new IllegalArgumentException("missing --" + name);
    }
    return value;
  }

  static String login(int index) {
    return String.format("%s%05d", LOGIN_PREFIX, index);
  }

  /** UUID version 4 identifiers from a seeded generator, so a dataset is reproducible. */
  static final class SeededIds implements IdGenerator {
    private final Random random;

    SeededIds(long seed) {
      this.random = new Random(seed);
    }

    @Override
    public synchronized String newId() {
      long high = (random.nextLong() & 0xffffffffffff0fffL) | 0x0000000000004000L;
      long low = (random.nextLong() & 0x3fffffffffffffffL) | 0x8000000000000000L;
      return new UUID(high, low).toString();
    }
  }
}

/** Builds or extends a dataset of users, wallets and entries through the production services. */
final class Seeder {
  private Seeder() {}

  static void run(Map<String, String> options) throws Exception {
    Path db = Path.of(LedgerPerf.required(options, "db"));
    int users = Integer.parseInt(LedgerPerf.required(options, "users"));
    long targetEntries = Long.parseLong(LedgerPerf.required(options, "entries"));
    long seed = Long.parseLong(options.getOrDefault("seed", "20261129"));
    String password = LedgerPerf.required(options, "password");
    int threads = Integer.parseInt(options.getOrDefault("threads", "8"));

    Map<String, String> env = new HashMap<>();
    env.put(ConfigLoader.DB_PATH, db.toString());
    env.put(ConfigLoader.CURRENCIES, "INR:2,USD:2,EUR:2");
    AppConfig config = ConfigLoader.load(env);
    long started = System.nanoTime();
    // A different id stream per seeding pass keeps an extended dataset free of id collisions.
    long existing = countEntries(db);
    SystemClock clock = new SystemClock();
    IdGenerator ids = new LedgerPerf.SeededIds(seed ^ (existing * 0x9E3779B97F4A7C15L));
    Sha256HashProvider hashes = new Sha256HashProvider();
    try (SqliteDatabase database =
        SqliteDatabase.open(config.databasePath(), 2, Duration.ofSeconds(30))) {
      new SchemaMigrator(clock, ids).migrate(database, config.currencies());
      LedgerStore store = new SqliteLedgerStore(database);
      IdempotencyGuard guard = new IdempotencyGuard(clock, hashes);
      TransactionPoster poster = new TransactionPoster(clock, ids, hashes);
      UserService userService =
          new UserService(
              store, new Argon2idPasswordHasher(config.passwordHash()), clock, ids);
      WalletService walletService = new WalletService(store, clock, ids);
      FundingService funding = new FundingService(store, guard, poster);
      TransferService transfers = new TransferService(store, guard, poster);
      Principal admin = Principal.admin("perf-seed");

      Map<String, List<String[]>> walletsByCurrency = loadWallets(db);
      int haveUsers = countUsers(db);
      if (haveUsers < users) {
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        List<Future<?>> work = new ArrayList<>();
        for (int i = haveUsers; i < users; i++) {
          int index = i;
          work.add(
              pool.submit(
                  () -> {
                    User user =
                        userService.register(
                            "Perf user " + index, LedgerPerf.login(index), password);
                    for (String currency : LedgerPerf.CURRENCIES) {
                      String walletId =
                          walletService.create(admin, user.userId(), currency).walletId();
                      funding.fund(
                          admin,
                          "perf-fund-" + walletId.replace("-", ""),
                          walletId,
                          LedgerPerf.FUNDING_AMOUNT,
                          currency);
                    }
                    return null;
                  }));
        }
        for (Future<?> f : work) {
          f.get();
        }
        pool.shutdown();
        walletsByCurrency = loadWallets(db);
        progress("users and funded wallets", users, started);
      }

      long entries = countEntries(db);
      long transfersNeeded = Math.max(0, (targetEntries - entries + 1) / 2);
      Random random = new Random(seed + entries);
      List<Object[]> plan = new ArrayList<>();
      for (long n = 0; n < transfersNeeded; n++) {
        String currency = LedgerPerf.CURRENCIES[random.nextInt(LedgerPerf.CURRENCIES.length)];
        List<String[]> wallets = walletsByCurrency.get(currency);
        int from = random.nextInt(wallets.size());
        int to = random.nextInt(wallets.size() - 1);
        if (to >= from) {
          to++;
        }
        long amount = 1 + random.nextInt(10_000);
        plan.add(new Object[] {wallets.get(from), wallets.get(to)[0], amount, currency});
      }
      ExecutorService pool = Executors.newFixedThreadPool(threads);
      AtomicLong done = new AtomicLong();
      List<Future<?>> work = new ArrayList<>();
      int chunk = Math.max(1, (plan.size() + threads - 1) / threads);
      for (int t = 0; t < threads; t++) {
        int from = t * chunk;
        int to = Math.min(plan.size(), from + chunk);
        if (from >= to) {
          break;
        }
        int worker = t;
        work.add(
            pool.submit(
                () -> {
                  for (int i = from; i < to; i++) {
                    Object[] p = plan.get(i);
                    String[] source = (String[]) p[0];
                    transfers.transfer(
                        Principal.user(source[1], "perf-seed-session"),
                        String.format("perf-seed-%07d-%02d-%07d", entries, worker, i),
                        new TransferRequest(
                            source[0], (String) p[1], (Long) p[2], (String) p[3], null));
                    long count = done.incrementAndGet();
                    if (count % 50_000 == 0) {
                      progress("transfers", count, started);
                    }
                  }
                  return null;
                }));
      }
      for (Future<?> f : work) {
        f.get();
      }
      pool.shutdown();
    }
    long finalEntries = countEntries(db);
    ObjectNode out = LedgerPerf.JSON.createObjectNode();
    out.put("users", countUsers(db));
    out.put("wallets", countRows(db, "wallet"));
    out.put("transactions", countRows(db, "ledger_transaction"));
    out.put("entries", finalEntries);
    out.put("seed", seed);
    out.put("seconds", (System.nanoTime() - started) / 1e9);
    System.out.println(out);
  }

  private static void progress(String what, long count, long started) {
    System.err.printf(
        "seed: %d %s after %.0f s%n", count, what, (System.nanoTime() - started) / 1e9);
  }

  private static Connection connect(Path db) throws Exception {
    return DriverManager.getConnection("jdbc:sqlite:" + db.toAbsolutePath());
  }

  static long countEntries(Path db) throws Exception {
    if (!Files.exists(db)) {
      return 0;
    }
    return countRows(db, "ledger_entry");
  }

  static int countUsers(Path db) throws Exception {
    return (int) countRows(db, "app_user");
  }

  static long countRows(Path db, String table) throws Exception {
    try (Connection c = connect(db);
        Statement s = c.createStatement();
        ResultSet rs = s.executeQuery("SELECT count(*) FROM " + table)) {
      return rs.next() ? rs.getLong(1) : 0;
    }
  }

  /** Wallet id and owner id per currency, in creation order. */
  static Map<String, List<String[]>> loadWallets(Path db) throws Exception {
    Map<String, List<String[]>> result = new TreeMap<>();
    for (String currency : LedgerPerf.CURRENCIES) {
      result.put(currency, new ArrayList<>());
    }
    try (Connection c = connect(db);
        PreparedStatement s =
            c.prepareStatement(
                "SELECT w.wallet_id, w.user_id, w.currency FROM wallet w"
                    + " JOIN app_user u ON u.user_id = w.user_id ORDER BY u.login_name, w.currency");
        ResultSet rs = s.executeQuery()) {
      while (rs.next()) {
        List<String[]> list = result.get(rs.getString(3));
        if (list != null) {
          list.add(new String[] {rs.getString(1), rs.getString(2)});
        }
      }
    }
    return result;
  }
}

/** Closed-loop HTTP clients with a warm-up and a measured window (SRS 6.1). */
final class Load {
  private Load() {}

  record Sample(long startNanos, long endNanos, int status, String code) {}

  static void run(Map<String, String> options) throws Exception {
    String base = "http://127.0.0.1:" + LedgerPerf.required(options, "port") + "/api/v1";
    String mode = LedgerPerf.required(options, "mode");
    int clients = Integer.parseInt(options.getOrDefault("clients", "20"));
    int warmup = Integer.parseInt(options.getOrDefault("warmup", "30"));
    int duration = Integer.parseInt(options.getOrDefault("duration", "120"));
    long seed = Long.parseLong(options.getOrDefault("seed", "20261129"));
    int users = Integer.parseInt(LedgerPerf.required(options, "users"));
    String password = LedgerPerf.required(options, "password");
    String runId = options.getOrDefault("run-id", Long.toString(System.currentTimeMillis()));
    if (!mode.equals("transfer") && !mode.equals("read")) {
      throw new IllegalArgumentException("--mode must be transfer or read");
    }

    HttpClient setup = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).build();
    Random pick = new Random(seed);
    // Client c logs in as user c and moves money from its own INR wallet.
    String[] tokens = new String[clients];
    String[][] ownWallets = new String[clients][];
    for (int c = 0; c < clients; c++) {
      JsonNode session =
          post(
              setup,
              base + "/auth/login",
              "{\"loginName\":\""
                  + LedgerPerf.login(c)
                  + "\",\"password\":\""
                  + password
                  + "\"}",
              null,
              null);
      tokens[c] = session.get("accessToken").asText();
      JsonNode profile = get(setup, base + "/users/" + session.get("userId").asText(), tokens[c]);
      List<String> wallets = new ArrayList<>();
      String inr = null;
      for (JsonNode w : profile.get("wallets")) {
        wallets.add(w.get("walletId").asText());
        if (w.get("currency").asText().equals("INR")) {
          inr = w.get("walletId").asText();
        }
      }
      ownWallets[c] = new String[] {inr, wallets.get(0), wallets.get(wallets.size() - 1)};
    }
    // Destinations: INR wallets of other dataset users, discovered through their logins.
    List<String> destinations = new ArrayList<>();
    if (mode.equals("transfer")) {
      int wanted = Math.min(users - clients, 200);
      for (int i = 0; i < wanted; i++) {
        int index = clients + pick.nextInt(users - clients);
        JsonNode session =
            post(
                setup,
                base + "/auth/login",
                "{\"loginName\":\""
                    + LedgerPerf.login(index)
                    + "\",\"password\":\""
                    + password
                    + "\"}",
                null,
                null);
        String token = session.get("accessToken").asText();
        JsonNode profile = get(setup, base + "/users/" + session.get("userId").asText(), token);
        for (JsonNode w : profile.get("wallets")) {
          if (w.get("currency").asText().equals("INR")) {
            destinations.add(w.get("walletId").asText());
          }
        }
      }
    }

    long start = System.nanoTime() + 200_000_000L;
    long measureFrom = start + warmup * 1_000_000_000L;
    long measureTo = measureFrom + duration * 1_000_000_000L;
    List<List<Sample>> perClient = new ArrayList<>();
    List<Thread> threads = new ArrayList<>();
    for (int c = 0; c < clients; c++) {
      List<Sample> samples = new ArrayList<>();
      perClient.add(samples);
      int client = c;
      Random random = new Random(seed * 31 + c);
      Thread thread =
          new Thread(
              () -> {
                HttpClient http =
                    HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).build();
                while (System.nanoTime() < start) {
                  Thread.onSpinWait();
                }
                long n = 0;
                while (System.nanoTime() < measureTo) {
                  HttpRequest request;
                  if (mode.equals("transfer")) {
                    String destination = destinations.get(random.nextInt(destinations.size()));
                    long amount = 1 + random.nextInt(1000);
                    String body =
                        "{\"sourceWalletId\":\""
                            + ownWallets[client][0]
                            + "\",\"destinationWalletId\":\""
                            + destination
                            + "\",\"amount\":"
                            + amount
                            + ",\"currency\":\"INR\"}";
                    request =
                        HttpRequest.newBuilder(URI.create(base + "/transfers"))
                            .header("Authorization", "Bearer " + tokens[client])
                            .header("Content-Type", "application/json")
                            .header(
                                "Idempotency-Key",
                                String.format("perf-%s-%02d-%d", runId, client, n++))
                            .POST(HttpRequest.BodyPublishers.ofString(body))
                            .build();
                  } else {
                    String wallet = ownWallets[client][1 + random.nextInt(2)];
                    request =
                        HttpRequest.newBuilder(URI.create(base + "/wallets/" + wallet))
                            .header("Authorization", "Bearer " + tokens[client])
                            .GET()
                            .build();
                  }
                  long t0 = System.nanoTime();
                  int status;
                  String code = null;
                  try {
                    HttpResponse<String> response =
                        http.send(request, HttpResponse.BodyHandlers.ofString());
                    status = response.statusCode();
                    if (status >= 400) {
                      code = errorCode(response.body());
                    }
                  } catch (Exception e) {
                    status = -1;
                    code = e.getClass().getSimpleName();
                  }
                  long t1 = System.nanoTime();
                  if (t0 >= measureFrom && t1 <= measureTo) {
                    samples.add(new Sample(t0, t1, status, code));
                  }
                }
              },
              "perf-client-" + c);
      threads.add(thread);
      thread.start();
    }
    for (Thread t : threads) {
      t.join();
    }

    int expected = mode.equals("transfer") ? 201 : 200;
    List<Long> ok = new ArrayList<>();
    Map<String, Integer> failures = new TreeMap<>();
    int serverErrors = 0;
    for (List<Sample> samples : perClient) {
      for (Sample s : samples) {
        if (s.status() == expected) {
          ok.add(s.endNanos() - s.startNanos());
        } else {
          failures.merge(s.status() + (s.code() == null ? "" : " " + s.code()), 1, Integer::sum);
          if (s.status() >= 500 || s.status() < 0) {
            serverErrors++;
          }
        }
      }
    }
    long[] latencies = ok.stream().mapToLong(Long::longValue).sorted().toArray();
    ObjectNode out = LedgerPerf.JSON.createObjectNode();
    out.put("mode", mode);
    out.put("clients", clients);
    out.put("warmupSeconds", warmup);
    out.put("durationSeconds", duration);
    out.put("seed", seed);
    out.put("successful", latencies.length);
    out.put("throughputPerSecond", latencies.length / (double) duration);
    out.put("p50Ms", percentile(latencies, 50));
    out.put("p95Ms", percentile(latencies, 95));
    out.put("p99Ms", percentile(latencies, 99));
    out.put("maxMs", latencies.length == 0 ? 0 : latencies[latencies.length - 1] / 1e6);
    out.put("serverErrors", serverErrors);
    ObjectNode failed = out.putObject("failures");
    failures.forEach(failed::put);
    System.out.println(out);
  }

  /** Nearest-rank percentile in milliseconds. */
  static double percentile(long[] sorted, int p) {
    if (sorted.length == 0) {
      return 0;
    }
    int rank = (int) Math.ceil(p / 100.0 * sorted.length);
    return sorted[Math.max(0, rank - 1)] / 1e6;
  }

  static String errorCode(String body) {
    try {
      return LedgerPerf.JSON.readTree(body).at("/error/code").asText(null);
    } catch (Exception e) {
      return null;
    }
  }

  static JsonNode post(HttpClient http, String url, String body, String token, String key)
      throws Exception {
    HttpRequest.Builder b =
        HttpRequest.newBuilder(URI.create(url))
            .header("Content-Type", "application/json")
            .POST(HttpRequest.BodyPublishers.ofString(body));
    if (token != null) {
      b.header("Authorization", "Bearer " + token);
    }
    if (key != null) {
      b.header("Idempotency-Key", key);
    }
    HttpResponse<String> r = http.send(b.build(), HttpResponse.BodyHandlers.ofString());
    if (r.statusCode() >= 300) {
      throw new IllegalStateException(url + " returned " + r.statusCode() + ": " + r.body());
    }
    return LedgerPerf.JSON.readTree(r.body());
  }

  static JsonNode get(HttpClient http, String url, String token) throws Exception {
    HttpRequest r =
        HttpRequest.newBuilder(URI.create(url))
            .header("Authorization", "Bearer " + token)
            .GET()
            .build();
    HttpResponse<String> response = http.send(r, HttpResponse.BodyHandlers.ofString());
    if (response.statusCode() != 200) {
      throw new IllegalStateException(url + " returned " + response.statusCode());
    }
    return LedgerPerf.JSON.readTree(response.body());
  }
}
