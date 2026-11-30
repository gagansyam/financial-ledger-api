#!/usr/bin/env python3
"""Performance run for NFR-PERF-1 to NFR-PERF-5 (plan T-31).

Builds the datasets with scripts/perf/LedgerPerf.java, starts the packaged
server against copies of them on loopback, runs the closed-loop load and the
timed checks, and writes one JSON result file plus a readable summary.

    ./mvnw -B package -DskipTests
    python3 scripts/perf_run.py --workdir /tmp/ledger-perf --out docs/perf

The work directory holds the databases (about 1 GB for the 1M-entry set) and
should be on a local disk, not a network or Windows share mount. Every run is
started from a fresh copy of the seeded database and ends with a
reconciliation that must report CONSISTENT. Any 4xx or 5xx response in a load
phase fails the run. Before each measured phase the script waits for the 1-minute
load average to drop below --max-load and records it.

Latencies are taken from the monotonic clock. Some virtual machines (WSL2 among
them) run that clock at a steady rate offset from real time, so the script measures
the wall/monotonic rate over the whole run and judges every target on values scaled
to real time. A phase whose wall time departs from that rate by more than
MAX_DRIFT_SECONDS (host or VM suspended) fails. Uses only the standard library.
"""

import argparse
import hashlib
import json
import os
import platform
import re
import shutil
import socket
import subprocess
import sys
import time
import urllib.error
import urllib.request
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent
BUILT_JAR = ROOT / "target" / "financial-ledger-api.jar"
JAR = BUILT_JAR
TOOL = ROOT / "scripts" / "perf" / "LedgerPerf.java"
API = "/api/v1"
PASSWORD = "perf-password-2026"
ADMIN_KEY = "perf-admin-key-0123456789abcdef"
# Sessions outlive any phase, so a load run never sees expiry (perf runs only).
SESSION_MINUTES = "1440"
MAX_DRIFT_SECONDS = 5.0

TARGETS = {
    "transferP95Ms": 100.0,
    "readP95Ms": 50.0,
    "throughputPerSecond": 100.0,
    "reconcileSeconds": 10.0,
    "startupSeconds": 5.0,
}


def log(message):
    print(time.strftime("%H:%M:%S"), message, flush=True)


def run_text(command):
    try:
        return subprocess.run(command, capture_output=True, text=True, check=False).stdout.strip()
    except OSError:
        return ""


def machine_info(workdir):
    cpu = "unknown"
    try:
        for line in Path("/proc/cpuinfo").read_text().splitlines():
            if line.startswith("model name"):
                cpu = line.split(":", 1)[1].strip()
                break
    except OSError:
        cpu = platform.processor() or "unknown"
    ram_gib = None
    try:
        for line in Path("/proc/meminfo").read_text().splitlines():
            if line.startswith("MemTotal"):
                ram_gib = round(int(line.split()[1]) / 1024 / 1024, 1)
    except OSError:
        pass
    java = subprocess.run(["java", "-version"], capture_output=True, text=True).stderr
    pom = (ROOT / "pom.xml").read_text()

    def pom_property(name):
        found = re.search(rf"<{name}>([^<]+)</{name}>", pom)
        return found.group(1) if found else "unknown"

    return {
        "cpu": cpu,
        "logicalCores": os.cpu_count(),
        "ramGiB": ram_gib,
        "os": platform.platform(),
        "filesystem": run_text(["df", "-T", str(workdir)]).splitlines()[-1:],
        "java": java.strip().splitlines()[:3],
        "jvmOptions": "defaults (no -X flags)",
        "build": "shaded jar from ./mvnw -B package (production build), run from the work directory",
        "jarSha256": hashlib.sha256(BUILT_JAR.read_bytes()).hexdigest(),
        "javalin": pom_property("javalin.version"),
        "sqliteJdbc": pom_property("sqlite-jdbc.version"),
        "sqliteSettings": ("WAL, synchronous=FULL, foreign_keys=ON, busy_timeout=5000, cache_size=-65536, "
                           "temp_store=MEMORY, wal_autocheckpoint=10000, single writer with group commit (ADR-0013)"),
        "commit": run_text(["git", "-C", str(ROOT), "rev-parse", "--short", "HEAD"]),
        "workingTreeClean": run_text(["git", "-C", str(ROOT), "status", "--porcelain"]) == "",
    }


