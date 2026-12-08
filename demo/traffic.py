"""Traffic generator for the LedgerGuard demo: a steady stream of payments, some of them fraud-like.

Standard library only. Run it against a running app (the demo starts it for you):

    python demo/traffic.py                          # http://127.0.0.1:8081, 20 payments/s, until Ctrl+C
    python demo/traffic.py --rate 50 --duration 60 --summary-json target/demo/traffic-summary.json

The mix it aims for (each payment picks a kind at random with these weights):

    everyday   85%  Rs 100 - Rs 5,000 between established accounts
    large       6%  Rs 1,00,000 - Rs 2,50,000 between established accounts
    empties     3%  a fresh account sends its whole balance to a never-paid account (PaySim's fraud pattern)
    most        2%  a fresh account sends 99.9% of its balance to a never-paid account
    overdraft   2%  more than the sender's balance
    replay      2%  an earlier request sent again with the same Idempotency-Key

Every 5 s it prints what it sent and what came back; at the end (Ctrl+C or --duration) the mix it actually
produced: how many of each kind and every outcome, by status, decider and reason.
"""

from __future__ import annotations

import argparse
import http.client
import json
import os
import random
import sys
import threading
import time
import uuid
from collections import Counter, deque
from urllib.parse import urlsplit

KINDS = {  # kind: target share, percent
    "everyday": 85,
    "large": 6,
    "empties": 3,
    "most": 2,
    "overdraft": 2,
    "replay": 2,
}

EVERYDAY_FUNDING = 10_000_000       # Rs 1,00,000 per everyday sender, topped up when low
LARGE_FUNDING = 200_000_000         # Rs 20,00,000 per large sender
RECEIVER_FUNDING = 100_000          # receivers start with Rs 1,000: an account that is in use
EMPTIES_BALANCE = 1_000_000         # Rs 10,000, all of it
MOST_BALANCE = 4_000_000            # Rs 40,000, 99.9% of it


class Api:
    """One keep-alive HTTP connection to the app (one per thread)."""

    def __init__(self, base_url: str):
        parts = urlsplit(base_url)
        self.host = parts.hostname or "127.0.0.1"
        self.port = parts.port or 80
        self.conn = None

    def request(self, method: str, path: str, body: dict | None = None, key: str | None = None):
        """Returns (status, headers dict with lower-case names, parsed JSON or None). Raises OSError if the
        app cannot be reached after one reconnect."""
        payload = None if body is None else json.dumps(body, separators=(",", ":")).encode("utf-8")
        headers = {"Accept": "application/json"}
        if payload is not None:
            headers["Content-Type"] = "application/json"
        if key is not None:
            headers["Idempotency-Key"] = key
        for attempt in (1, 2):
            try:
                if self.conn is None:
                    self.conn = http.client.HTTPConnection(self.host, self.port, timeout=30)
                self.conn.request(method, path, body=payload, headers=headers)
                response = self.conn.getresponse()
                raw = response.read()
                found = {k.lower(): v for k, v in response.getheaders()}
                parsed = json.loads(raw.decode("utf-8")) if raw else None
                return response.status, found, parsed
            except (OSError, http.client.HTTPException):
                if self.conn is not None:
                    self.conn.close()
                self.conn = None
                if attempt == 2:
                    raise
        raise AssertionError("unreachable")

    def create_account(self, name: str) -> int:
        status, _, body = self.request("POST", "/accounts", {"name": name})
        if status != 201:
            raise RuntimeError(f"POST /accounts: {status} {body}")
        return body["id"]

    def fund(self, account_id: int, paise: int) -> None:
        status, _, body = self.request("POST", f"/accounts/{account_id}/fund", {"amountPaise": paise})
        if status != 200:
            raise RuntimeError(f"POST /accounts/{account_id}/fund: {status} {body}")

    def balance(self, account_id: int) -> int:
        status, _, body = self.request("GET", f"/accounts/{account_id}")
        if status != 200:
            raise RuntimeError(f"GET /accounts/{account_id}: {status} {body}")
        return body["balancePaise"]


