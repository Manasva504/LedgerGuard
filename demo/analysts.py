"""Simulated analysts for the LedgerGuard demo: they work the review desk the way people would.

Standard library only. Run it against a running app (the demo starts it for you):

    python demo/analysts.py                        # five analysts on http://127.0.0.1:8081, until Ctrl+C
    python demo/analysts.py --names Asha,Ravi --seed 7 --duration 300 --summary-json target/demo/analysts-summary.json

Each analyst is one thread. It goes on duty (an analyst the app does not know yet is added, with the app's default
cap), then loops:

  - it reads its own cases (GET /admin/analysts/{id}/cases) and takes the one whose lease ends first;
  - it thinks about it for a while: lognormal, median --think seconds, so most decisions are quick and a few slow;
  - if that would run past the lease, or now and then anyway (--extend-share), it extends the lease first
    (POST /admin/reviews/{id}/extend; at most twice per assignment, so a refusal is expected sometimes);
  - it approves about --approve-share of its cases and declines the rest;
  - now and then (--forget-share) it forgets a case: it leaves it alone until the lease runs out, and the desk hands
    the case to someone else (TIMEOUT);
  - every --break-every seconds on average it takes a break of 20 to 60 s: off duty, so its cases move to the others
    (OFF_DUTY) or to the shared queue, then on duty again. At most one analyst is on a break at a time.

A supervisor (--supervisor, Meera) looks at the desk (GET /admin/analysts and /admin/reviews) every
--supervise-every seconds on average, and moves at most one case each time (POST /admin/reviews/{id}/reassign,
MANUAL), to the analyst on duty with the fewest open cases and room for one more:

  - a case whose lease ends within 15 s and was never extended: most likely forgotten, so she moves it before it
    times out;
  - otherwise, when one analyst has at least two open cases more than another, the busier one's case whose lease
    ends last, and not one they extended, so not the one they are working on.

The defaults keep the desk ahead of the demo's traffic. In three 5-minute trials at 20 payments a second, about 0.35
payments a second went to review, and five analysts kept the shared queue at 0 or 1 case, with at most 2 open cases
each; every timeout and off-duty move went straight to another analyst.

403 NOT_ASSIGNEE and the 409s that mean the case or the analyst changed meanwhile (LEASE_EXPIRED,
PAYMENT_NOT_IN_REVIEW, ANALYST_AT_CAP, ...) are expected: they are counted as refusals, not errors. Every
--summary-every seconds it prints what happened; at the end (Ctrl+C or --duration) the analysts go off duty (unless
--stay-on-duty) and it prints a summary per analyst.
"""

from __future__ import annotations

import argparse
import math
import random
import sys
import threading
import time
from collections import Counter
from datetime import datetime

sys.dont_write_bytecode = True  # importing traffic.py below must not leave demo/__pycache__ behind
from traffic import Api, write_summary  # noqa: E402

EXPECTED_REFUSALS = {"NOT_ASSIGNEE", "LEASE_EXPIRED", "PAYMENT_NOT_IN_REVIEW", "EXTENSION_LIMIT_REACHED",
                     "ANALYST_AT_CAP", "ANALYST_OFF_DUTY", "ALREADY_ASSIGNED", "RETRY_LATER"}
MAX_EXTENSIONS = 2
BREAK_SECONDS = (20, 60)
RESCUE_WITHIN = 15  # seconds of lease left at which the supervisor moves a case nobody has extended


def instant(text: str) -> float:
    """An ISO-8601 instant from the API ("2026-12-09T12:00:00.123456Z") as epoch seconds."""
    return datetime.fromisoformat(text).timestamp()


def failure(what: str, status: int, body) -> str:
    """A counter name for a refused call: "refused: ..." when expected (the case moved meanwhile), else "error: ..."."""
    code = body.get("code") if isinstance(body, dict) else None
    kind = "refused" if code in EXPECTED_REFUSALS else "error"
    return f"{kind}: {what} {status} {code or ''}".rstrip()


class Desk:
    """What all the analysts share: counters, and the one-break-at-a-time rule."""

    def __init__(self):
        self.lock = threading.Lock()
        self.counts: dict[str, Counter] = {}
        self.on_break: str | None = None

    def count(self, analyst: str, what: str, n: int = 1):
        with self.lock:
            self.counts.setdefault(analyst, Counter())[what] += n

    def try_break(self, analyst: str) -> bool:
        with self.lock:
            if self.on_break is not None:
                return False
            self.on_break = analyst
            return True

    def end_break(self, analyst: str):
        with self.lock:
            if self.on_break == analyst:
                self.on_break = None

    def snapshot(self):
        with self.lock:
            return {a: Counter(c) for a, c in self.counts.items()}, self.on_break


