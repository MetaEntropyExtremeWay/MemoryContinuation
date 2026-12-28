package com.meew.support;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Dedicated test PostgreSQL instance, fully isolated from the dev (5433) and delivery (5435)
 * instances: same portable PG binaries (dev/pg/pgsql), own data dir (dev/test-pgdata), port 5436.
 * Idempotent: the first call in a JVM initdbs/starts it if needed, then drops and recreates
 * lmg_mem_test so Flyway migrates a clean schema for the test run. Later calls are no-ops.
 *
 * Timing note: callers must invoke {@link #ensureRunning()} from inside a
 * {@code @DynamicPropertySource} method (side effect), NOT from {@code @BeforeAll} — the Spring
 * extension prepares the context before user @BeforeAll methods run, so a @BeforeAll hook is too
 * late to stop Flyway from migrating the default (dev) database.
 */
public final class TestPg {

  public static final String HOST = "127.0.0.1";
  public static final int PORT = 5436;
  public static final String USER = "lmg";
  public static final String DB = "lmg_mem_test";

  private static final AtomicBoolean READY = new AtomicBoolean(false);

  private TestPg() {
  }

  public static String jdbcUrl() {
    return "jdbc:postgresql://" + HOST + ":" + PORT + "/" + DB;
  }

  public static synchronized void ensureRunning() {
    if (READY.get()) {
      return;
    }
    Path root = projectRoot();
    Path bin = binDir();
    if (!Files.exists(bin.resolve(pg("psql")))) {
      throw new IllegalStateException(
          "PostgreSQL binaries not found at " + bin + " — default is the repo's portable PG"
              + " (dev/pg/pgsql, not in git). Run tests with your own pgvector-enabled install"
              + " by pointing LMG_MEM_TEST_PG_BIN at its bin/ (see README: tests).");
    }
    Path data = root.resolve("dev").resolve("test-pgdata");
    try {
      if (!Files.exists(data.resolve("PG_VERSION"))) {
        run(bin, "initdb", "-D", data.toString(), "-U", USER, "-A", "trust",
            "--locale=C", "--encoding=UTF8");
        Files.write(data.resolve("postgresql.conf"),
            ("\nport = " + PORT + "\nlisten_addresses = '" + HOST + "'\n")
                .getBytes(StandardCharsets.UTF_8),
            StandardOpenOption.CREATE, StandardOpenOption.APPEND);
      }
      if (!isRunning(bin, data)) {
        run(bin, "pg_ctl", "-D", data.toString(), "-l",
            data.getParent().resolve("test-pg.log").toString(), "-w", "start");
      }
      waitReady(bin);
      run(bin, "dropdb", "-h", HOST, "-p", String.valueOf(PORT), "-U", USER,
          "--if-exists", DB);
      run(bin, "createdb", "-h", HOST, "-p", String.valueOf(PORT), "-U", USER, DB);
      READY.set(true);
    } catch (IOException e) {
      throw new IllegalStateException("Test PG bootstrap failed: " + e.getMessage(), e);
    }
  }

  private static Path projectRoot() {
    Path dir = Path.of(System.getProperty("user.dir"));
    for (Path p = dir; p != null; p = p.getParent()) {
      if (Files.exists(p.resolve("dev").resolve("pg").resolve("pgsql").resolve("bin"))) {
        return p;
      }
    }
    return dir;
  }

  /**
   * Bin dir of the PG used for tests: LMG_MEM_TEST_PG_BIN wins over the repo's portable
   * dev/ install (which is not in git — a fresh clone without dev/ needs the override).
   * The install must carry the pgvector extension binaries (test migrations create it).
   */
  private static Path binDir() {
    String override = System.getenv("LMG_MEM_TEST_PG_BIN");
    if (override != null && !override.isBlank()) {
      return Path.of(override.trim());
    }
    return projectRoot().resolve("dev").resolve("pg").resolve("pgsql").resolve("bin");
  }

  private static boolean isRunning(Path bin, Path data) throws IOException {
    ProcessBuilder pb = new ProcessBuilder(command(bin, "pg_ctl", "-D", data.toString(), "status"));
    pb.redirectErrorStream(true);
    Process p = pb.start();
    try {
      // Never read the stream on success: a daemon descendant may hold the write end and
      // the pipe would never EOF (same trap as pg_ctl start below).
      return p.waitFor(30, TimeUnit.SECONDS) && p.exitValue() == 0;
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw new IllegalStateException("Interrupted while checking pg_ctl status", e);
    }
  }

  private static void waitReady(Path bin) {
    for (int i = 0; i < 60; i++) {
      try {
        ProcessBuilder pb = new ProcessBuilder(command(bin, "psql", "-h", HOST,
            "-p", String.valueOf(PORT), "-U", USER, "-d", "postgres", "-tAc", "SELECT 1"));
        pb.redirectErrorStream(true);
        Process p = pb.start();
        if (p.waitFor(15, TimeUnit.SECONDS) && p.exitValue() == 0) {
          return;
        }
        p.destroyForcibly();
      } catch (IOException e) {
        throw new IllegalStateException("Test PG readiness probe failed: " + e.getMessage(), e);
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
        throw new IllegalStateException("Interrupted while waiting for test PG", e);
      }
      try {
        Thread.sleep(500);
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
        throw new IllegalStateException("Interrupted while waiting for test PG", e);
      }
    }
    throw new IllegalStateException("Test PG not ready on " + HOST + ":" + PORT
        + " after 30s (see dev/test-pg.log)");
  }

  private static void run(Path bin, String exe, String... args) throws IOException {
    ProcessBuilder pb = new ProcessBuilder(command(bin, exe, args));
    pb.redirectErrorStream(true);
    Process p = pb.start();
    try {
      if (!p.waitFor(120, TimeUnit.SECONDS)) {
        p.destroyForcibly();
        throw new IllegalStateException(exe + " timed out");
      }
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw new IllegalStateException("Interrupted while running " + exe, e);
    }
    if (p.exitValue() != 0) {
      // Safe to read here: the direct child has exited, so nothing of ITS writes is pending.
      String out = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
      throw new IllegalStateException(exe + " exited " + p.exitValue() + ": " + out);
    }
    // Success: never read the stream. pg_ctl start spawns postgres, which inherits the pipe
    // write end and keeps it open forever — reading would block past any timeout.
  }

  private static String[] command(Path bin, String exe, String... args) {
    String[] cmd = new String[args.length + 1];
    cmd[0] = bin.resolve(pg(exe)).toString();
    System.arraycopy(args, 0, cmd, 1, args.length);
    return cmd;
  }

  private static String pg(String exe) {
    return System.getProperty("os.name", "").toLowerCase().contains("win") ? exe + ".exe" : exe;
  }
}
