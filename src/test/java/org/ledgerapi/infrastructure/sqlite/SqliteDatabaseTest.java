package org.ledgerapi.infrastructure.sqlite;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.nio.file.Path;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.ledgerapi.domain.Principal;
import org.ledgerapi.provider.StorageBusyException;
import org.ledgerapi.provider.StorageException;
import org.ledgerapi.testing.ServiceFixture;
import org.sqlite.SQLiteErrorCode;
import org.sqlite.SQLiteException;

class SqliteDatabaseTest {
  @TempDir Path dir;
  private SqliteDatabase database;

  @BeforeEach
  void open() {
    database = SqliteDatabase.open(dir.resolve("nested/ledger.db"), 2, Duration.ofMillis(200));
    database.write(
        c -> {
          try (Statement s = c.createStatement()) {
            s.execute("CREATE TABLE t (v INTEGER NOT NULL)");
          }
          return null;
        });
  }

  @AfterEach
  void close() {
    database.close();
  }

  @Test
  void everyConnectionUsesTheRequiredPragmas() {
    assertThat(writePragma("journal_mode")).isEqualToIgnoringCase("wal");
    assertThat(writePragma("synchronous")).isEqualTo("2");
    assertThat(writePragma("foreign_keys")).isEqualTo("1");
    assertThat(writePragma("busy_timeout")).isEqualTo("5000");
    assertThat(readPragma("journal_mode")).isEqualToIgnoringCase("wal");
    assertThat(readPragma("synchronous")).isEqualTo("2");
    assertThat(readPragma("foreign_keys")).isEqualTo("1");
    assertThat(readPragma("busy_timeout")).isEqualTo("5000");
  }

  @Test
  void commitsSuccessfulWork() {
    database.write(c -> insert(c, 1));
    assertThat(count()).isEqualTo(1);
  }

  @Test
  void rollsBackEverythingWhenWorkFails() {
    assertThatThrownBy(
            () ->
                database.write(
                    c -> {
                      insert(c, 1);
                      throw new IllegalStateException("fail after first insert");
                    }))
        .isInstanceOf(IllegalStateException.class);
    assertThatThrownBy(
            () ->
                database.write(
                    c -> {
                      insert(c, 2);
                      try (Statement s = c.createStatement()) {
                        s.execute("INSERT INTO t (v) VALUES (NULL)");
                      }
                      return null;
                    }))
        .isInstanceOf(StorageException.class);
    assertThat(count()).isZero();
  }

  @Test
  void readersCannotWrite() {
    assertThatThrownBy(() -> database.read(c -> insert(c, 1))).isInstanceOf(StorageException.class);
  }

  @Test
  void writeLockTimeoutBecomesStorageBusy() throws Exception {
    CountDownLatch holding = new CountDownLatch(1);
    CountDownLatch release = new CountDownLatch(1);
    ExecutorService executor = Executors.newSingleThreadExecutor();
    try {
      Future<?> holder =
          executor.submit(
              () ->
                  database.write(
                      c -> {
                        holding.countDown();
                        await(release);
                        return null;
                      }));
      assertThat(holding.await(5, TimeUnit.SECONDS)).isTrue();
      long started = System.nanoTime();
      assertThatThrownBy(() -> database.write(c -> insert(c, 1)))
          .isInstanceOf(StorageBusyException.class);
      assertThat(Duration.ofNanos(System.nanoTime() - started))
          .isGreaterThan(Duration.ofMillis(150));
      release.countDown();
      holder.get(5, TimeUnit.SECONDS);
    } finally {
      release.countDown();
      executor.shutdownNow();
    }
    assertThat(count()).isZero();
  }

  @Test
  void queuedWritesShareACommitButFailIndependently() throws Exception {
    try (SqliteDatabase shared =
        SqliteDatabase.open(dir.resolve("group/ledger.db"), 2, Duration.ofSeconds(30))) {
      shared.write(
          c -> {
            try (Statement s = c.createStatement()) {
              s.execute("CREATE TABLE t (v INTEGER NOT NULL)");
            }
            return null;
          });
      CountDownLatch holding = new CountDownLatch(1);
      CountDownLatch release = new CountDownLatch(1);
      ExecutorService executor = Executors.newFixedThreadPool(31);
      try {
        Future<?> holder =
            executor.submit(
                () ->
                    shared.write(
                        c -> {
                          holding.countDown();
                          await(release);
                          return null;
                        }));
        assertThat(holding.await(5, TimeUnit.SECONDS)).isTrue();
        List<Future<Void>> writes = new ArrayList<>();
        for (int i = 0; i < 30; i++) {
          int value = i;
          writes.add(
              executor.submit(
                  () ->
                      shared.write(
                          c -> {
                            insert(c, value);
                            if (value % 3 == 0) {
                              throw new IllegalStateException("rejected " + value);
                            }
                            if (value % 3 == 2) {
                              try (Statement s = c.createStatement()) {
                                s.execute("INSERT INTO t (v) VALUES (NULL)");
                              }
                            }
                            return null;
                          })));
        }
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (shared.queuedWrites() < 30 && System.nanoTime() < deadline) {
          Thread.onSpinWait();
        }
        assertThat(shared.queuedWrites()).isEqualTo(30);
        release.countDown();
        holder.get(5, TimeUnit.SECONDS);
        int committed = 0;
        for (int i = 0; i < 30; i++) {
          try {
            writes.get(i).get(10, TimeUnit.SECONDS);
            assertThat(i % 3).isEqualTo(1);
            committed++;
          } catch (ExecutionException e) {
            assertThat(e.getCause())
                .isInstanceOf(i % 3 == 0 ? IllegalStateException.class : StorageException.class);
          }
        }
        assertThat(committed).isEqualTo(10);
      } finally {
        release.countDown();
        executor.shutdownNow();
      }
      List<Integer> stored =
          shared.read(
              c -> {
                List<Integer> values = new ArrayList<>();
                try (Statement s = c.createStatement();
                    ResultSet rs = s.executeQuery("SELECT v FROM t ORDER BY v")) {
                  while (rs.next()) {
                    values.add(rs.getInt(1));
                  }
                }
                return values;
              });
      assertThat(stored).containsExactly(1, 4, 7, 10, 13, 16, 19, 22, 25, 28);
    }
  }

