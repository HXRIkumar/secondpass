#!/usr/bin/env python3
"""Prints the table of arms that the README shows, from the published results files.

    python3 exam/tools/table.py results/exam/final-*.json

One row per file. "Solved" is after one round of answers. The range is the 95% interval the
scorer computed for that share.
"""
import json
import sys


def pct(x):
    return "%.1f%%" % (100 * x)


def share(o, key):
    # the stored rate is already rounded, so work from the counts
    return pct(o[key]["k"] / o["n"])


def span(ci):
    return "%.1f to %.1f" % (100 * ci[0], 100 * ci[1])


def row(path):
    d = json.load(open(path, encoding="utf-8"))
    o = d["overall"]
    return [d["system"], str(o["n"]), share(o, "solved_r1"), share(o, "solved_r2"),
            span(o["solved_r2"]["ci95"]), "%s (%d)" % (share(o, "passed_untrue"), o["passed_untrue"]["k"]),
            span(o["passed_untrue"]["ci95"]), share(o, "damaged"), share(o, "failed_visible"),
            "%.2f" % o["questions"]["mean"], "%.2f" % o["model_calls"]["mean"], "{:,.0f}".format(o["input_tokens"]["mean"]),
            "$%.4f" % o["cost_usd"]["mean"],
            "%.1f" % o["seconds"]["mean"]]


HEAD = ["Run", "Cases", "Solved before answers", "Solved", "95% range", "Passed but untrue", "95% range",
        "Damaged", "Still rejected or waiting", "Questions per case", "Model calls per case", "Input tokens per case",
        "Cost per case", "Seconds per case"]

if __name__ == "__main__":
    rows = [row(p) for p in sys.argv[1:]]
    print("| " + " | ".join(HEAD) + " |")
    print("|" + "---|" * len(HEAD))
    for r in rows:
        print("| " + " | ".join(r) + " |")