def outcome_of(status: int, body: dict | None, replayed: bool) -> str:
    """'POSTED MODEL', 'REVIEW FALLBACK LARGE_AMOUNT', 'DECLINED INSUFFICIENT_FUNDS', 'HTTP 503 RETRY_LATER'..."""
    if status != 201 or body is None:
        code = body.get("code") if isinstance(body, dict) else None
        return f"HTTP {status} {code}"
    parts = ["replayed"] if replayed else []
    parts.append(body["status"])
    risk = body.get("risk")
    if risk is None:
        parts.append(body.get("declineReason") or "")
    else:
        parts.append(risk["decidedBy"])
        if risk["decidedBy"] == "FALLBACK" and risk["reasonCodes"]:
            parts.append(risk["reasonCodes"][0]["code"])
    return " ".join(p for p in parts if p)


class Stats:
    def __init__(self):
        self.lock = threading.Lock()
        self.kinds = Counter()
        self.outcomes = Counter()                 # outcome -> count
        self.by_kind = {k: Counter() for k in KINDS}
        self.fallback_reasons = Counter()         # TIMEOUT, CIRCUIT_OPEN... for fallback decisions
        self.unreachable = 0

    def record(self, kind: str, outcome: str, fallback_reason: str | None):
        with self.lock:
            self.kinds[kind] += 1
            self.outcomes[outcome] += 1
            self.by_kind[kind][outcome] += 1
            if fallback_reason:
                self.fallback_reasons[fallback_reason] += 1

    def snapshot(self):
        with self.lock:
            return (sum(self.kinds.values()), Counter(self.kinds), Counter(self.outcomes),
                    {k: Counter(v) for k, v in self.by_kind.items()}, Counter(self.fallback_reasons),
                    self.unreachable)