  @Test
  void anErrorInOneQueuedWriteFailsOnlyThatWrite() throws Exception {
    try (SqliteDatabase shared =
        SqliteDatabase.open(dir.resolve("error/ledger.db"), 2, Duration.ofSeconds(30))) {
      createTable(shared, "CREATE TABLE t (v INTEGER NOT NULL)");
      List<Throwable> outcomes =
          writeAsOneBatch(
              shared,
              List.of(
                  c -> insert(c, 1),
                  c -> {
                    insert(c, 2);
                    throw new AssertionError("broken work");
                  },
                  c -> insert(c, 3)));
      assertThat(outcomes.get(0)).isNull();
      assertThat(outcomes.get(1)).isInstanceOf(AssertionError.class);
      assertThat(outcomes.get(2)).isNull();
      assertThat(values(shared)).containsExactly(1, 3);
    }
  }

  @Test
  void aFailedBatchCommitFailsEveryWriteInIt() throws Exception {
    try (SqliteDatabase shared =
        SqliteDatabase.open(dir.resolve("commit/ledger.db"), 2, Duration.ofSeconds(30))) {
      createTable(shared, "CREATE TABLE t (v INTEGER NOT NULL)");
      createTable(shared, "CREATE TABLE parent (id INTEGER PRIMARY KEY)");
      createTable(
          shared,
          "CREATE TABLE child (pid INTEGER REFERENCES parent(id) DEFERRABLE INITIALLY DEFERRED)");
      List<Throwable> outcomes =
          writeAsOneBatch(
              shared,
              List.of(
                  c -> insert(c, 1),
                  c -> {
                    // the missing parent is only noticed by the commit
                    try (Statement s = c.createStatement()) {
                      s.execute("INSERT INTO child (pid) VALUES (99)");
                    }
                    return null;
                  },
                  c -> insert(c, 3)));
      assertThat(outcomes).allSatisfy(f -> assertThat(f).isInstanceOf(StorageException.class));
      assertThat(values(shared)).isEmpty();
    }
  }

  /** Queues every work behind one held write so they run in a single batch; null means success. */
  private static List<Throwable> writeAsOneBatch(
      SqliteDatabase db, List<SqliteDatabase.Work<Void>> works) throws Exception {
    CountDownLatch holding = new CountDownLatch(1);
    CountDownLatch release = new CountDownLatch(1);
    ExecutorService executor = Executors.newFixedThreadPool(works.size() + 1);
    try {
      Future<?> holder =
          executor.submit(
              () ->
                  db.write(
                      c -> {
                        holding.countDown();
                        await(release);
                        return null;
                      }));
      assertThat(holding.await(5, TimeUnit.SECONDS)).isTrue();
      List<Future<Void>> writes = new ArrayList<>();
      for (SqliteDatabase.Work<Void> work : works) {
        writes.add(executor.submit(() -> db.write(work)));
      }
      long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
      while (db.queuedWrites() < works.size() && System.nanoTime() < deadline) {
        Thread.onSpinWait();
      }
      assertThat(db.queuedWrites()).isEqualTo(works.size());
      release.countDown();
      holder.get(5, TimeUnit.SECONDS);
      List<Throwable> outcomes = new ArrayList<>();
      for (Future<Void> write : writes) {
        try {
          write.get(10, TimeUnit.SECONDS);
          outcomes.add(null);
        } catch (ExecutionException e) {
          outcomes.add(e.getCause());
        }
      }
      return outcomes;
    } finally {
      release.countDown();
      executor.shutdownNow();
    }
  }

  private static void createTable(SqliteDatabase db, String sql) {
    db.write(
        c -> {
          try (Statement s = c.createStatement()) {
            s.execute(sql);
          }
          return null;
        });
  }