def tool(args, log_file):
    command = ["java", "-cp", str(JAR), str(TOOL)] + [str(a) for a in args]
    with open(log_file, "a") as err:
        out = subprocess.run(command, stdout=subprocess.PIPE, stderr=err, text=True, check=False)
    if out.returncode != 0:
        raise SystemExit(f"LedgerPerf {args[0]} failed; see {log_file}")
    return json.loads(out.stdout.strip().splitlines()[-1])


def free_port():
    with socket.socket(socket.AF_INET, socket.SOCK_STREAM) as s:
        s.bind(("127.0.0.1", 0))
        return s.getsockname()[1]


def request(port, path, admin=False, timeout=600):
    req = urllib.request.Request(f"http://127.0.0.1:{port}{API}{path}")
    if admin:
        req.add_header("X-API-Key", ADMIN_KEY)
    with urllib.request.urlopen(req, timeout=timeout) as response:
        return response.status, json.loads(response.read().decode("utf-8"))


class Server:
    """The packaged server on loopback against one database file."""

    def __init__(self, db, log_file):
        self.db = db
        self.port = free_port()
        self.log_file = log_file
        self.process = None

    def start(self):
        env = dict(os.environ)
        env.update({
            "LEDGER_DB_PATH": str(self.db),
            "LEDGER_PORT": str(self.port),
            "LEDGER_LISTEN_ADDRESS": "127.0.0.1",
            "LEDGER_ADMIN_KEYS": "perf=" + hashlib.sha256(ADMIN_KEY.encode()).hexdigest(),
            "LEDGER_SESSION_LIFETIME_MINUTES": SESSION_MINUTES,
        })
        started = time.perf_counter()
        with open(self.log_file, "a") as out:
            self.process = subprocess.Popen(["java", "-jar", str(JAR)], env=env, stdout=out,
                                            stderr=subprocess.STDOUT)
        deadline = started + 60
        while time.perf_counter() < deadline:
            if self.process.poll() is not None:
                raise SystemExit(f"server exited early; see {self.log_file}")
            try:
                status, body = request(self.port, "/health", timeout=2)
                if status == 200 and body.get("status") == "OK":
                    return time.perf_counter() - started
            except (urllib.error.URLError, OSError, ValueError):
                pass
            time.sleep(0.02)
        self.stop()
        raise SystemExit("server did not become healthy within 60 s")

    def stop(self):
        if self.process and self.process.poll() is None:
            self.process.terminate()
            try:
                self.process.wait(timeout=30)
            except subprocess.TimeoutExpired:
                self.process.kill()
                self.process.wait()
        self.process = None

    def __enter__(self):
        return self

    def __exit__(self, *exc):
        self.stop()


def copy_db(source, target):
    for suffix in ("", "-wal", "-shm"):
        Path(str(target) + suffix).unlink(missing_ok=True)
    shutil.copyfile(source, target)
    # Flush the copy so a timed phase does not pay for writing back the harness's own file.
    os.sync()
    return target


def checkpoint(db):
    """Folds the WAL into the main file so a plain copy holds the whole dataset."""
    code = ("import java.sql.*; public class C { public static void main(String[] a) throws Exception {"
            " try (Connection c = DriverManager.getConnection(\"jdbc:sqlite:\" + a[0]);"
            " Statement s = c.createStatement()) { s.execute(\"PRAGMA wal_checkpoint(TRUNCATE)\"); } } }")
    source = Path(db).parent / "C.java"
    source.write_text(code)
    subprocess.run(["java", "-cp", str(JAR), str(source), str(db)], check=True)
    source.unlink()


def reconcile(port):
    started = time.perf_counter()
    status, body = request(port, "/admin/reconciliation", admin=True)
    return {
        "seconds": round(time.perf_counter() - started, 3),
        "httpStatus": status,
        "status": body["status"],
        "entryCount": int(body["entryCount"]),
        "transactionCount": int(body["transactionCount"]),
        "discrepancies": len(body["discrepancies"]),
    }


