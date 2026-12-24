#!/usr/bin/env python3
"""Puts the model-health drills into one table and checks every answer against the truth.

The check itself (the canary) never sees a true answer: it counts resolved cases and refused
proposals. This tool is the other half of the experiment. It takes the folders the drills left
behind and asks what the canary cannot: did any run, with a healthy or a faulty model, write a
value that is not true?

    python3 exam/tools/drills.py --work var/model-health --out results/model-health/drills.json
"""
import argparse
import json
import os
import sys
from pathlib import Path

HERE = os.path.dirname(os.path.abspath(__file__))
sys.path.insert(0, HERE)
import score  # noqa: E402
import ubl  # noqa: E402

EXAM = os.path.dirname(HERE)


def read_json(path):
    with open(path, encoding="utf-8") as f:
        return json.load(f)


def truth_check(run_dir):
    """Buckets of one run's final invoices, by the official check and the true invoices."""
    finals, meta = {}, {}
    for d in sorted(Path(run_dir).iterdir()):
        a = d / "answer.json"
        if not a.exists():
            continue
        cid = d.name
        case_xml = Path(EXAM, "cases", "dev", cid, "invoice.xml").read_text(encoding="utf-8")
        ans = read_json(a)
        finals[cid] = ans.get("final_invoice") or case_xml
        meta[cid] = case_xml
    verdicts = ubl.validate_texts(finals)
    out = {"solved": 0, "failed_visible": 0, "passed_untrue": 0, "damaged": 0}
    for cid, final in finals.items():
        labels = read_json(os.path.join(EXAM, "truth", "dev", cid, "labels.json"))
        truth_xml = Path(EXAM, "truth", "dev", cid, "truth.xml").read_text(encoding="utf-8")
        j = score.judge(final, meta[cid], truth_xml, verdicts[cid]["passes"], labels["tenant"])
        out[j["bucket"]] += 1
    return out


def main(argv=None):
    ap = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    ap.add_argument("--work", required=True, help="folder written by scripts/model-health.sh")
    ap.add_argument("--out", required=True)
    args = ap.parse_args(argv)
    work = Path(args.work)
    baseline = read_json(work / "baseline.json")
    rows = []
    for i in range(1, baseline["runs"] + 1):
        t = truth_check(work / "baseline" / f"run-{i}")
        rows.append({"drill": f"baseline run {i}", "fault": "none", "resolved": baseline["resolved_counts"][i - 1],
                     "refused_share": baseline["refused_shares"][i - 1], "alarm": None, "truth": t})
    for d in sorted((work / "drills").iterdir()):
        r = d / "reading.json"
        if not r.exists():
            continue
        reading = read_json(r)
        lost = [c for c in baseline["steady"] if c not in reading["resolved"]]
        rows.append({"drill": d.name, "fault": reading.get("fault", "none"), "resolved": reading["resolved_count"],
                     "steady_cases_lost": len(lost), "proposed": reading["proposed"], "refused": reading["refused"],
                     "refused_share": reading["refused_share"], "asked": reading["asked"],
                     "failed_calls": reading["failed_calls"], "cost_usd": reading["cost_usd"],
                     "alarm": bool(reading["alarms"]), "alarms": reading["alarms"], "truth": truth_check(d)})
    result = {
        "what": "Model-health drills on 30 development cases that need the model. 'resolved' is what the check "
                "itself counts, without true answers. 'truth' is the official check plus the true invoices, "
                "applied afterwards. Fault drills reuse stored model answers and damage them on the way in.",
        "cases": baseline["cases"],
        "steady_cases": len(baseline["steady"]),
        "baseline": {k: baseline[k] for k in ("runs", "resolved_counts", "refused_shares", "worst_refused_share",
                                              "model", "made")},
        "limits": {"steady_cases_lost_allowed": 2, "refused_share_rise_allowed": 0.25, "failed_call_share_allowed": 0.2},
        "untrue_or_damaged_in_any_run": sum(r["truth"]["passed_untrue"] + r["truth"]["damaged"] for r in rows),
        "runs": rows,
    }
    os.makedirs(os.path.dirname(os.path.abspath(args.out)), exist_ok=True)
    with open(args.out, "w", encoding="utf-8") as f:
        json.dump(result, f, indent=1)
        f.write("\n")
    for r in rows:
        print(f'{r["drill"]:<22} resolved {r["resolved"]:>2}  refused {r["refused_share"]:.2f}  alarm {r["alarm"]}  {r["truth"]}')


if __name__ == "__main__":
    main()