  private static List<Integer> values(SqliteDatabase db) {
    return db.read(
        c -> {
          List<Integer> values = new ArrayList<>();
          try (Statement s = c.createStatement();
              ResultSet rs = s.executeQuery("SELECT v FROM t ORDER BY v")) {
            while (rs.next()) {
              values.add(rs.getInt(1));
            }
          }
          return values;
        });
  }

  @Test
  void readersSeeOnlyCommittedData() throws Exception {
    CountDownLatch inserted = new CountDownLatch(1);
    CountDownLatch release = new CountDownLatch(1);
    ExecutorService executor = Executors.newSingleThreadExecutor();
    try {
      Future<?> writer =
          executor.submit(
              () ->
                  database.write(
                      c -> {
                        insert(c, 7);
                        inserted.countDown();
                        await(release);
                        return null;
                      }));
      assertThat(inserted.await(5, TimeUnit.SECONDS)).isTrue();
      assertThat(count()).isZero();
      release.countDown();
      writer.get(5, TimeUnit.SECONDS);
    } finally {
      release.countDown();
      executor.shutdownNow();
    }
    assertThat(count()).isEqualTo(1);
  }

  @Test
  void busyAndLockedSqliteErrorsTranslateToStorageBusy() {
    assertThat(SqliteDatabase.translate(new SQLiteException("busy", SQLiteErrorCode.SQLITE_BUSY)))
        .isInstanceOf(StorageBusyException.class);
    assertThat(
            SqliteDatabase.translate(new SQLiteException("locked", SQLiteErrorCode.SQLITE_LOCKED)))
        .isInstanceOf(StorageBusyException.class);
    assertThat(SqliteDatabase.translate(new SQLException("other")))
        .isInstanceOf(StorageException.class);
  }

  @Test
  void probeReflectsLifecycle() {
    assertThat(database.isReachable()).isTrue();
    database.close();
    assertThat(database.isReachable()).isFalse();
    assertThatThrownBy(() -> database.read(c -> 1)).isInstanceOf(StorageException.class);
    assertThatThrownBy(() -> database.write(c -> 1)).isInstanceOf(StorageException.class);
    database.close();
  }

  @Test
  void walletCreationRollsBackAccountWhenWalletInsertFails() {
    try (ServiceFixture f = new ServiceFixture(dir.resolve("wallet-rollback.db"))) {
      String userId = f.users.register("Alice", "alice", "long enough pw").userId();
      Principal principal = Principal.user(userId, f.ids.newId());
      f.database.write(
          c -> {
            try (Statement s = c.createStatement()) {
              s.execute(
                  "CREATE TRIGGER trg_test_fail_wallet BEFORE INSERT ON wallet "
                      + "BEGIN SELECT RAISE(ABORT, 'injected wallet fault'); END");
            }
            return null;
          });
      assertThatThrownBy(() -> f.wallets.create(principal, userId, "INR"))
          .isInstanceOf(StorageException.class);
      f.database.write(
          c -> {
            try (Statement s = c.createStatement()) {
              s.execute("DROP TRIGGER trg_test_fail_wallet");
            }
            return null;
          });
      int walletAccounts =
          f.database.read(
              c -> {
                try (Statement s = c.createStatement();
                    ResultSet rs =
                        s.executeQuery("SELECT COUNT(*) FROM account WHERE kind = 'WALLET'")) {
                  rs.next();
                  return rs.getInt(1);
                }
              });
      int wallets =
          f.database.read(
              c -> {
                try (Statement s = c.createStatement();
                    ResultSet rs = s.executeQuery("SELECT COUNT(*) FROM wallet")) {
                  rs.next();
                  return rs.getInt(1);
                }
              });
      assertThat(walletAccounts).isZero();
      assertThat(wallets).isZero();
      assertThat(f.reconciliation.reconcile().consistent()).isTrue();
    }
  }

  private String writePragma(String name) {
    SqliteDatabase.Work<String> work = c -> pragma(c, name);
    return database.write(work);
  }

  private String readPragma(String name) {
    SqliteDatabase.Work<String> work = c -> pragma(c, name);
    return database.read(work);
  }

  private int count() {
    return database.read(
        c -> {
          try (Statement s = c.createStatement();
              ResultSet rs = s.executeQuery("SELECT COUNT(*) FROM t")) {
            rs.next();
            return rs.getInt(1);
          }
        });
  }

  private static Void insert(Connection c, int value) throws SQLException {
    try (Statement s = c.createStatement()) {
      s.execute("INSERT INTO t (v) VALUES (" + value + ")");
    }
    return null;
  }

  private static String pragma(Connection c, String name) throws SQLException {
    try (Statement s = c.createStatement();
        ResultSet rs = s.executeQuery("PRAGMA " + name)) {
      rs.next();
      return rs.getString(1);
    }
  }

  private static void await(CountDownLatch latch) {
    try {
      latch.await(10, TimeUnit.SECONDS);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
    }
  }
}