class Worker(threading.Thread):
    """Sends its share of the traffic from its own senders, so its record of their balances stays right."""

    def __init__(self, index: int, args, stats: Stats, receivers: list[int], stop: threading.Event,
                 recent: deque, recent_lock: threading.Lock, run_id: str):
        super().__init__(name=f"traffic-{index}", daemon=True)
        self.index = index
        self.args = args
        self.stats = stats
        self.receivers = receivers
        self.stop = stop
        self.recent = recent
        self.recent_lock = recent_lock
        self.run_id = run_id
        self.rng = random.Random(args.seed * 1000 + index)
        self.api = Api(args.base_url)
        self.everyday: dict[int, int] = {}   # sender -> balance as this worker has tracked it
        self.large: dict[int, int] = {}
        self.fresh = 0

    def setup(self):
        for i in range(self.args.senders):
            account = self.api.create_account(f"traffic-{self.run_id}-w{self.index}-everyday-{i}")
            self.api.fund(account, EVERYDAY_FUNDING)
            self.everyday[account] = EVERYDAY_FUNDING
        for i in range(2):
            account = self.api.create_account(f"traffic-{self.run_id}-w{self.index}-large-{i}")
            self.api.fund(account, LARGE_FUNDING)
            self.large[account] = LARGE_FUNDING

    def fresh_account(self, label: str, funded: int) -> int:
        self.fresh += 1
        account = self.api.create_account(f"traffic-{self.run_id}-w{self.index}-{label}-{self.fresh}")
        if funded:
            self.api.fund(account, funded)
        return account

    def pay(self, kind: str, sender: int, receiver: int, amount: int, key: str | None = None,
            body: dict | None = None) -> dict | None:
        replay = key is not None
        key = key or str(uuid.uuid4())
        body = body or {"fromAccountId": sender, "toAccountId": receiver, "amountPaise": amount}
        status, headers, response = self.api.request("POST", "/payments", body, key)
        replayed = headers.get("idempotent-replayed") == "true"
        if replay and not replayed and status == 201:
            print(f"warning: a replay was not marked Idempotent-Replayed: {response}", file=sys.stderr)
        reason = None
        if status == 201 and response and response.get("risk") and response["risk"]["decidedBy"] == "FALLBACK":
            reason = response["risk"]["fallbackReason"]
        self.stats.record(kind, outcome_of(status, response, replayed), reason)
        if status == 201 and not replay:
            with self.recent_lock:
                self.recent.append((key, body))
        return response if status == 201 else None

    def debit(self, pool: dict[int, int], sender: int, amount: int, response: dict | None):
        if response and response["status"] in ("POSTED", "REVIEW"):
            pool[sender] -= amount

    def one(self):
        kind = self.rng.choices(list(KINDS), weights=list(KINDS.values()))[0]
        rng = self.rng
        if kind == "everyday":
            sender = rng.choice(list(self.everyday))
            if self.everyday[sender] < 1_000_000:
                self.api.fund(sender, EVERYDAY_FUNDING)
                self.everyday[sender] += EVERYDAY_FUNDING
            amount = rng.randint(100, 5_000) * 100
            self.debit(self.everyday, sender, amount, self.pay(kind, sender, rng.choice(self.receivers), amount))
        elif kind == "large":
            sender = rng.choice(list(self.large))
            if self.large[sender] < 30_000_000:
                self.api.fund(sender, LARGE_FUNDING)
                self.large[sender] += LARGE_FUNDING
            amount = rng.randint(1_000, 2_500) * 10_000
            self.debit(self.large, sender, amount, self.pay(kind, sender, rng.choice(self.receivers), amount))
        elif kind == "empties":
            victim = self.fresh_account("victim", EMPTIES_BALANCE)
            mule = self.fresh_account("mule", 0)
            self.pay(kind, victim, mule, EMPTIES_BALANCE)
        elif kind == "most":
            victim = self.fresh_account("victim", MOST_BALANCE)
            mule = self.fresh_account("mule", 0)
            self.pay(kind, victim, mule, MOST_BALANCE - MOST_BALANCE // 1000)
        elif kind == "overdraft":
            sender = rng.choice(list(self.everyday))
            actual = self.api.balance(sender)   # analysts' declines return money, so ask
            self.everyday[sender] = actual
            self.pay(kind, sender, rng.choice(self.receivers), actual + rng.randint(1, 100_000))
        else:  # replay
            with self.recent_lock:
                earlier = rng.choice(self.recent) if self.recent else None
            if earlier is None:
                return
            self.pay(kind, 0, 0, 0, key=earlier[0], body=earlier[1])

    def run(self):
        interval = self.args.workers / self.args.rate
        next_at = time.monotonic()
        while not self.stop.is_set():
            try:
                self.one()
            except (OSError, http.client.HTTPException, RuntimeError) as e:
                with self.stats.lock:
                    self.stats.unreachable += 1
                print(f"[{self.name}] {type(e).__name__}: {e}; retrying in 1 s", file=sys.stderr)
                self.stop.wait(1)
                next_at = time.monotonic()
                continue
            next_at += interval
            delay = next_at - time.monotonic()
            if delay > 0:
                self.stop.wait(delay)
            else:
                next_at = time.monotonic()   # behind: do not burst to catch up


def print_progress(stats: Stats, started: float, last: list):
    total, kinds, outcomes, _, reasons, unreachable = stats.snapshot()
    now = time.monotonic()
    rate = (total - last[0]) / (now - last[1]) if now > last[1] else 0
    last[0], last[1] = total, now
    top = ", ".join(f"{k} {v}" for k, v in outcomes.most_common(6))
    fb = (" | fallback reasons: " + ", ".join(f"{k} {v}" for k, v in reasons.most_common())) if reasons else ""
    errors = f" | connection errors {unreachable}" if unreachable else ""
    print(f"[{now - started:6.0f} s] sent {total} ({rate:.1f}/s) | {top}{fb}{errors}", flush=True)


def summary_of(stats: Stats, started: float) -> dict:
    total, kinds, outcomes, by_kind, reasons, unreachable = stats.snapshot()
    elapsed = time.monotonic() - started
    return {
        "requests": total, "seconds": round(elapsed, 1),
        "kinds": {k: {"sent": kinds[k], "targetPercent": t, "outcomes": dict(by_kind[k].most_common())}
                  for k, t in KINDS.items()},
        "outcomes": dict(outcomes.most_common()), "fallbackReasons": dict(reasons.most_common()),
        "non201": sum(v for k, v in outcomes.items() if k.startswith("HTTP ")), "connectionErrors": unreachable,
    }


def write_summary(path: str | None, summary: dict) -> None:
    """Rewritten after every progress line too, so a killed generator still leaves its mix behind."""
    if not path:
        return
    temp = path + ".tmp"
    with open(temp, "w", encoding="utf-8") as f:
        json.dump(summary, f, indent=2)
        f.write("\n")
    os.replace(temp, path)


def final_report(stats: Stats, started: float) -> dict:
    total, kinds, outcomes, by_kind, reasons, unreachable = stats.snapshot()
    elapsed = time.monotonic() - started
    print()
    print(f"Traffic mix actually produced: {total} payment requests in {elapsed:.0f} s"
          f" ({total / elapsed if elapsed else 0:.1f}/s)")
    print(f"{'kind':<10} {'sent':>6} {'share':>7} {'target':>7}  outcomes")
    for kind, target in KINDS.items():
        n = kinds[kind]
        share = 100 * n / total if total else 0
        outs = ", ".join(f"{k} {v}" for k, v in by_kind[kind].most_common())
        print(f"{kind:<10} {n:>6} {share:>6.1f}% {target:>6}%  {outs}")
    print("outcomes:")
    for k, v in outcomes.most_common():
        print(f"  {k:<40} {v:>6}")
    if reasons:
        print("fallback reasons: " + ", ".join(f"{k} {v}" for k, v in reasons.most_common()))
    non_201 = sum(v for k, v in outcomes.items() if k.startswith("HTTP "))
    print(f"non-201 responses: {non_201}; connection errors: {unreachable}")
    return summary_of(stats, started)


def main(argv=None) -> int:
    parser = argparse.ArgumentParser(description=__doc__.split("\n\n")[0])
    parser.add_argument("--base-url", default="http://127.0.0.1:8081", help="the app (default %(default)s)")
    parser.add_argument("--rate", type=float, default=20, help="payments per second, all workers (default %(default)s)")
    parser.add_argument("--workers", type=int, default=4, help="sending threads (default %(default)s)")
    parser.add_argument("--senders", type=int, default=10, help="everyday senders per worker (default %(default)s)")
    parser.add_argument("--receivers", type=int, default=30, help="established receivers (default %(default)s)")
    parser.add_argument("--duration", type=float, default=0, help="seconds to run; 0 = until Ctrl+C")
    parser.add_argument("--seed", type=int, default=1, help="random seed (default %(default)s)")
    parser.add_argument("--summary-every", type=float, default=5, help="seconds between progress lines")
    parser.add_argument("--summary-json", help="also write the mix, as JSON, to this file (updated as it runs)")
    args = parser.parse_args(argv)

    run_id = uuid.uuid4().hex[:8]
    api = Api(args.base_url)
    print(f"traffic {run_id}: setting up accounts on {args.base_url} ...", flush=True)
    receivers = []
    for i in range(args.receivers):
        account = api.create_account(f"traffic-{run_id}-receiver-{i}")
        api.fund(account, RECEIVER_FUNDING)
        receivers.append(account)

    stats = Stats()
    stop = threading.Event()
    recent: deque = deque(maxlen=500)
    recent_lock = threading.Lock()
    workers = [Worker(i, args, stats, receivers, stop, recent, recent_lock, run_id) for i in range(args.workers)]
    for w in workers:
        w.setup()
    print(f"traffic {run_id}: {args.workers} workers, {args.rate:g} payments/s"
          f"{f' for {args.duration:g} s' if args.duration else ', Ctrl+C to stop'}", flush=True)

    started = time.monotonic()
    last = [0, started]
    for w in workers:
        w.start()
    try:
        while True:
            remaining = args.duration - (time.monotonic() - started) if args.duration else args.summary_every
            if args.duration and remaining <= 0:
                break
            time.sleep(min(args.summary_every, remaining))
            print_progress(stats, started, last)
            write_summary(args.summary_json, summary_of(stats, started))
    except KeyboardInterrupt:
        pass
    stop.set()
    for w in workers:
        w.join(timeout=35)
    write_summary(args.summary_json, final_report(stats, started))
    return 0


if __name__ == "__main__":
    sys.exit(main())