class Analyst(threading.Thread):
    def __init__(self, index: int, name: str, analyst_id: int, args, desk: Desk, stop: threading.Event):
        super().__init__(name=f"analyst-{name}", daemon=True)
        self.name_ = name
        self.analyst_id = analyst_id
        self.args = args
        self.desk = desk
        self.stop = stop
        self.api = Api(args.base_url)
        self.random = random.Random(args.seed * 1000 + index)
        self.forgotten: set[int] = set()
        self.next_break = time.monotonic() + self.break_gap()

    def break_gap(self) -> float:
        return self.random.expovariate(1 / self.args.break_every) if self.args.break_every > 0 else math.inf

    def count(self, what: str, n: int = 1):
        self.desk.count(self.name_, what, n)

    def post(self, path: str, body: dict):
        status, _, parsed = self.api.request("POST", path, body)
        return status, parsed

    def run(self):
        while not self.stop.is_set():
            try:
                if time.monotonic() >= self.next_break:
                    self.take_break()
                    continue
                if not self.work_one():
                    self.stop.wait(self.args.poll)
            except OSError:
                self.count("connection errors")
                self.stop.wait(2)

    def work_one(self) -> bool:
        """Decides (or forgets) one case; False when there was nothing to do."""
        status, _, body = self.api.request("GET", f"/admin/analysts/{self.analyst_id}/cases")
        if status != 200:
            self.count(failure("cases", status, body))
            return False
        cases = body["cases"]
        open_ids = {c["id"] for c in cases}
        self.forgotten &= open_ids  # a forgotten case that left the desk is forgotten for good
        cases = [c for c in cases if c["id"] not in self.forgotten]
        if not cases:
            return False
        case = min(cases, key=lambda c: instant(c["assignment"]["leaseExpiresAt"]))
        payment = case["id"]
        if self.random.random() < self.args.forget_share:
            self.forgotten.add(payment)
            self.count("forgot")
            return True

        think = self.random.lognormvariate(math.log(self.args.think), 0.6)
        lease_left = instant(case["assignment"]["leaseExpiresAt"]) - instant(body["asOf"])
        wants_more = think > lease_left - 2 or self.random.random() < self.args.extend_share
        if wants_more and case["assignment"]["extensions"] < MAX_EXTENSIONS:
            s, b = self.post(f"/admin/reviews/{payment}/extend", {"analyst": self.name_})
            self.count("extended" if s == 200 else failure("extend", s, b))
        if self.stop.wait(think):
            return True
        action = "approve" if self.random.random() < self.args.approve_share else "decline"
        s, b = self.post(f"/admin/reviews/{payment}/{action}", {"analyst": self.name_})
        if s == 200:
            self.count("approved" if action == "approve" else "declined")
        else:
            self.count(failure(action, s, b))
        return True

    def take_break(self):
        if not self.desk.try_break(self.name_):
            self.next_break = time.monotonic() + 10  # someone else is on a break: try again soon
            return
        try:
            s, b = self.post(f"/admin/analysts/{self.analyst_id}/duty", {"onDuty": False})
            if s != 200:
                self.count(failure("duty", s, b))
                return
            self.count("breaks")
            moves = b["moves"]
            self.count("cases handed to others on break", sum(1 for m in moves if m["to"]))
            self.count("cases queued on break", sum(1 for m in moves if not m["to"]))
            self.forgotten.clear()
            self.stop.wait(self.random.uniform(*BREAK_SECONDS))
            if self.stop.is_set() and not self.args.stay_on_duty:
                return  # leaving anyway: stay off duty
            s, b = self.post(f"/admin/analysts/{self.analyst_id}/duty", {"onDuty": True})
            if s == 200:
                self.count("cases picked up back from break", len(b["moves"]))
            else:
                self.count(failure("duty", s, b))
        finally:
            self.desk.end_break(self.name_)
            self.next_break = time.monotonic() + self.break_gap()


