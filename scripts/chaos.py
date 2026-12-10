#!/usr/bin/env python3
"""Multi-instance billing chaos test (standard library only).

Starts several Marquee instances against one PostgreSQL, signs members up through all of them under load, moves the
shared clock past the billing date, kills one instance with SIGKILL while the renewal run is in flight, and audits:
every due subscription renewed, no invoice charged twice, every event delivered, no member messaged twice.

  python3 scripts/chaos.py --jar target/marquee.jar --instances 3 --signups 3000 --kafka
"""

import argparse
import json
import os
import signal
import subprocess
import sys
import time
import urllib.error
import urllib.request
import uuid
from collections import Counter
from concurrent.futures import ThreadPoolExecutor

TOKENS = ["tok_visa"] * 18 + ["tok_flaky", "tok_insufficient_funds"]  # 5% flaky processor, 5% declined cards


def call(method, url, body=None, headers=None, timeout=30):
    data = json.dumps(body).encode() if body is not None else None
    req = urllib.request.Request(url, data=data, method=method,
                                 headers={"Content-Type": "application/json", **(headers or {})})
    try:
        with urllib.request.urlopen(req, timeout=timeout) as resp:
            raw = resp.read()
            return resp.status, json.loads(raw) if raw else None
    except urllib.error.HTTPError as e:
        raw = e.read()
        return e.code, json.loads(raw) if raw else None
    except (urllib.error.URLError, TimeoutError, ConnectionError) as e:
        return 0, {"error": str(e)}


def start(jar, port, name, extra):
    log = open(f"{name}.log", "w")
    args = ["java", "-Xmx512m", "-jar", jar, f"--server.port={port}", f"--marquee.instance-id={name}",
            "--marquee.sim.enabled=true", "--marquee.clock=db", "--marquee.billing.poll-interval=200ms",
            "--marquee.billing.lease=10s", *extra]
    return subprocess.Popen(args, stdout=log, stderr=subprocess.STDOUT)


def wait_healthy(port, timeout=180):
    deadline = time.time() + timeout
    while time.time() < deadline:
        status, body = call("GET", f"http://localhost:{port}/actuator/health", timeout=5)
        if status == 200 and body and body.get("status") == "UP":
            return
        time.sleep(1)
    raise SystemExit(f"instance on port {port} did not become healthy")


