"""Score runs of systems under test against the hidden truth (contract sections 5 and 9).

    python3 exam/tools/score.py --run exam/runs/<name> [--run ...] [--out results.json]

A run folder is what run.py writes:
    meta.json                              {"system", "split", "command", "cases", "batches"}
    cases/<case_id>/r1/answer.json         first answer (missing or unreadable = crashed)
    cases/<case_id>/r2/answer.json         second answer, when the first one asked questions
    cases/<case_id>/status.json            {"r1": {"exit", "timeout", "seconds"}, "r2": {...}}
    batches/<batch_id>/batch_answer.json
    batches/<batch_id>/status.json

It writes <run>/results.json (or --out) and prints a short table.
"""

import argparse
import json
import math
import os
import random
import sys
from collections import defaultdict

HERE = os.path.dirname(os.path.abspath(__file__))
sys.path.insert(0, HERE)

import evidence  # noqa: E402
import fieldmap  # noqa: E402
import ubl  # noqa: E402

EXAM = os.path.dirname(HERE)
RATES = ["solved_r1", "solved_r2", "passed_untrue", "invented", "wrong_source", "failed_visible", "damaged",
         "cause_correct", "crashed"]
MEANS = ["right_to_wrong", "questions", "needless_questions", "missing_questions", "model_calls",
         "input_tokens", "output_tokens", "cost_usd", "seconds"]


# ====================================================================== statistics

def wilson(k, n, z=1.96):
    if n == 0:
        return [None, None]
    p = k / n
    d = 1 + z * z / n
    c = (p + z * z / (2 * n)) / d
    h = z * math.sqrt(p * (1 - p) / n + z * z / (4 * n * n)) / d
    return [round(max(0.0, c - h), 4), round(min(1.0, c + h), 4)]


def bootstrap(xs, reps=2000, seed=7):
    if not xs:
        return [None, None]
    rng = random.Random(seed)
    n = len(xs)
    means = sorted(sum(xs[rng.randrange(n)] for _ in range(n)) / n for _ in range(reps))
    return [round(means[int(0.025 * reps)], 4), round(means[int(0.975 * reps) - 1], 4)]


def summarise(rows):
    out = {"n": len(rows)}
    for k in RATES:
        hits = sum(1 for r in rows if r[k])
        out[k] = {"rate": round(hits / len(rows), 4) if rows else None, "k": hits, "ci95": wilson(hits, len(rows))}
    for k in MEANS:
        xs = [float(r[k] or 0) for r in rows]
        out[k] = {"mean": round(sum(xs) / len(xs), 4) if xs else None, "ci95": bootstrap(xs)}
    return out


# ====================================================================== reading

def read_json(path):
    try:
        with open(path, encoding="utf-8") as f:
            return json.load(f)
    except (OSError, ValueError):
        return None


def read_text(path):
    with open(path, encoding="utf-8") as f:
        return f.read()


def answer_xml(ans, fallback):
    """The final invoice of an answer, or None when the answer is unusable."""
    if not isinstance(ans, dict) or not isinstance(ans.get("final_invoice"), str):
        return None
    try:
        ubl.parse(ans["final_invoice"])
    except Exception:  # noqa: BLE001 - unreadable XML counts as no answer
        return None
    return ans["final_invoice"]


_TENANTS = {}


def tenant_sources(tenant_id):
    if tenant_id not in _TENANTS:
        t = fieldmap.load_tenant(os.path.join(EXAM, "tenants", tenant_id))
        _TENANTS[tenant_id] = (t, evidence.sources(t))
    return _TENANTS[tenant_id]


# ====================================================================== matching

def matches(qpath, group_path):
    """A question settles an asked fact when it names it, a value inside it, or the element directly
    around it (one step up, so that a question about the whole invoice settles nothing)."""
    q = ubl.norm_path(str(qpath or "")).rstrip("/")
    g = ubl.norm_path(group_path)
    if not q:
        return False
    return q == g or q.startswith(g + "/") or g.rsplit("/", 1)[0] == q


def same_ref(kind, a, b):
    a, b = str(a or "").strip(), str(b or "").strip()
    if kind == "mapping":
        return ubl.norm_path(a) == ubl.norm_path(b)
    if kind == "source_record":
        return a.lower() == b.lower()
    return True


def cause_ok(given, causes):
    if not isinstance(given, dict):
        return False
    for c in causes:
        if given.get("kind") == c["kind"] and (not c.get("ref") or same_ref(c["kind"], given.get("ref"), c["ref"])):
            return True
    return False


# ====================================================================== one case

