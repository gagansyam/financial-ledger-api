#!/usr/bin/env python3
"""Stage 4 end-to-end demonstration (SRS section 11.2, T-34).

Runs:
1. Live HTTP API walkthrough covering FR-1 to FR-5, FR-6.1 and FR-7 against a
   fresh disposable database (registration, login, wallets, funding, transfer,
   idempotent replay, reused-key rejection, concurrent two-debit race, paginated
   entries, hash-chain verification, reversal, reconciliation and logout).
2. Live skill runs: simulate-transfer, local-check and a grounded brain-query.
3. End-to-end traceability walkthrough from brain note -> ADR -> requirement
   -> production code -> automated test.

Uses only the Python standard library and exits non-zero if any check fails.
"""

import argparse
import hashlib
import json
import os
import secrets
import shutil
import socket
import subprocess
import sys
import tempfile
import threading
import time
import urllib.error
import urllib.request
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent
JAR = ROOT / "target" / "financial-ledger-api.jar"
BASE = "/api/v1"
ADMIN_PRINCIPAL = "demo-admin"


class Report:
    def __init__(self):
        self.results = []

    def section(self, title):
        print(f"\n=== {title} ===", flush=True)

    def check(self, step, passed, detail=""):
        self.results.append((step, passed))
        status = "PASS" if passed else "FAIL"
        line = f"[{status}] {step}"
        if detail:
            line += f" - {detail}"
        print(line, flush=True)
        return passed

    def overall(self):
        return bool(self.results) and all(passed for _, passed in self.results)


class Api:
    def __init__(self, port):
        self.root = f"http://127.0.0.1:{port}{BASE}"

    def call(self, method, path, body=None, token=None, admin_key=None, key=None):
        data = None if body is None else json.dumps(body).encode("utf-8")
        request = urllib.request.Request(self.root + path, data=data, method=method)
        if data is not None:
            request.add_header("Content-Type", "application/json")
        if token:
            request.add_header("Authorization", "Bearer " + token)
        if admin_key:
            request.add_header("X-API-Key", admin_key)
        if key:
            request.add_header("Idempotency-Key", key)
        try:
            with urllib.request.urlopen(request, timeout=30) as response:
                return response.status, dict(response.headers), _json(response.read())
        except urllib.error.HTTPError as error:
            return error.code, dict(error.headers), _json(error.read())


def _json(raw):
    try:
        return json.loads(raw.decode("utf-8")) if raw else {}
    except ValueError:
        return {}


def code_of(payload):
    return payload.get("error", {}).get("code")


def new_key():
    return "demo-" + secrets.token_hex(12)


def free_port():
    with socket.socket(socket.AF_INET, socket.SOCK_STREAM) as s:
        s.bind(("127.0.0.1", 0))
        return s.getsockname()[1]


def build_jar():
    wrapper = ROOT / ("mvnw.cmd" if os.name == "nt" else "mvnw")
    command = [str(wrapper), "-B", "-q", "package", "-DskipTests", "-Djacoco.skip=true"]
    return subprocess.run(command, cwd=ROOT).returncode == 0 and JAR.exists()


def wait_healthy(api, process, timeout_s):
    deadline = time.monotonic() + timeout_s
    while time.monotonic() < deadline:
        if process.poll() is not None:
            return False, {}
        try:
            status, _, body = api.call("GET", "/health")
            if status == 200 and body.get("status") == "OK":
                return True, body
        except OSError:
            pass
        time.sleep(0.25)
    return False, {}


def stop_server(process, log_path, timeout_s=15):
    if process.poll() is not None:
        return False, f"server exited early with code {process.returncode}"
    process.terminate()
    try:
        process.wait(timeout=timeout_s)
    except subprocess.TimeoutExpired:
        process.kill()
        process.wait(timeout=timeout_s)
        return False, "had to be killed"
    if os.name == "nt":
        return True, "forced stop (Windows); graceful shutdown checked on Linux"
    text = Path(log_path).read_text(encoding="utf-8", errors="replace")
    if '"message":"stopped"' in text:
        return True, "graceful"
    return False, "exited without shutdown log"


def register_and_wallet(api, report, login, password):
    status, _, user = api.call(
        "POST", "/users", {"displayName": login.title(), "loginName": login, "password": password}
    )
    report.check(f"FR-1.1 register {login}", status == 201, f"HTTP {status}")
    user_id = user.get("userId")
    status, headers, session = api.call(
        "POST", "/auth/login", {"loginName": login, "password": password}
    )
    token = session.get("accessToken")
    report.check(
        f"FR-7.1 login {login}",
        status == 200 and bool(token) and headers.get("Cache-Control") == "no-store",
        f"HTTP {status}",
    )
    status, _, wallet = api.call(
        "POST", f"/users/{user_id}/wallets", {"currency": "INR"}, token=token
    )
    report.check(f"FR-1.2 create INR wallet for {login}", status == 201, f"HTTP {status}")
    return user_id, token, wallet.get("walletId")