def percentile(values, p):
    values = sorted(values)
    return values[min(len(values) - 1, int(round(p / 100 * (len(values) - 1))))]


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--jar", default="target/marquee.jar")
    ap.add_argument("--instances", type=int, default=3)
    ap.add_argument("--signups", type=int, default=3000)
    ap.add_argument("--warmup", type=int, default=300, help="untimed sign-ups before the measured ones")
    ap.add_argument("--concurrency", type=int, default=32)
    ap.add_argument("--kill-after", type=float, default=1.0, help="seconds into the billing run")
    ap.add_argument("--kafka", action="store_true", help="member events over Kafka (KAFKA_BOOTSTRAP)")
    ap.add_argument("--out", default="chaos-results.json")
    args = ap.parse_args()

    extra = []
    if args.kafka:
        extra += ["--marquee.messaging.transport=kafka",
                  "--spring.kafka.consumer.properties.session.timeout.ms=10000",
                  "--spring.kafka.consumer.properties.heartbeat.interval.ms=2000"]
    ports = [8081 + i for i in range(args.instances)]
    procs = {port: start(args.jar, port, f"node-{i}", extra) for i, port in enumerate(ports)}
    try:
        for port in ports:
            wait_healthy(port)
        run = uuid.uuid4().hex[:8]

        def signup(i):
            port = ports[i % len(ports)]
            body = {"email": f"m{i}-{run}@example.com", "country": "US", "plan": "STANDARD",
                    "paymentToken": TOKENS[i % len(TOKENS)]}
            t0 = time.perf_counter()
            status, _ = call("POST", f"http://localhost:{port}/v1/signups", body, {"Idempotency-Key": str(uuid.uuid4())})
            return status, time.perf_counter() - t0

        # Warm the JVMs up (these members are billed too, but not timed).
        with ThreadPoolExecutor(args.concurrency) as pool:
            warmup = list(pool.map(signup, range(args.signups, args.signups + args.warmup)))
        warm_created = sum(1 for s, _ in warmup if s == 201)

        t0 = time.perf_counter()
        with ThreadPoolExecutor(args.concurrency) as pool:
            results = list(pool.map(signup, range(args.signups)))
        signup_seconds = time.perf_counter() - t0
        statuses = Counter(s for s, _ in results)
        latencies = [d * 1000 for s, d in results if s in (201, 402)]
        created = statuses.get(201, 0) + warm_created

        victim_port = ports[1] if len(ports) > 1 else None
        call("POST", f"http://localhost:{ports[0]}/admin/clock/advance", {"seconds": 32 * 86400})
        billing_start = time.perf_counter()
        killed = False
        mid = None
        if victim_port:
            time.sleep(args.kill_after)
            _, mid = call("GET", f"http://localhost:{ports[0]}/admin/audit")
            procs[victim_port].send_signal(signal.SIGKILL)
            procs[victim_port].wait()
            killed = True
        survivor = ports[0]

        deadline = time.time() + 300
        audit = {}
        while time.time() < deadline:
            _, audit = call("GET", f"http://localhost:{survivor}/admin/audit")
            if audit and audit["due_now"] == 0 and audit["renewals_paid"] >= created and audit["unpublished_events"] == 0:
                break
            time.sleep(0.5)
        billing_seconds = time.perf_counter() - billing_start

        expected_notifications = 2 * created  # welcome + payment receipt per member
        while time.time() < deadline and audit.get("notifications", 0) < expected_notifications:
            time.sleep(1)
            _, audit = call("GET", f"http://localhost:{survivor}/admin/audit")

        checks = {
            "every member renewed": audit.get("renewals_paid") == created,
            "no subscription left due": audit.get("due_now") == 0,
            "no invoice charged twice": audit.get("invoices_charged_twice") == 0,
            "every paid invoice has exactly one processor charge": audit.get("paid_without_exactly_one_charge") == 0,
            "every event published": audit.get("unpublished_events") == 0,
            "every member messaged exactly once per event": audit.get("notifications") == expected_notifications,
            "no failed sign-up requests": sum(v for k, v in statuses.items() if k not in (201, 402)) == 0,
        }
        result = {
            "instances": args.instances,
            "transport": "kafka" if args.kafka else "inprocess",
            "signups": {"requests": args.signups, "created": statuses.get(201, 0), "declined": statuses.get(402, 0),
                        "warmup_created": warm_created,
                        "other": {str(k): v for k, v in statuses.items() if k not in (201, 402)},
                        "seconds": round(signup_seconds, 2),
                        "per_second": round(args.signups / signup_seconds, 1),
                        "latency_ms": {"p50": round(percentile(latencies, 50), 1),
                                       "p95": round(percentile(latencies, 95), 1),
                                       "p99": round(percentile(latencies, 99), 1)}},
            "billing": {"renewals": audit.get("renewals_paid"), "seconds": round(billing_seconds, 2),
                        "killed_instance": f"node-1 (SIGKILL {args.kill_after}s into the run)" if killed else None,
                        "renewals_before_kill": mid.get("renewals_paid") if killed and mid else None},
            "audit": audit,
            "checks": checks,
        }
        with open(args.out, "w") as fh:
            json.dump(result, fh, indent=1)
        summary(result)
        print(json.dumps(result, indent=1))
        return 0 if all(checks.values()) else 1
    finally:
        for p in procs.values():
            if p.poll() is None:
                p.terminate()
        for p in procs.values():
            try:
                p.wait(timeout=20)
            except subprocess.TimeoutExpired:
                p.kill()


def summary(r):
    s, b = r["signups"], r["billing"]
    killed = b["killed_instance"] or "no instance killed"
    if b["renewals_before_kill"] is not None:
        killed += f" ({b['renewals_before_kill']} renewals done before the kill)"
    lines = [
        f"### Chaos run: {r['instances']} instances, events over {r['transport']}",
        "",
        "| Measure | Result |",
        "|---|---|",
        f"| Sign-ups | {s['requests']} requests ({s['created']} created, {s['declined']} declined) in {s['seconds']} s "
        f"= {s['per_second']}/s; p50 {s['latency_ms']['p50']} ms, p95 {s['latency_ms']['p95']} ms, "
        f"p99 {s['latency_ms']['p99']} ms |",
        f"| Renewal run | {b['renewals']} renewals in {b['seconds']} s; {killed} |",
    ]
    for name, ok in r["checks"].items():
        lines.append(f"| {name} | {'PASS' if ok else 'FAIL'} |")
    text = "\n".join(lines) + "\n"
    path = os.environ.get("GITHUB_STEP_SUMMARY")
    if path:
        with open(path, "a") as fh:
            fh.write(text)


if __name__ == "__main__":
    sys.exit(main())