class Supervisor(threading.Thread):
    """Rescues cases about to time out, and evens out the desk when two analysts are two or more cases apart."""

    def __init__(self, name: str, ids: dict[str, int], args, desk: Desk, stop: threading.Event):
        super().__init__(name="supervisor", daemon=True)
        self.name_ = name
        self.label = f"{name} (supervisor)"
        self.ids = set(ids.values())
        self.args = args
        self.desk = desk
        self.stop = stop
        self.api = Api(args.base_url)
        self.random = random.Random(args.seed * 1000 + 999)

    def count(self, what: str, n: int = 1):
        self.desk.count(self.label, what, n)

    def run(self):
        while not self.stop.wait(self.random.expovariate(1 / self.args.supervise_every)):
            try:
                self.look()
            except OSError:
                self.count("connection errors")

    def look(self):
        status, _, analysts = self.api.request("GET", "/admin/analysts")
        if status != 200:
            self.count(failure("analysts", status, analysts))
            return
        status, _, reviews = self.api.request("GET", "/admin/reviews")
        if status != 200:
            self.count(failure("reviews", status, reviews))
            return
        self.count("looks")
        on = {a["id"]: a for a in analysts["analysts"] if a["onDuty"] and a["id"] in self.ids}
        if len(on) < 2:
            return
        now = instant(reviews["asOf"])
        lease = lambda r: instant(r["assignment"]["leaseExpiresAt"])
        held = [r for r in reviews["reviews"] if r["assignment"] and r["assignment"]["analystId"] in on]
        # 1. A case near its lease's end that was never extended: most likely forgotten. Move it before it times out.
        for r in sorted(held, key=lease):
            if r["assignment"]["extensions"] == 0 and lease(r) - now <= RESCUE_WITHIN:
                target = self.least_busy(on, r["assignment"]["analystId"])
                if target is not None:
                    self.move(r, target, "rescued a case about to time out")
                    return
        # 2. Two analysts two or more cases apart: the busier one's case whose lease ends last, and not one they
        #    extended, so not the one they are working on.
        busiest = max(on.values(), key=lambda a: (a["openCases"], -a["id"]))
        target = self.least_busy(on, busiest["id"])
        if target is None or busiest["openCases"] - target["openCases"] < 2:
            return
        candidates = [r for r in held if r["assignment"]["analystId"] == busiest["id"]
                      and r["assignment"]["extensions"] == 0]
        if len(candidates) >= 2:
            self.move(max(candidates, key=lease), target, "evened out the desk")

    @staticmethod
    def least_busy(on: dict, holder: int):
        """The analyst on duty, other than the holder, with the fewest open cases and room for one more."""
        room = [a for a in on.values() if a["id"] != holder and a["openCases"] < a["maxOpenCases"]]
        return min(room, key=lambda a: (a["openCases"], a["id"])) if room else None

    def move(self, case: dict, to: dict, why: str):
        s, _, b = self.api.request("POST", f"/admin/reviews/{case['id']}/reassign",
                                   {"to": to["name"], "supervisor": self.name_})
        if s == 200:
            self.count("reassigned")
            self.count(why)
        else:
            self.count(failure("reassign", s, b))


def find_or_add(api: Api, names: list[str]) -> dict[str, int]:
    status, _, body = api.request("GET", "/admin/analysts")
    if status != 200:
        raise RuntimeError(f"GET /admin/analysts: {status} {body}")
    known = {a["name"].lower(): a for a in body["analysts"]}
    ids = {}
    for name in names:
        found = known.get(name.lower())
        if found is None:
            status, _, added = api.request("POST", "/admin/analysts", {"name": name, "onDuty": True})
            if status != 201:
                raise RuntimeError(f"POST /admin/analysts {name}: {status} {added}")
            found = added["analyst"]
            print(f"  added analyst {found['name']} (id {found['id']}, cap {found['maxOpenCases']})", flush=True)
        else:
            status, _, changed = api.request("POST", f"/admin/analysts/{found['id']}/duty", {"onDuty": True})
            if status != 200:
                raise RuntimeError(f"POST /admin/analysts/{found['id']}/duty: {status} {changed}")
            print(f"  {found['name']} (id {found['id']}, cap {found['maxOpenCases']}) is on duty;"
                  f" picked up {len(changed['moves'])} queued cases", flush=True)
        ids[found["name"]] = found["id"]
    return ids


def totals(counts: dict[str, Counter]) -> Counter:
    total = Counter()
    for c in counts.values():
        total.update(c)
    return total


def line(c: Counter) -> str:
    decided = c["approved"] + c["declined"]
    refused = sum(v for k, v in c.items() if k.startswith("refused: "))
    errors = sum(v for k, v in c.items() if k.startswith("error: "))
    return (f"decided {decided} (approved {c['approved']}, declined {c['declined']}) | extended {c['extended']}"
            f" | forgot {c['forgot']} | breaks {c['breaks']} | reassigned {c['reassigned']}"
            f" | refused {refused} | errors {errors}"
            f" | connection errors {c['connection errors']}")


def summary_of(counts: dict[str, Counter], started: float, args) -> dict:
    return {
        "seconds": round(time.monotonic() - started, 1),
        "settings": {"names": args.names, "think": args.think, "approveShare": args.approve_share,
                     "extendShare": args.extend_share, "forgetShare": args.forget_share,
                     "breakEvery": args.break_every, "supervisor": args.supervisor,
                     "superviseEvery": args.supervise_every, "seed": args.seed},
        "total": dict(sorted(totals(counts).items())),
        "analysts": {a: dict(sorted(c.items())) for a, c in counts.items()},
    }