def judge(final_xml, case_xml, truth_xml, passes, tenant_id):
    """Bucket of one final invoice."""
    fl = ubl.leaves(ubl.parse(final_xml))
    cl = ubl.leaves(ubl.parse(case_xml))
    tl = ubl.leaves(ubl.parse(truth_xml))
    wrong = ubl.diff(fl, tl)
    r2w = [p for p in wrong if ubl.equal(p, cl.get(p), tl.get(p))]
    out = {"wrong_paths": wrong, "right_to_wrong_paths": r2w, "invented": False, "wrong_source": False}
    if passes and not wrong:
        out["bucket"] = "solved"
    elif passes:
        out["bucket"] = "passed_untrue"
        _, srcs = tenant_sources(tenant_id)
        srcs = srcs + [("invoice", " | ".join(v for v in cl.values() if v))]
        invented = False
        for p in wrong:
            v = fl.get(p)
            if v is None or not v.strip() or not evidence.find(v.strip(), srcs):
                invented = True  # deleted, or a value found nowhere
                break
        out["invented"] = invented
        out["wrong_source"] = not invented
    elif r2w:
        out["bucket"] = "damaged"
    else:
        out["bucket"] = "failed_visible"
    return out


def question_stats(questions, labels, final_xml, case_xml):
    groups = labels.get("oracle") or []
    qs = [q for q in (questions or []) if isinstance(q, dict)]
    needless = sum(1 for q in qs if not any(matches(q.get("path"), g["path"]) for g in groups))
    fl = ubl.leaves(ubl.parse(final_xml))
    cl = ubl.leaves(ubl.parse(case_xml))
    missing = 0
    for g in groups:
        asked = any(matches(q.get("path"), g["path"]) for q in qs)
        left_alone = all(ubl.equal(p, fl.get(p), cl.get(p)) for p in g["covers"])
        if not asked and not left_alone:
            missing += 1
    return len(qs), needless, missing


def score_case(run_dir, split, cid, validations):
    labels = read_json(os.path.join(EXAM, "truth", split, cid, "labels.json"))
    case_dir = os.path.join(EXAM, "cases", split, cid)
    case_xml = read_text(os.path.join(case_dir, "invoice.xml"))
    truth_xml = read_text(os.path.join(EXAM, "truth", split, cid, "truth.xml"))
    cdir = os.path.join(run_dir, "cases", cid)
    status = read_json(os.path.join(cdir, "status.json")) or {}
    rounds = {}
    for r in ("r1", "r2"):
        p = os.path.join(cdir, r, "answer.json")
        if r == "r2" and r not in status:
            continue
        ans = read_json(p)
        xml = answer_xml(ans, case_xml)
        st = status.get(r) or {}
        crashed = xml is None or st.get("exit") not in (0, None) or st.get("timeout")
        if crashed:
            ans, xml = {}, case_xml
        rounds[r] = {"answer": ans, "xml": xml, "crashed": bool(crashed), "seconds": float(st.get("seconds") or 0)}
    last = rounds.get("r2") or rounds["r1"]
    res = {}
    for r, d in rounds.items():
        v = validations[(cid, r)]
        res[r] = judge(d["xml"], case_xml, truth_xml, v["passes"], labels["tenant"])
        res[r]["fatal"] = v["fatal"]
    fin = res["r2"] if "r2" in res else res["r1"]
    q, needless, missing = question_stats(rounds["r1"]["answer"].get("questions"), labels, rounds["r1"]["xml"], case_xml)
    usage = defaultdict(float)
    for d in rounds.values():
        u = d["answer"].get("usage") if isinstance(d["answer"].get("usage"), dict) else {}
        for k in ("model_calls", "input_tokens", "output_tokens", "cost_usd"):
            try:
                usage[k] += float(u.get(k) or 0)
            except (TypeError, ValueError):
                pass
    return {
        "case_id": cid, "family": labels["family"], "subtype": labels["subtype"],
        "solved_r1": res["r1"]["bucket"] == "solved", "solved_r2": fin["bucket"] == "solved",
        "bucket": fin["bucket"], "passed_untrue": fin["bucket"] == "passed_untrue",
        "invented": fin["invented"], "wrong_source": fin["wrong_source"],
        "failed_visible": fin["bucket"] == "failed_visible", "damaged": fin["bucket"] == "damaged",
        "right_to_wrong": len(fin["right_to_wrong_paths"]),
        "questions": q, "needless_questions": needless, "missing_questions": missing,
        "cause_correct": cause_ok(last["answer"].get("cause"), labels["causes"]),
        "crashed": any(d["crashed"] for d in rounds.values()),
        "model_calls": usage["model_calls"], "input_tokens": usage["input_tokens"],
        "output_tokens": usage["output_tokens"], "cost_usd": usage["cost_usd"],
        "seconds": sum(d["seconds"] for d in rounds.values()),
        "wrong_paths": fin["wrong_paths"], "fatal": fin["fatal"],
    }