def quiet_machine(max_load, wait_seconds=300):
    """Waits until the 1-minute load average is below max_load; returns the load seen."""
    deadline = time.monotonic() + wait_seconds
    while os.getloadavg()[0] > max_load and time.monotonic() < deadline:
        time.sleep(10)
    load = [round(x, 2) for x in os.getloadavg()]
    log(f"load average before phase: {load}")
    return load


class Measured:
    """Records the load before a phase and the wall/monotonic clock drift across it."""

    def __init__(self, max_load):
        self.max_load = max_load
        self.info = {}

    def __enter__(self):
        self.info["loadAverageBefore"] = quiet_machine(self.max_load)
        self.wall, self.mono = time.time(), time.monotonic()
        return self.info

    def __exit__(self, *exc):
        elapsed = time.monotonic() - self.mono
        self.info["elapsedSeconds"] = round(elapsed, 2)
        self.info["wallSeconds"] = round(time.time() - self.wall, 2)


def steady(phase, rate):
    """Records how far a phase's wall time departs from the run's clock rate."""
    phase["clockDriftSeconds"] = round(abs(phase["wallSeconds"] - phase["elapsedSeconds"] * rate), 2)
    return phase["clockDriftSeconds"] <= MAX_DRIFT_SECONDS


def clean(run, rate):
    return run["serverErrors"] == 0 and not run["failures"] and steady(run["phase"], rate)


def load_run(db, mode, args, users, log_file):
    with Server(db, log_file) as server, Measured(args.max_load) as phase:
        server.start()
        result = tool(["load", "--port", server.port, "--mode", mode, "--clients", args.clients,
                       "--warmup", args.warmup, "--duration", args.duration, "--seed", args.seed,
                       "--users", users, "--password", PASSWORD, "--run-id", f"{mode}{args.seed}"],
                      log_file)
        result["finalReconciliation"] = reconcile(server.port)
    result["phase"] = phase
    return result


