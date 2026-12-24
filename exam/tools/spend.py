#!/usr/bin/env python3
"""Sums the spend ledger into a small file that can be committed.

Every paid model call is written to var/spend/ledger.tsv before its answer is used: time,
purpose, model, input tokens, cached input tokens, output tokens, cost in US dollars.

    python3 exam/tools/spend.py [ledger.tsv] > results/spend.json
"""
import json
import os
import sys

ROOT = os.path.dirname(os.path.dirname(os.path.dirname(os.path.abspath(__file__))))


def main(path):
    purposes, days, total, n, first, last = {}, {}, 0.0, 0, None, None
    with open(path, encoding="utf-8") as f:
        for line in f:
            p = line.rstrip("\n").split("\t")
            if len(p) < 7:
                continue
            cost = float(p[6])
            a = purposes.setdefault(p[1], {"calls": 0, "input_tokens": 0, "cached_input_tokens": 0,
                                           "output_tokens": 0, "cost_usd": 0.0})
            a["calls"] += 1
            a["input_tokens"] += int(p[3])
            a["cached_input_tokens"] += int(p[4])
            a["output_tokens"] += int(p[5])
            a["cost_usd"] += cost
            days[p[0][:10]] = days.get(p[0][:10], 0.0) + cost
            total += cost
            n += 1
            first, last = first or p[0], p[0]
    for a in purposes.values():
        a["cost_usd"] = round(a["cost_usd"], 5)
    return {"what": "Every paid model call of the project so far, summed from the spend ledger. Answers that "
                    "were replayed from the local store cost nothing and are not in it.",
            "first_call": first, "last_call": last, "calls": n, "cost_usd": round(total, 5),
            "by_purpose": dict(sorted(purposes.items())),
            "by_day_utc": {d: round(c, 5) for d, c in sorted(days.items())}}


if __name__ == "__main__":
    ledger = sys.argv[1] if len(sys.argv) > 1 else os.path.join(
        os.environ.get("SECONDPASS_HOME", ROOT), "var", "spend", "ledger.tsv")
    print(json.dumps(main(ledger), indent=1))
