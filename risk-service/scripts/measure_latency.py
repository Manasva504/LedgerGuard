"""Measures the risk service's latency, and writes reports/latency.json.

    python scripts/measure_latency.py [--requests 5000] [--warmup 200] [--concurrency 8]

Starts the real service (uvicorn, one worker, on a free local port) and times POST /score over HTTP from
a keep-alive client, one request at a time, then from several clients at once. Then times the model
alone, in this process, to show how much of the latency is scoring. Payments are varied, drawn with a
fixed seed from realistic ranges; every response is checked to be a 200.
"""

from __future__ import annotations

import argparse
import http.client
import json
import os
import platform
import socket
import subprocess
import sys
import tempfile
import threading
import time
from pathlib import Path

import numpy as np

sys.path.insert(0, str(Path(__file__).resolve().parent.parent))  # risk-service/, for `risk_service`

from risk_service import config  # noqa: E402
from risk_service.model import RiskModel, write_json  # noqa: E402
from risk_service.validation import FIELDS  # noqa: E402

PAYMENTS = 64  # distinct payments, cycled through


def payments(seed: int = config.SEED) -> list[dict]:
    """Varied raw inputs (features.RAW_INPUTS): some drain the account, some go to new accounts."""
    rng = np.random.default_rng(seed)
    out = []
    for _ in range(PAYMENTS):
        balance = int(rng.integers(10_000, 50_000_000))
        amount = balance if rng.random() < 0.2 else int(rng.integers(1, balance + 1))
        out.append({"amount_paise": amount, "from_balance_paise": balance,
                    "to_balance_paise": 0 if rng.random() < 0.3 else int(rng.integers(1, 100_000_000)),
                    "hour_of_day": int(rng.integers(0, 24)), "to_prior_incoming_count": int(rng.integers(0, 20))})
    return out


def percentiles(samples_ns: list[int]) -> dict:
    ms = np.asarray(samples_ns, dtype=np.float64) / 1e6
    return {"requests": int(ms.size), "mean_ms": round(float(ms.mean()), 3),
            **{f"p{q}_ms": round(float(np.percentile(ms, q)), 3) for q in (50, 90, 95, 99)},
            "max_ms": round(float(ms.max()), 3)}


def free_port() -> int:
    with socket.socket() as s:
        s.bind(("127.0.0.1", 0))
        return s.getsockname()[1]


def start_service(port: int, log) -> subprocess.Popen:
    command = [sys.executable, "-m", "uvicorn", "risk_service.app:app", "--host", "127.0.0.1",
               "--port", str(port), "--workers", "1", "--no-access-log", "--log-level", "warning"]
    process = subprocess.Popen(command, cwd=config.SERVICE_DIR, stdout=subprocess.DEVNULL, stderr=log)
    deadline = time.monotonic() + 60
    while time.monotonic() < deadline:
        if process.poll() is not None:
            raise SystemExit(f"the service exited with code {process.returncode}")
        try:
            connection = http.client.HTTPConnection("127.0.0.1", port, timeout=2)
            connection.request("GET", "/health")
            if connection.getresponse().status == 200:
                connection.close()
                return process
        except OSError:
            time.sleep(0.2)
    process.kill()
    raise SystemExit("the service did not answer /health within 60 s")


def timed_requests(port: int, bodies: list[bytes], count: int, offset: int = 0) -> list[int]:
    """`count` sequential POST /score requests on one keep-alive connection; nanoseconds each."""
    connection = http.client.HTTPConnection("127.0.0.1", port, timeout=10)
    headers = {"Content-Type": "application/json"}
    samples = []
    for i in range(count):
        body = bodies[(offset + i) % len(bodies)]
        start = time.perf_counter_ns()
        connection.request("POST", "/score", body=body, headers=headers)
        response = connection.getresponse()
        data = response.read()
        samples.append(time.perf_counter_ns() - start)
        if response.status != 200:
            raise SystemExit(f"POST /score answered {response.status}: {data[:200]!r}")
    connection.close()
    return samples


def concurrent_requests(port: int, bodies: list[bytes], clients: int, per_client: int) -> tuple[list[int], float]:
    results: list[list[int]] = [[] for _ in range(clients)]
    errors: list[BaseException] = []

    def client(k: int) -> None:
        try:
            results[k] = timed_requests(port, bodies, per_client, offset=k * 7)
        except BaseException as e:  # noqa: BLE001 - reported below
            errors.append(e)

    threads = [threading.Thread(target=client, args=(k,)) for k in range(clients)]
    start = time.perf_counter()
    for thread in threads:
        thread.start()
    for thread in threads:
        thread.join()
    elapsed = time.perf_counter() - start
    if errors:
        raise errors[0]
    return [sample for samples in results for sample in samples], elapsed


def in_process(model: RiskModel, raw: list[dict], count: int, warmup: int) -> dict:
    for i in range(warmup):
        model.score_payment(**raw[i % len(raw)])
    samples = []
    for i in range(count):
        start = time.perf_counter_ns()
        model.score_payment(**raw[i % len(raw)])
        samples.append(time.perf_counter_ns() - start)
    return percentiles(samples)


def main(argv=None) -> None:
    parser = argparse.ArgumentParser(description="Measure POST /score latency.")
    parser.add_argument("--requests", type=int, default=5000)
    parser.add_argument("--warmup", type=int, default=200)
    parser.add_argument("--concurrency", type=int, default=8)
    parser.add_argument("--output", type=Path, default=config.REPORTS_DIR / "latency.json")
    args = parser.parse_args(argv)

    raw = payments()
    json_name = {name: field for field, (name, *_rest) in FIELDS.items()}
    bodies = [json.dumps({json_name[k]: v for k, v in p.items()}).encode() for p in raw]
    model = RiskModel.load(config.model_dir())

    with tempfile.TemporaryFile() as log:
        port = free_port()
        service = start_service(port, log)
        try:
            timed_requests(port, bodies, args.warmup)
            sequential = percentiles(timed_requests(port, bodies, args.requests))
            per_client = args.requests // args.concurrency
            samples, elapsed = concurrent_requests(port, bodies, args.concurrency, per_client)
            concurrent = {**percentiles(samples), "clients": args.concurrency,
                          "throughput_per_s": round(len(samples) / elapsed, 1)}
        finally:
            service.terminate()
            service.wait(timeout=30)

    result = {
        "model_version": model.version,
        "http_sequential": {**sequential, "warmup": args.warmup,
                            "note": "one keep-alive client, one request at a time; client time included"},
        "http_concurrent": concurrent,
        "in_process_score_payment": {**in_process(model, raw, args.requests, args.warmup),
                                     "note": "features, prediction and TreeSHAP reason codes, no HTTP"},
        "environment": {"server": "uvicorn, 1 worker, 127.0.0.1", "client": "Python http.client",
                        "python": platform.python_version(), "os": platform.platform(terse=True),
                        "processor": platform.processor() or platform.machine(), "cpu_count": os.cpu_count()},
    }
    write_json(args.output, result)
    print(json.dumps(result, indent=2))


if __name__ == "__main__":
    main()