def main(argv=None) -> int:
    parser = argparse.ArgumentParser(description=__doc__.split("\n\n")[0])
    parser.add_argument("--base-url", default="http://127.0.0.1:8081", help="the app (default %(default)s)")
    parser.add_argument("--names", default="Asha,Ravi,Neha,Arjun,Priya",
                        help="the analysts, comma-separated (default %(default)s)")
    parser.add_argument("--think", type=float, default=6, help="median seconds per case (default %(default)s)")
    parser.add_argument("--approve-share", type=float, default=0.7, help="share approved (default %(default)s)")
    parser.add_argument("--extend-share", type=float, default=0.08,
                        help="share of cases extended even with time left (default %(default)s)")
    parser.add_argument("--forget-share", type=float, default=0.05,
                        help="share of cases left until the lease expires (default %(default)s)")
    parser.add_argument("--break-every", type=float, default=240,
                        help="mean seconds between one analyst's breaks; 0 = no breaks (default %(default)s)")
    parser.add_argument("--supervisor", default="Meera", help="the supervisor's name (default %(default)s)")
    parser.add_argument("--supervise-every", type=float, default=15,
                        help="mean seconds between the supervisor's looks at the desk; 0 = no supervisor"
                             " (default %(default)s)")
    parser.add_argument("--poll", type=float, default=1, help="seconds between looks at an empty desk")
    parser.add_argument("--duration", type=float, default=0, help="seconds to run; 0 = until Ctrl+C")
    parser.add_argument("--seed", type=int, default=1, help="random seed (default %(default)s)")
    parser.add_argument("--stay-on-duty", action="store_true", help="leave the analysts on duty at the end")
    parser.add_argument("--summary-every", type=float, default=10, help="seconds between progress lines")
    parser.add_argument("--summary-json", help="also write the counts, as JSON, to this file (updated as it runs)")
    args = parser.parse_args(argv)
    names = [n.strip() for n in args.names.split(",") if n.strip()]
    if not names:
        parser.error("--names needs at least one name")

    api = Api(args.base_url)
    print(f"analysts: {', '.join(names)} on {args.base_url}", flush=True)
    ids = find_or_add(api, names)
    desk = Desk()
    stop = threading.Event()
    analysts = [Analyst(i, name, analyst_id, args, desk, stop) for i, (name, analyst_id) in enumerate(ids.items())]
    workers = list(analysts)
    if args.supervise_every > 0:
        workers.append(Supervisor(args.supervisor, ids, args, desk, stop))
    started = time.monotonic()
    for w in workers:
        w.start()
    print(f"analysts: working, median {args.think:g} s per case"
          f"{f' for {args.duration:g} s' if args.duration else ', Ctrl+C to stop'}", flush=True)
    try:
        while True:
            remaining = args.duration - (time.monotonic() - started) if args.duration else args.summary_every
            if args.duration and remaining <= 0:
                break
            time.sleep(min(args.summary_every, remaining))
            counts, on_break = desk.snapshot()
            away = f" | on a break: {on_break}" if on_break else ""
            print(f"[{time.monotonic() - started:6.0f} s] {line(totals(counts))}{away}", flush=True)
            write_summary(args.summary_json, summary_of(counts, started, args))
    except KeyboardInterrupt:
        pass
    stop.set()
    for w in workers:
        w.join(timeout=10)
    if not args.stay_on_duty:
        for name, analyst_id in ids.items():
            status, _, body = api.request("POST", f"/admin/analysts/{analyst_id}/duty", {"onDuty": False})
            moved = len(body["moves"]) if status == 200 else f"failed: {status} {body}"
            print(f"  {name} is off duty; cases moved: {moved}", flush=True)
    counts, _ = desk.snapshot()
    print()
    print(f"Analysts, after {time.monotonic() - started:.0f} s:")
    for name in ids:
        c = counts.get(name, Counter())
        print(f"  {name:<10} {line(c)}")
        details = ", ".join(f"{k} {v}" for k, v in sorted(c.items())
                            if k not in {"approved", "declined", "extended", "forgot", "breaks"})
        if details:
            print(f"  {'':<10} {details}")
    if args.supervise_every > 0:
        c = counts.get(f"{args.supervisor} (supervisor)", Counter())
        refused = sum(v for k, v in c.items() if k.startswith("refused: "))
        errors = sum(v for k, v in c.items() if k.startswith("error: "))
        print(f"  {args.supervisor:<10} supervisor: looked {c['looks']} times, reassigned {c['reassigned']}"
              f" (rescued {c['rescued a case about to time out']}, evened out {c['evened out the desk']}),"
              f" refused {refused}, errors {errors}, connection errors {c['connection errors']}")
    print(f"  {'all':<10} {line(totals(counts))}")
    write_summary(args.summary_json, summary_of(counts, started, args))
    return 0


if __name__ == "__main__":
    sys.exit(main())