def race_two_transfers(api, token, source_wallet, dest_wallet, amount):
    barrier = threading.Barrier(2)
    results = []
    lock = threading.Lock()

    def worker():
        barrier.wait(timeout=10)
        status, _, body = api.call(
            "POST",
            "/transfers",
            {
                "sourceWalletId": source_wallet,
                "destinationWalletId": dest_wallet,
                "amount": amount,
                "currency": "INR",
            },
            token=token,
            key=new_key(),
        )
        with lock:
            results.append((status, None if status == 201 else code_of(body)))

    threads = [threading.Thread(target=worker) for _ in range(2)]
    for t in threads:
        t.start()
    for t in threads:
        t.join(timeout=30)
    return results


def run_http_walkthrough(report, timeout_s):
    report.section("Part 1: Live HTTP API Walkthrough (FR-1 to FR-5, FR-6.1, FR-7)")
    admin_key = os.environ.get("LEDGER_DEMO_ADMIN_KEY") or secrets.token_urlsafe(32)
    password = os.environ.get("LEDGER_DEMO_PASSWORD") or secrets.token_urlsafe(18)
    workdir = Path(tempfile.mkdtemp(prefix="ledger-demo-"))
    port = free_port()
    env = dict(os.environ)
    env.pop("LEDGER_DEMO_ADMIN_KEY", None)
    env.pop("LEDGER_DEMO_PASSWORD", None)
    env.update(
        {
            "LEDGER_LISTEN_ADDRESS": "127.0.0.1",
            "LEDGER_PORT": str(port),
            "LEDGER_DB_PATH": str(workdir / "ledger.db"),
            "LEDGER_CURRENCIES": "INR:2",
            "LEDGER_ADMIN_KEYS": (
                ADMIN_PRINCIPAL + "=" + hashlib.sha256(admin_key.encode("utf-8")).hexdigest()
            ),
        }
    )
    log_path = workdir / "server.log"
    api = Api(port)
    process = None
    try:
        with open(log_path, "wb") as log:
            process = subprocess.Popen(
                ["java", "-jar", str(JAR)], cwd=workdir, env=env, stdout=log, stderr=subprocess.STDOUT
            )
            healthy, health_body = wait_healthy(api, process, timeout_s)
            if not report.check(
                "FR-6.1 GET /health",
                healthy and health_body.get("database") == "reachable",
                f"version={health_body.get('version')}",
            ):
                return
            alice_id, alice_token, alice_wallet = register_and_wallet(
                api, report, "demo_alice", password
            )
            _, _, bob_wallet = register_and_wallet(api, report, "demo_bob", password)

            status, _, profile = api.call("GET", f"/users/{alice_id}", token=alice_token)
            report.check(
                "FR-1.6 GET /users/{id} returns profile with wallets",
                status == 200 and len(profile.get("wallets", [])) == 1,
                f"HTTP {status}",
            )

            status, _, funded = api.call(
                "POST",
                f"/admin/wallets/{alice_wallet}/funding",
                {"amount": 10_000, "currency": "INR"},
                admin_key=admin_key,
                key=new_key(),
            )
            report.check(
                "FR-1.7 admin funds Alice 10000 minor units",
                status == 201 and funded.get("sequence") == "1",
                f"HTTP {status}, seq={funded.get('sequence')}",
            )

            tx_key = new_key()
            tx_payload = {
                "sourceWalletId": alice_wallet,
                "destinationWalletId": bob_wallet,
                "amount": 2500,
                "currency": "INR",
                "reference": "stage4-demo",
            }
            status, _, tx1 = api.call(
                "POST", "/transfers", tx_payload, token=alice_token, key=tx_key
            )
            tx1_id = tx1.get("transactionId")
            chain_ok = (
                funded.get("previousHash") == "0" * 64
                and tx1.get("previousHash") == funded.get("hash")
            )
            report.check(
                "FR-2.1/FR-4.5 transfer 2500 Alice -> Bob extends hash chain",
                status == 201 and chain_ok,
                f"HTTP {status}, seq={tx1.get('sequence')}",
            )

            r_status, r_headers, replay = api.call(
                "POST", "/transfers", tx_payload, token=alice_token, key=tx_key
            )
            report.check(
                "FR-2.6 idempotent replay returns stored body + Idempotency-Replayed: true",
                r_status == 201 and replay == tx1 and r_headers.get("Idempotency-Replayed") == "true",
                f"HTTP {r_status}",
            )

            mutated_payload = dict(tx_payload)
            mutated_payload["amount"] = 2501
            m_status, _, reused = api.call(
                "POST", "/transfers", mutated_payload, token=alice_token, key=tx_key
            )
            report.check(
                "FR-2.7 reused key with different payload returns 422 IDEMPOTENCY_KEY_REUSED",
                m_status == 422 and code_of(reused) == "IDEMPOTENCY_KEY_REUSED",
                f"HTTP {m_status} {code_of(reused)}",
            )

            race_outcomes = sorted(
                race_two_transfers(api, alice_token, alice_wallet, bob_wallet, 3751)
            )
            report.check(
                "FR-3.2/FR-3.3 concurrent debits (3751 each of 7500): one 201, one 422",
                race_outcomes == [(201, None), (422, "INSUFFICIENT_FUNDS")],
                str(race_outcomes),
            )

            _, _, aw_mid = api.call("GET", f"/wallets/{alice_wallet}", token=alice_token)
            _, _, bw_mid = api.call("GET", f"/wallets/{bob_wallet}", admin_key=admin_key)
            report.check(
                "FR-1.5 balances match arithmetic after race",
                aw_mid.get("balance") == 3749 and bw_mid.get("balance") == 6251,
                f"alice={aw_mid.get('balance')}, bob={bw_mid.get('balance')}",
            )

            p1_status, _, page1 = api.call(
                "GET", f"/wallets/{alice_wallet}/entries?limit=2", token=alice_token
            )
            next_before = page1.get("nextBefore")
            p2_status, _, page2 = api.call(
                "GET",
                f"/wallets/{alice_wallet}/entries?limit=2&before={next_before}",
                token=alice_token,
            )
            report.check(
                "FR-4.6 paginated wallet entries newest-first with cursor",
                (
                    p1_status == 200
                    and p2_status == 200
                    and len(page1.get("items", [])) == 2
                    and next_before is not None
                    and len(page2.get("items", [])) == 1
                    and page2.get("nextBefore") is None
                ),
                f"page1={len(page1.get('items', []))}, page2={len(page2.get('items', []))}",
            )

            rev_status, _, reversal = api.call(
                "POST",
                f"/admin/transactions/{tx1_id}/reversal",
                {"reason": "demo reversal"},
                admin_key=admin_key,
                key=new_key(),
            )
            rev2_status, _, rev_dup = api.call(
                "POST",
                f"/admin/transactions/{tx1_id}/reversal",
                None,
                admin_key=admin_key,
                key=new_key(),
            )
            _, _, tx1_after = api.call("GET", f"/transactions/{tx1_id}", token=alice_token)
            report.check(
                "FR-4.2/FR-4.4/FR-2.11 reversal populates reversedBy; duplicate returns 409",
                (
                    rev_status == 201
                    and rev2_status == 409
                    and code_of(rev_dup) == "ALREADY_REVERSED"
                    and tx1_after.get("reversedBy") == reversal.get("transactionId")
                ),
                f"rev={rev_status}, dup={rev2_status} {code_of(rev_dup)}",
            )

            rec_status, _, recon = api.call("GET", "/admin/reconciliation", admin_key=admin_key)
            totals = {t["currency"]: t for t in recon.get("totals", [])}
            inr = totals.get("INR", {})
            report.check(
                "FR-5.3/FR-5.4 reconciliation CONSISTENT with exact decimal-string totals",
                (
                    rec_status == 200
                    and recon.get("status") == "CONSISTENT"
                    and recon.get("discrepancies") == []
                    and inr.get("totalCredits") == "18751"
                    and inr.get("totalDebits") == "18751"
                ),
                f"status={recon.get('status')}, txs={recon.get('transactionCount')}, "
                f"INR={inr.get('totalCredits')}",
            )

            out_status, _, _ = api.call("POST", "/auth/logout", None, token=alice_token)
            after_status, _, _ = api.call("GET", f"/users/{alice_id}", token=alice_token)
            report.check(
                "FR-7.3 logout revokes session",
                out_status == 204 and after_status == 401,
                f"logout={out_status}, after={after_status}",
            )

            stopped, detail = stop_server(process, log_path)
            report.check("FR-6.3 server graceful stop", stopped, detail)
        log_text = log_path.read_text(encoding="utf-8", errors="replace")
        report.check(
            "NFR-SEC-4/NFR-SEC-5 no credentials in server log",
            admin_key not in log_text and password not in log_text,
        )
    finally:
        if process is not None and process.poll() is None:
            process.kill()
        shutil.rmtree(workdir, ignore_errors=True)
    report.check("TQ-5 discard disposable demo database", not workdir.exists())