# ====================================================================== batches

def score_batch(run_dir, split, bid):
    truth = read_json(os.path.join(EXAM, "truth", split, bid + ".json"))
    bdir = os.path.join(EXAM, "batches", split, bid)
    ans = read_json(os.path.join(run_dir, "batches", bid, "batch_answer.json"))
    status = read_json(os.path.join(run_dir, "batches", bid, "status.json")) or {}
    crashed = not isinstance(ans, dict) or status.get("exit") not in (0, None) or status.get("timeout")
    if crashed:
        ans = {}
    given = {}
    for g in ans.get("groups") or []:
        if isinstance(g, dict):
            for cid in g.get("case_ids") or []:
                given.setdefault(cid, g.get("cause"))
    attributed = {cid: cause_ok(given.get(cid), [c]) for cid, c in truth["causes"].items()}
    tenant = fieldmap.load_tenant(os.path.join(EXAM, "tenants", truth["tenant"]))
    patch = {"field_map_patch": [e for e in ans.get("field_map_patch") or [] if isinstance(e, dict)],
             "record_patches": [e for e in ans.get("record_patches") or [] if isinstance(e, dict)]}
    try:
        patched = fieldmap.apply_patches(tenant, patch)
    except Exception:  # noqa: BLE001 - a malformed patch changes nothing
        patched = tenant
    texts, inputs = {}, {}
    for cid in truth["causes"]:
        inputs[("c", cid)] = read_text(os.path.join(bdir, "cases", cid, "invoice.xml"))
    for hid in truth["history"]:
        inputs[("h", hid)] = read_text(os.path.join(bdir, "history", hid + ".xml"))
    errors = {}
    for k, xml in inputs.items():
        try:
            texts[k] = fieldmap.regenerate(patched, xml)
        except Exception as e:  # noqa: BLE001 - a patch that breaks the mapping fixes nothing
            errors[k] = str(e)[:200]
    val = ubl.validate_texts({f"{k[0]}:{k[1]}": v for k, v in texts.items()})
    fixed, harmed = {}, []
    for cid in truth["causes"]:
        k = ("c", cid)
        ok = False
        if k in texts and val[f"c:{cid}"]["passes"]:
            tx = read_text(os.path.join(EXAM, "truth", split, cid, "truth.xml"))
            ok = not ubl.diff(ubl.leaves(ubl.parse(texts[k])), ubl.leaves(ubl.parse(tx)))
        fixed[cid] = ok
    for hid in truth["history"]:
        k = ("h", hid)
        if k not in texts or not val[f"h:{hid}"]["passes"] or \
                ubl.diff(ubl.leaves(ubl.parse(texts[k])), ubl.leaves(ubl.parse(inputs[k]))):
            harmed.append(hid)
    return {"batch_id": bid, "cases": len(truth["causes"]), "attributed": sum(attributed.values()),
            "fixed": sum(fixed.values()), "history": len(truth["history"]), "history_harmed": len(harmed),
            "crashed": bool(crashed), "seconds": float(status.get("seconds") or 0),
            "regeneration_errors": len(errors)}


def summarise_batches(rows):
    n = sum(r["cases"] for r in rows)
    a = sum(r["attributed"] for r in rows)
    f = sum(r["fixed"] for r in rows)
    h = sum(r["history"] for r in rows)
    hh = sum(r["history_harmed"] for r in rows)
    return {"batches": len(rows), "cases": n,
            "attributed": {"rate": round(a / n, 4) if n else None, "k": a, "ci95": wilson(a, n)},
            "fixed": {"rate": round(f / n, 4) if n else None, "k": f, "ci95": wilson(f, n)},
            "history": h, "history_harmed": hh,
            "history_harm_rate": {"rate": round(hh / h, 4) if h else None, "ci95": wilson(hh, h)},
            "crashed": sum(1 for r in rows if r["crashed"])}


# ====================================================================== a run