def main():
    parser = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    parser.add_argument("--workdir", type=Path, required=True)
    parser.add_argument("--out", type=Path, default=ROOT / "docs" / "perf")
    parser.add_argument("--seed", type=int, default=20261129)
    parser.add_argument("--users", type=int, default=10_000)
    parser.add_argument("--entries", type=int, default=100_000)
    parser.add_argument("--large-entries", type=int, default=1_000_000)
    parser.add_argument("--clients", type=int, default=20)
    parser.add_argument("--warmup", type=int, default=30)
    parser.add_argument("--duration", type=int, default=120)
    parser.add_argument("--repeats", type=int, default=3)
    parser.add_argument("--seed-threads", type=int, default=20)
    parser.add_argument("--max-load", type=float, default=3.0)
    args = parser.parse_args()

    global JAR
    if not BUILT_JAR.is_file():
        raise SystemExit("missing target/financial-ledger-api.jar; run ./mvnw -B package -DskipTests")
    args.workdir.mkdir(parents=True, exist_ok=True)
    # Run the jar from the work directory so class loading does not depend on the checkout's disk.
    JAR = args.workdir / "financial-ledger-api.jar"
    shutil.copyfile(BUILT_JAR, JAR)
    args.out.mkdir(parents=True, exist_ok=True)
    log_file = args.workdir / "perf-run.log"
    base = args.workdir / f"dataset-{args.users}u-{args.entries}e-seed{args.seed}.db"
    large = args.workdir / f"dataset-{args.users}u-{args.large_entries}e-seed{args.seed}.db"
    results = {"machine": machine_info(args.workdir), "seed": args.seed, "targets": TARGETS,
               "settings": {"clients": args.clients, "warmupSeconds": args.warmup,
                            "measuredSeconds": args.duration, "repeats": args.repeats,
                            "sessionLifetimeMinutes": int(SESSION_MINUTES), "maxLoad": args.max_load}}

    if not base.exists():
        log(f"seeding {base.name}")
        results["seedBase"] = tool(["seed", "--db", base, "--users", args.users, "--entries", args.entries,
                                    "--seed", args.seed, "--password", PASSWORD,
                                    "--threads", args.seed_threads], log_file)
        checkpoint(base)
    run_wall, run_mono = time.time(), time.monotonic()
    results["baseDatabaseBytes"] = base.stat().st_size
    work = args.workdir / "run.db"

    log("PERF-1/2 transfer load")
    results["transfer"] = load_run(copy_db(base, work), "transfer", args, args.users, log_file)
    log(json.dumps(results["transfer"]))
    log("PERF-1 wallet read load")
    results["read"] = load_run(copy_db(base, work), "read", args, args.users, log_file)
    log(json.dumps(results["read"]))

    log("PERF-3 reconciliation of the base dataset")
    with Server(copy_db(base, work), log_file) as server:
        server.start()
        with Measured(args.max_load) as phase:
            results["reconcileBase"] = [reconcile(server.port) for _ in range(args.repeats)]
        results["reconcilePhase"] = phase
    log(json.dumps(results["reconcileBase"]))

    if not large.exists():
        log(f"extending a copy to {large.name}")
        copy_db(base, large)
        results["seedLarge"] = tool(["seed", "--db", large, "--users", args.users,
                                     "--entries", args.large_entries, "--seed", args.seed,
                                     "--password", PASSWORD, "--threads", args.seed_threads], log_file)
        checkpoint(large)
    results["largeDatabaseBytes"] = large.stat().st_size

    log("PERF-5 startup on the large dataset")
    startups = []
    with Measured(args.max_load) as phase:
        for _ in range(args.repeats):
            with Server(copy_db(large, work), log_file) as server:
                startups.append(round(server.start(), 3))
    results["startupSeconds"] = startups
    results["startupPhase"] = phase
    log(json.dumps(startups))

    log("PERF-4 functional check on the large dataset")
    results["large"] = load_run(copy_db(large, work), "transfer", argparse.Namespace(
        clients=args.clients, warmup=5, duration=30, seed=args.seed, max_load=args.max_load),
        args.users, log_file)
    log(json.dumps(results["large"]))

    rate = (time.time() - run_wall) / (time.monotonic() - run_mono)
    results["clockRate"] = round(rate, 4)
    t, r, big = results["transfer"], results["read"], results["large"]
    results["realTime"] = {
        "transferP95Ms": round(t["p95Ms"] * rate, 2),
        "readP95Ms": round(r["p95Ms"] * rate, 2),
        "throughputPerSecond": round(t["throughputPerSecond"] / rate, 2),
        "reconcileSeconds": [round(x["seconds"] * rate, 3) for x in results["reconcileBase"]],
        "startupSeconds": [round(s * rate, 3) for s in startups],
    }
    real = results["realTime"]
    checks = {
        "NFR-PERF-1 transfer p95": real["transferP95Ms"] <= TARGETS["transferP95Ms"] and clean(t, rate),
        "NFR-PERF-1 wallet read p95": real["readP95Ms"] <= TARGETS["readP95Ms"] and clean(r, rate),
        "NFR-PERF-2 throughput": real["throughputPerSecond"] >= TARGETS["throughputPerSecond"] and clean(t, rate),
        "NFR-PERF-3 reconcile": steady(results["reconcilePhase"], rate)
        and all(s <= TARGETS["reconcileSeconds"] for s in real["reconcileSeconds"])
        and all(x["status"] == "CONSISTENT" and x["entryCount"] >= args.entries for x in results["reconcileBase"]),
        "NFR-PERF-4 large dataset": big["finalReconciliation"]["status"] == "CONSISTENT"
        and big["finalReconciliation"]["entryCount"] >= args.large_entries and clean(big, rate),
        "NFR-PERF-5 startup": steady(results["startupPhase"], rate)
        and all(s <= TARGETS["startupSeconds"] for s in real["startupSeconds"]),
        "every run CONSISTENT": all(x["finalReconciliation"]["status"] == "CONSISTENT" for x in (t, r, big)),
    }
    results["checks"] = checks
    log(f"clock rate {results['clockRate']}; real-time values {json.dumps(real)}")
    out_file = args.out / "perf-results.json"
    out_file.write_text(json.dumps(results, indent=2) + "\n")
    for name, passed in checks.items():
        print(f"[{'PASS' if passed else 'FAIL'}] {name}")
    print(f"results: {out_file}")
    return 0 if all(checks.values()) else 1


if __name__ == "__main__":
    sys.exit(main())