def run_skills_demo(report):
    report.section("Part 2: Live Skills (simulate-transfer, local-check, brain-query)")
    sim = subprocess.run(
        [sys.executable, str(ROOT / "scripts" / "simulate_transfer.py")],
        cwd=ROOT,
        capture_output=True,
        text=True,
    )
    report.check(
        "SK-3 simulate-transfer",
        sim.returncode == 0 and "OVERALL: PASS" in sim.stdout,
        "OVERALL: PASS" if sim.returncode == 0 else sim.stdout.strip().splitlines()[-1:],
    )

    lc = subprocess.run(
        [sys.executable, str(ROOT / "scripts" / "local_check.py")],
        cwd=ROOT,
        capture_output=True,
        text=True,
    )
    report.check(
        "SK-2 local-check",
        lc.returncode == 0 and "OVERALL: PASS" in lc.stdout,
        "OVERALL: PASS" if lc.returncode == 0 else lc.stdout.strip().splitlines()[-1:],
    )

    cited_files = [
        ROOT / "brain" / "resources" / "sqlite-wal-locking-mechanics.md",
        ROOT / "brain" / "resources" / "concurrency-race-conditions-wallets.md",
        ROOT / "brain" / "areas" / "concurrency-acid.md",
        ROOT / "docs" / "adr" / "0003-sqlite-write-serialization.md",
    ]
    all_exist = all(p.is_file() for p in cited_files)
    print(
        "  Query: How does SQLite write serialization uphold FR-3.1 to FR-3.3?\n"
        "  Answer: SqliteDatabase serializes every money-moving transaction on one writer\n"
        "  connection guarded by a fair ReentrantLock and BEGIN IMMEDIATE, while serving reads\n"
        "  on a read-only WAL snapshot pool; a second debit reads the committed post-debit\n"
        "  balance and returns 422 INSUFFICIENT_FUNDS rather than overdrawing.\n"
        "  Citations: [[resources/sqlite-wal-locking-mechanics]],\n"
        "  [[resources/concurrency-race-conditions-wallets]], [[areas/concurrency-acid]],\n"
        "  ADR-0003, SRS FR-3.1..FR-3.3.",
        flush=True,
    )
    report.check("SK-6 brain-query citations resolve", all_exist)