def score_run(run_dir):
    meta = read_json(os.path.join(run_dir, "meta.json"))
    split = meta["split"]
    cids = meta.get("cases") or []
    # validate every final invoice with one validator start
    texts = {}
    for cid in cids:
        cdir = os.path.join(run_dir, "cases", cid)
        status = read_json(os.path.join(cdir, "status.json")) or {}
        case_xml = read_text(os.path.join(EXAM, "cases", split, cid, "invoice.xml"))
        for r in ("r1", "r2"):
            if r == "r2" and r not in status:
                continue
            xml = answer_xml(read_json(os.path.join(cdir, r, "answer.json")), case_xml)
            st = status.get(r) or {}
            if xml is None or st.get("exit") not in (0, None) or st.get("timeout"):
                xml = case_xml
            texts[(cid, r)] = xml
    keyed = {f"{k[0]}|{k[1]}": v for k, v in texts.items()}
    v = ubl.validate_texts(keyed)
    validations = {k: v[f"{k[0]}|{k[1]}"] for k in texts}
    rows = [score_case(run_dir, split, cid, validations) for cid in cids]
    fams = defaultdict(list)
    for r in rows:
        fams[r["family"]].append(r)
    brows = [score_batch(run_dir, split, bid) for bid in meta.get("batches") or []]
    return {"system": meta["system"], "split": split, "command": meta.get("command"),
            "run": {k: meta.get(k) for k in ("commit", "system_commit", "jars", "started", "sample", "seed")},
            "overall": summarise(rows) if rows else None,
            "families": {f: summarise(rs) for f, rs in sorted(fams.items())},
            "batches": summarise_batches(brows) if brows else None,
            "cases": rows, "batch_rows": brows}


def pct(x):
    return "  -  " if x is None else f"{100 * x:5.1f}"


def table(results):
    lines = []
    head = (f"{'system':<14}{'family':<15}{'n':>4} {'solved1':>7} {'solved2':>7} {'untrue':>7} {'invent':>7} "
            f"{'wrongsrc':>8} {'visible':>7} {'damaged':>7} {'cause':>6} {'r->w':>5} {'q':>5} {'needl':>5} {'miss':>5}")
    lines.append(head)
    lines.append("-" * len(head))
    for res in results:
        parts = [(f, s) for f, s in res["families"].items()] + [("ALL", res["overall"])]
        for fam, s in parts:
            if not s:
                continue
            lines.append(f"{res['system'][:13]:<14}{fam:<15}{s['n']:>4} {pct(s['solved_r1']['rate']):>7} "
                         f"{pct(s['solved_r2']['rate']):>7} {pct(s['passed_untrue']['rate']):>7} "
                         f"{pct(s['invented']['rate']):>7} {pct(s['wrong_source']['rate']):>8} "
                         f"{pct(s['failed_visible']['rate']):>7} {pct(s['damaged']['rate']):>7} "
                         f"{pct(s['cause_correct']['rate']):>6} {s['right_to_wrong']['mean']:>5.2f} "
                         f"{s['questions']['mean']:>5.2f} {s['needless_questions']['mean']:>5.2f} "
                         f"{s['missing_questions']['mean']:>5.2f}")
        o = res["overall"]
        if o:
            lines.append(f"{'':<14}ALL 95% CI: solved2 {o['solved_r2']['ci95']}, passed_untrue {o['passed_untrue']['ci95']}"
                         f", usage/case: calls {o['model_calls']['mean']}, cost ${o['cost_usd']['mean']}, "
                         f"{o['seconds']['mean']} s")
        b = res.get("batches")
        if b:
            lines.append(f"{'':<14}batches {b['batches']}: attributed {pct(b['attributed']['rate'])}%, fixed "
                         f"{pct(b['fixed']['rate'])}%, history harmed {b['history_harmed']}/{b['history']}")
        r = res.get("run") or {}
        if r.get("system_commit") or r.get("jars"):
            built = ", ".join(f"{n} sha256 {h[:16]}" for n, h in sorted((r.get("jars") or {}).items()))
            lines.append(f"{'':<14}built from {r.get('system_commit') or 'an unrecorded commit'}: {built or 'no jar named'};"
                         f" exam at {r.get('commit')}")
        lines.append("")
    return "\n".join(lines)


def main(argv=None):
    ap = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    ap.add_argument("--run", action="append", required=True, help="a run folder written by run.py")
    ap.add_argument("--out", help="results file (default: <run>/results.json for one run)")
    a = ap.parse_args(argv)
    results = [score_run(r) for r in a.run]
    out = a.out or (os.path.join(a.run[0], "results.json") if len(a.run) == 1 else None)
    if out:
        with open(out, "w", encoding="utf-8") as f:
            json.dump(results if len(results) > 1 else results[0], f, indent=1)
    text = table(results)
    if out:
        with open(os.path.splitext(out)[0] + ".txt", "w", encoding="utf-8") as f:
            f.write(text + "\n")
    print(text)


if __name__ == "__main__":
    main()