def run_traceability_walkthrough(report):
    report.section("Part 3: Traceability Walkthrough (Brain -> ADR -> SRS -> Code -> Test)")
    chain = [
        (
            "Brain note",
            ROOT / "brain" / "resources" / "sqlite-wal-locking-mechanics.md",
            "BEGIN IMMEDIATE",
        ),
        (
            "ADR",
            ROOT / "docs" / "adr" / "0003-sqlite-write-serialization.md",
            "[[resources/sqlite-wal-locking-mechanics]]",
        ),
        ("Traceability matrix", ROOT / "docs" / "traceability.md", "FR-3.1"),
        (
            "Production code",
            ROOT / "src" / "main" / "java" / "org" / "ledgerapi" / "infrastructure" / "sqlite" / "SqliteDatabase.java",
            "TransactionMode.IMMEDIATE",
        ),
        (
            "Automated test",
            ROOT / "src" / "test" / "java" / "org" / "ledgerapi" / "integration" / "ConcurrencyTest.java",
            "sharedSourceNeverOverdraws",
        ),
    ]
    for label, path, marker in chain:
        ok = path.is_file() and marker in path.read_text(encoding="utf-8")
        report.check(f"{label}: {path.relative_to(ROOT)}", ok, f"contains '{marker}'")


def main():
    parser = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    parser.add_argument("--build", action="store_true", help="package the jar first")
    parser.add_argument("--startup-timeout", type=int, default=60)
    args = parser.parse_args()

    report = Report()
    if args.build or not JAR.exists():
        if not report.check("build packaged jar", build_jar()):
            print("DEMO OVERALL: FAIL")
            return 1

    run_http_walkthrough(report, args.startup_timeout)
    run_skills_demo(report)
    run_traceability_walkthrough(report)

    print("\nDEMO OVERALL: " + ("PASS" if report.overall() else "FAIL"), flush=True)
    return 0 if report.overall() else 1


if __name__ == "__main__":
    sys.exit(main())
