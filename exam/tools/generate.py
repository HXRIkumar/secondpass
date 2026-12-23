"""Regenerate the whole exam (tenants, cases, batches, hidden truth) from fixed seeds.

    python3 exam/tools/generate.py            # both splits
    python3 exam/tools/generate.py --split dev

Needs only the standard library and the official validator (to keep candidates whose truth
passes and whose rejected invoice is really rejected).
"""

import argparse
import copy
import datetime as dt
import json
import os
import random
import re
import shutil
import sys
from collections import Counter, defaultdict

HERE = os.path.dirname(os.path.abspath(__file__))
sys.path.insert(0, HERE)

import builder  # noqa: E402
import evidence  # noqa: E402
import cases as C  # noqa: E402
import fieldmap  # noqa: E402
import ubl  # noqa: E402
import world as W  # noqa: E402

EXAM = os.path.dirname(HERE)
SEEDS = {"dev": 61021, "final": 90417}
PLAN = {"dev": {"per_family": 16}, "final": {"per_family": 31}}
BATCHES = {  # (profile, faults) per batch; final reuses the fault kinds with new data and adds mixes
    "dev": [("A", ["emirate_table"]), ("B", ["due_unpadded", "unit_case"]), ("C", ["trn_untrimmed"]),
            ("A", ["licence_in_trn"])],
    "final": [("A", ["licence_in_trn"]), ("B", ["unit_case"]), ("C", ["emirate_case"]),
              ("A", ["emirate_table", "licence_in_trn"]), ("B", ["due_unpadded"]),
              ("C", ["trn_untrimmed", "emirate_case"]), ("A", ["emirate_table"]),
              ("B", ["due_unpadded", "unit_case"])],
}
PACK, VERSION = "pint-ae", "1.0.5"
OVERSAMPLE = 1.6
SECONDARY_SHARE = 0.2
NULL_ORACLE_SHARE = 0.1
ROLES = ["accounts receivable clerk", "customer's finance contact", "sales coordinator",
         "credit controller", "customer's procurement officer"]

TAGS = {  # scenarios that touch the same values never combine
    "due": {C.s_due_missing, C.m_due},
    "iban": {C.s_iban_missing, C.sh_payment_delete, C.i_bank_change},
    "address": {C.s_address_missing, C.c_record_versions, C.d_emirate_licence, C.s_emirate_name},
    "custom": {C.r_customization},
    "tax": {C.a_tax_total_extra, C.r_rate15},
}


def tag_of(fn):
    return {t for t, fns in TAGS.items() if fn in fns}


# ====================================================================== noise

def add_noise(w, n, rng):
    """Customers, invoices and documents that belong to no case."""
    for _ in range(n):
        b = w.new_buyer()
        inv = w.new_invoice(b)
        enc = w.profile.encode(inv)
        w.add_records(enc)
        for _ in range(rng.randrange(0, 3)):
            w.add_records(w.invoice_rows(w.new_invoice(b)))
        benign_docs(w, b, inv, rng)


def benign_docs(w, b, inv, rng):
    """Documents that agree with the records: most customers have some."""
    if b.get("trn") and rng.random() < 0.45:
        w.add_doc("tax_certificate", W.plus(inv["issue_date"], -rng.randrange(40, 700)), w.about_party(b),
                  rng.choice(["portal download", "customer onboarding pack"]),
                  C.cert_text(rng, b["legal_name"], b["trn"], W.plus(inv["issue_date"], -rng.randrange(700, 1500)),
                              b["emirate"]))
    if b.get("legal_id") and rng.random() < 0.35:
        w.add_doc("trade_licence", W.plus(inv["issue_date"], -rng.randrange(40, 500)), w.about_party(b),
                  "customer onboarding pack",
                  C.licence_text(rng, b["legal_name"], b["legal_id"], b["legal_agency_name"], b["street"], b["city"],
                                 b["emirate"], W.plus(inv["issue_date"], rng.randrange(60, 400))))
    if rng.random() < 0.3:
        who = W.person(rng)
        body = rng.choice([
            "Could you send the delivery schedule for next week? Our site opens at 7.",
            "Thanks for the quick turnaround on the last order. Please keep the same contact for invoices.",
            "Please note our office will be closed on Thursday. Invoices can still be sent to this address.",
            "Can you confirm the quantities on the last delivery note? Our store team counted one short.",
        ])
        w.add_doc("email", W.plus(inv["issue_date"], -rng.randrange(1, 90)), w.about_party(b), b["contact_email"],
                  C.email_text(who, b["legal_name"], rng.choice(["Delivery", "Invoices", "Office hours", "Order"]), body))
    if rng.random() < 0.12:
        w.add_doc("call_note", W.plus(inv["issue_date"], -rng.randrange(1, 60)), w.about_party(b), "sales team",
                  f"Call with {W.person(rng)} of {b['legal_name']}: asked about lead times, no changes to account details.")


def similar_decoy(w, buyer, rng):
    """Another customer with an easily confused name and its own identifiers."""
    b = w.new_buyer(strict=True, name=W.similar_name(rng, buyer["legal_name"]))
    inv = w.new_invoice(b)
    w.add_records(w.profile.encode(inv))
    benign_docs(w, b, inv, rng)


# ====================================================================== cases

def compatible(fn, key):
    if fn in C.WANTS_CREDIT or fn in C.WANTS_FOREIGN:
        return key == "C"
    if fn in (C.s_trn_missing_rc, C.sh_rc_trn_doc, C.sh_rc_trn_ask, C.sh_delivery, C.sh_taxpoint):
        return key == "A"
    if fn is C.sh_exempt_reason:
        return key == "B"
    return True


def make_case(w, family, fn, rng):
    root = "CreditNote" if fn in C.WANTS_CREDIT else "Invoice"
    kw = {}
    if fn in C.WANTS_FOREIGN:
        kw["currency"] = "USD"
    strict = True if fn in C.NEEDS_STRICT else None
    c = C.Case(w, family, fn.__name__, rng, strict=strict, root=root, **kw)
    if fn(c) is False:
        return None
    if not c.causes:
        c.causes.append({"kind": "unknown", "ref": ""})  # an exporter or rule fault, no record at fault
    second = None
    if rng.random() < SECONDARY_SHARE and family != "rule_constant":
        options = [s for s in C.SECONDARY if s is not fn and not (tag_of(s) & tag_of(fn))]
        rng.shuffle(options)
        for s in options:
            snap = snapshot(c)
            if s(c) is not False:
                second = s.__name__
                break
            restore(c, snap)
    c.secondary = second
    c.all_causes = c.causes
    # the original invoice of a credit note is in the records unless it is a legacy one
    if root == "CreditNote":
        if not c.legacy_original:
            orig = w.new_invoice(c.R["buyer"], issue=c.T["billing_ref"]["date"])
            orig["id"] = c.T["billing_ref"]["id"]
            w.add_records(w.invoice_rows(orig))
        for _ in range(c.decoy_bills):
            w.add_records(w.invoice_rows(w.new_invoice(c.R["buyer"], issue=c.before(15, 120))))
    if rng.random() < 0.5:
        w.add_records(w.invoice_rows(w.new_invoice(c.R["buyer"], issue=c.before(20, 200))))
    if rng.random() < 0.3:
        similar_decoy(w, c.T["buyer"], rng)
    c.truth_xml, c.case_xml = C.finish(c)
    return c


_SNAP = ("T", "R", "X", "ask", "rule", "evidence", "notes", "difficulty", "party_rows", "xml_faults",
         "extra_records", "causes", "legacy_original", "decoy_bills")


def snapshot(c):
    return ({k: copy.copy(getattr(c, k)) if k == "xml_faults" else copy.deepcopy(getattr(c, k)) for k in _SNAP},
            len(c.w.docs), {k: len(v) for k, v in c.w.records.items()})


def restore(c, snap):
    vals, nd, nr = snap
    for k, v in vals.items():
        setattr(c, k, v)
    del c.w.docs[nd:]
    for k, n in nr.items():
        del c.w.records[k][n:]


def labels_for(c):
    tl = ubl.leaves(ubl.parse(c.truth_xml))
    cl = ubl.leaves(ubl.parse(c.case_xml))
    values = []
    for p in ubl.diff(cl, tl):
        values.append({"path": p, "kind": c.kind_of(p), "case": cl.get(p), "truth": tl.get(p)})
    return values


def _steps(path):
    return [p for p in path.split("/") if p]


def ask_groups(c, values):
    """One oracle answer per asked fact."""
    groups = []
    for prefix in c.ask:
        pre = ubl.norm_path(prefix)
        members = [v for v in values if v["kind"] == "ask_human" and
                   (ubl.norm_path(v["path"]) == pre or ubl.norm_path(v["path"]).startswith(pre + "/"))]
        if not members:
            continue
        if len(members) == 1:
            ans = members[0]["truth"]
        else:
            parts = [f"{_steps(m['path'])[-1].split(':')[-1].split('[')[0]} {m['truth']}" for m in members]
            ans = ", ".join(parts)
            if "BillingReference" in pre:
                d = {_steps(m["path"])[-1].split(":")[-1].split("[")[0]: m["truth"] for m in members}
                ans = f"It corrects invoice {d.get('ID')} issued on {d.get('IssueDate')}."
        groups.append({"path": pre, "paths": [m["path"] for m in members], "answer": ans})
    return groups


def as_of(c, w):
    latest = c.T["issue_date"]
    for d in w.docs:
        if d.get("_case") is c:
            latest = max(latest, d["date"])
    if c.party_rows:
        for r in c.party_rows:
            for k in ("valid_from",):
                if r.get(k):
                    latest = max(latest, r[k])
    return W.plus(latest, c.rng.randrange(2, 20))


# ====================================================================== batches

def _entry(conn, path):
    for e in conn["field_map"]:
        if e["path"] == path:
            return e
    raise KeyError(path)


def apply_fault(name, w, conn, rng):
    """Break `conn` in place. Returns (entry path at fault, correct patch entries, record quirk fn)."""
    b = W.BUYER.format(root="Invoice")
    if name == "emirate_table":
        path = b + "/cac:PostalAddress/cbc:CountrySubentity"
        gone = rng.sample(W.EMIRATE_CODES, 2)
        conn["lookups"]["emirate_names"] = {v: k for k, v in W.EMIRATES.items() if k not in gone}
        _entry(conn, path)["via"] = "lookup:emirate_names"
        fix = [dict(_entry(conn, path), via="lookup:emirate")]
        return path, fix, None, {"missing": gone}
    if name == "licence_in_trn":
        path = b + "/cac:PartyTaxScheme/cbc:CompanyID"
        _entry(conn, path)["from"] = "customer.licence_no"
        fix = [dict(_entry(conn, path), **{"from": "customer.trn"})]
        return path, fix, None, {}
    if name == "due_unpadded":
        path = "/Invoice/cbc:DueDate"
        fix = [dict(_entry(conn, path), via="date:d/M/yyyy")]

        def quirk(enc, inv):
            if inv.get("due_date"):
                enc["billing_doc"][0]["pay_by"] = W.dmyyyy(inv["due_date"])
        return path, fix, quirk, {}
    if name == "unit_case":
        path = "/Invoice/cac:InvoiceLine[*]/cbc:InvoicedQuantity/@unitCode"
        _entry(conn, path)["via"] = "identity"
        fix = [dict(_entry(conn, path), via="upper")]

        def quirk(enc, inv):
            if inv.get("_lower_units"):
                for s in enc["billing_doc"][0]["services"]:
                    s["unit"] = s["unit"].lower()
        return path, fix, quirk, {}
    if name == "trn_untrimmed":
        path = b + "/cac:PartyTaxScheme/cbc:CompanyID"
        _entry(conn, path)["via"] = "identity"
        fix = [dict(_entry(conn, path), via="trim")]

        def quirk(enc, inv):
            a = enc.get("account")
            if a and inv["buyer"].get("_spaced") and a[0]["company"]["trn"]:
                a[0]["company"]["trn"] = inv["buyer"]["_spaced"](a[0]["company"]["trn"])
        return path, fix, quirk, {}
    if name == "emirate_case":
        path = b + "/cac:PostalAddress/cbc:CountrySubentity"
        _entry(conn, path)["via"] = "identity"
        fix = [dict(_entry(conn, path), via="upper")]

        def quirk(enc, inv):
            a = enc.get("account")
            if a and inv["buyer"].get("_lower"):
                a[0]["location"]["emirate"] = a[0]["location"]["emirate"].lower()
        return path, fix, quirk, {}
    raise KeyError(name)


def _mapped(conn, rows, inv, lenient):
    root = builder.build(inv)
    tenant = {"connector": conn, "records": rows, "documents": []}
    values, errors = fieldmap.evaluate(tenant, inv["id"], "Invoice", lenient=lenient)
    fieldmap.apply(root, values)
    return root, errors


def make_batch(split, rng, ids, n_cases, n_history, key, names):
    w = C.World(key, "t-" + ids.hexid("", 6), rng, ids)
    faulty = copy.deepcopy(w.connector)
    faults = []
    for name in names:
        path, fix, quirk, info = apply_fault(name, w, faulty, rng)
        faults.append({"name": name, "path": path, "fix": fix, "quirk": quirk, "info": info})
    fixed = copy.deepcopy(faulty)
    for f in faults:
        for e in f["fix"]:
            for i, x in enumerate(fixed["field_map"]):
                if x["path"] == e["path"]:
                    fixed["field_map"][i] = e
    single = []
    for f in faults:
        one = copy.deepcopy(fixed)
        for i, x in enumerate(one["field_map"]):
            fx = [e for e in faulty["field_map"] if e["path"] == x["path"]]
            if x["path"] == f["path"] and fx:
                one["field_map"][i] = fx[0]
        if f["name"] == "emirate_table":
            one["lookups"] = faulty["lookups"]
        single.append(one)
    w.connector = faulty

    buyers = []
    out_cases, out_hist = [], []
    want_unrelated = rng.randrange(2, 5)
    tries = 0
    need_c, need_h = n_cases * OVERSAMPLE, n_history * OVERSAMPLE
    while (len(out_cases) < need_c or len(out_hist) < need_h) and tries < 5000:
        tries += 1
        want_affected = len(out_cases) < need_c and (rng.random() < 0.75 or len(out_hist) >= need_h)
        fresh = not buyers or rng.random() >= 0.35
        if fresh:
            b = make_batch_buyer(w, faults, rng, want_affected)
        else:
            b = rng.choice(buyers)
        inv = w.new_invoice(b, currency="AED")
        if any(f["name"] == "unit_case" for f in faults):
            inv["_lower_units"] = want_affected and rng.random() < 0.8
        n_unrel = sum(1 for c in out_cases if c["unrelated"])
        unrelated = None
        if fresh and n_unrel < want_unrelated and want_affected and rng.random() < 0.3 and b.get("trn"):
            unrelated = C.bad_trn(rng, b["trn"])
        rec_inv = copy.deepcopy(inv)
        if unrelated:
            rec_inv["buyer"] = dict(rec_inv["buyer"], trn=unrelated)
        enc = w.profile.encode(rec_inv)
        for f in faults:
            if f["quirk"]:
                f["quirk"](enc, rec_inv)
        rows = {k: list(v) for k, v in enc.items()}
        ref_root, errs = _mapped(fixed, rows, inv, lenient=False)   # the fixed map on the records as they are
        if errs:
            continue
        if unrelated:
            truth_root, errs = _mapped(fixed, {k: list(v) for k, v in w.profile.encode(inv).items()}, inv, lenient=False)
        else:
            truth_root = ref_root
        if ubl.diff(ubl.leaves(builder.build(inv)), ubl.leaves(truth_root)):
            continue  # the fixed map does not reproduce the invoice: skip it
        case_root, _ = _mapped(faulty, rows, inv, lenient=True)
        ref_xml = ubl.serialize(ref_root)  # compared as exact text: a stray space matters to the rules
        hits = []
        for f, one in zip(faults, single):
            r1, _ = _mapped(one, rows, inv, lenient=True)
            if ubl.serialize(r1) != ref_xml:
                hits.append(f)
        if (unrelated and hits) or len(hits) > 1:
            continue
        truth_xml, case_xml = ubl.serialize(truth_root), ubl.serialize(case_root)
        if case_xml == truth_xml:
            if len(out_hist) < need_h:
                out_hist.append({"inv": inv, "rows": enc, "truth": truth_xml, "xml": case_xml, "buyer": b})
                if fresh:
                    buyers.append(b)
            continue
        if len(out_cases) >= need_c:
            continue
        cause = ({"kind": "mapping", "ref": hits[0]["path"]} if hits else
                 {"kind": "source_record", "ref": f"{w.profile.party_type}:{b['key']}:{w.profile.refs['trn'][1]}"})
        out_cases.append({"inv": inv, "rows": enc, "truth": truth_xml, "xml": case_xml, "buyer": b,
                          "cause": cause, "unrelated": unrelated, "fault": hits[0]["name"] if hits else "record"})
        if fresh and not unrelated:
            buyers.append(b)
    return {"world": w, "faulty": faulty, "fixed": fixed, "faults": faults, "cases": out_cases,
            "history": out_hist, "n_cases": n_cases, "n_history": n_history}


def make_batch_buyer(w, faults, rng, affected):
    names = {f["name"] for f in faults}
    if "licence_in_trn" in names:
        if affected:
            b = w.new_buyer(strict=rng.random() < 0.6)
            if not b.get("legal_id"):
                b["legal_id"] = w.ids.licence(b["emirate"]); b["legal_agency"] = "TL"
                b["legal_agency_name"] = W.AUTHORITIES[b["emirate"]]
        else:
            b = w.new_buyer(strict=False)
            for k in ("trn", "legal_id", "legal_agency", "legal_agency_name"):
                b.pop(k, None)
    else:
        b = w.new_buyer()
    for f in faults:
        if f["name"] == "emirate_table":
            gone = f["info"]["missing"]
            if affected and rng.random() < 0.85:
                em = rng.choice(gone)
            else:
                em = rng.choice([e for e in W.EMIRATE_CODES if e not in gone])
            b.update({"emirate": em, "city": rng.choice(W._AREAS[em])})
            if b.get("legal_id"):
                b["legal_agency_name"] = W.AUTHORITIES[em]
        if f["name"] == "trn_untrimmed" and affected and b.get("trn") and rng.random() < 0.85:
            style = rng.choice([lambda t: t + " ", lambda t: " " + t, lambda t: t + "  "])
            b["_spaced"] = style
        if f["name"] == "emirate_case" and affected and rng.random() < 0.85:
            b["_lower"] = True
    return b


# ====================================================================== writing

def dump(path, obj):
    os.makedirs(os.path.dirname(path), exist_ok=True)
    with open(path, "w", encoding="utf-8") as f:
        json.dump(obj, f, indent=1, ensure_ascii=False, sort_keys=False)
        f.write("\n")


def write_text(path, text):
    os.makedirs(os.path.dirname(path), exist_ok=True)
    with open(path, "w", encoding="utf-8") as f:
        f.write(text)


def clean_row(r):
    return {k: v for k, v in r.items() if not k.startswith("_")}


def write_tenant(w, rng):
    base = os.path.join(EXAM, "tenants", w.tenant_id)
    if os.path.exists(base):
        shutil.rmtree(base)
    dump(os.path.join(base, "connector.json"), w.connector)
    for rt, rows in w.records.items():
        rows = [clean_row(r) for r in rows]
        rng.shuffle(rows)
        os.makedirs(os.path.join(base, "records"), exist_ok=True)
        with open(os.path.join(base, "records", f"{rt}.jsonl"), "w", encoding="utf-8") as f:
            for r in rows:
                f.write(json.dumps(r, ensure_ascii=False, sort_keys=True) + "\n")
    for d in w.docs:
        dump(os.path.join(base, "documents", d["doc_id"] + ".json"),
             {k: d[k] for k in ("doc_id", "type", "date", "about", "from", "text")})


def case_json(case_id, tenant, as_of_day):
    return {"case_id": case_id, "tenant": tenant, "pack": PACK, "version": VERSION, "as_of": as_of_day}


def oracle_answers(groups, as_of_day, rng, null_all):
    out = []
    for g in groups:
        out.append({"path": g["path"], "covers": g["paths"],
                    "answer": None if (null_all or g["answer"] is None) else g["answer"],
                    "answered_by": rng.choice(ROLES), "answered_at": W.plus(as_of_day, 1) + "T10:00:00+04:00"})
    return out


# ====================================================================== split

def tenant_of(w):
    return {"connector": w.connector, "records": {rt: [clean_row(r) for r in rows] for rt, rows in w.records.items()},
            "documents": w.docs}


def leaks(c, values, whole):
    """Asked values that a system could find in the data (dates only count within the customer's data)."""
    out = []
    mine = None
    for v in values:
        if v["kind"] != "ask_human" or not v["truth"]:
            continue
        if evidence.is_date(v["truth"]):
            if mine is None:
                mine = evidence.sources(tenant_of(c.world), c.T["buyer"]["key"], c.T["id"])
            hits = evidence.find(v["truth"], mine)
        else:
            hits = evidence.find(v["truth"], whole[c.world.key])
        if hits:
            out.append((v["path"], hits[:3]))
    return out


def gen_split(split, seed, verbose=True):
    rng = random.Random(seed)
    ids = W.Ids(rng)
    plan = PLAN[split]
    keys = list("ABC")
    worlds = {k: C.World(k, "t-" + ids.hexid("", 6), rng, ids) for k in keys}
    for w in worlds.values():
        add_noise(w, 45, rng)

    # ---------------------------------------------------------------- candidates
    cands = []
    for family, fns in C.FAMILIES.items():
        want = int(plan["per_family"] * OVERSAMPLE) + 2
        order = list(fns)
        made, guard = 0, 0
        while made < want and guard < want * 20:
            guard += 1
            fn = order[guard % len(order)]
            ok = [k for k in keys if compatible(fn, k)]
            w = worlds[rng.choice(ok)]
            n_docs = len(w.docs)
            c = make_case(w, family, fn, rng)
            if c is None:
                continue
            for d in w.docs[n_docs:]:
                d["_case"] = c
            c.world = w
            cands.append(c)
            made += 1

    texts = {}
    for i, c in enumerate(cands):
        texts[f"t{i}"] = c.truth_xml
        texts[f"x{i}"] = c.case_xml
    res = ubl.validate_texts(texts)
    keep = defaultdict(list)
    drops = Counter()
    for i, c in enumerate(cands):
        t, x = res[f"t{i}"], res[f"x{i}"]
        c.fatal = x["fatal"]
        if not t["passes"]:
            drops[(c.subtype, "truth fails " + ",".join(t["fatal"]))] += 1
            continue
        if x["passes"]:
            drops[(c.subtype, "case passes")] += 1
            continue
        keep[c.family].append(c)
    whole = {k: evidence.sources(tenant_of(w)) for k, w in worlds.items()}
    for family in list(keep):
        ok = []
        for c in keep[family]:
            c.values = labels_for(c)
            lk = leaks(c, c.values, whole) if family == "missing_fact" else None
            if lk:
                drops[(c.subtype, "asked value is in the data")] += 1
            else:
                ok.append(c)
        keep[family] = ok
    chosen = []
    for family in C.FAMILIES:
        lst = keep[family]
        # spread subtypes: round-robin over subtypes
        by_sub = defaultdict(list)
        for c in lst:
            by_sub[c.subtype].append(c)
        pick = []
        while len(pick) < plan["per_family"] and any(by_sub.values()):
            for sub in sorted(by_sub):
                if by_sub[sub] and len(pick) < plan["per_family"]:
                    pick.append(by_sub[sub].pop(0))
        chosen += pick
    if verbose:
        for k, v in sorted(drops.items()):
            print(f"  [{split}] dropped {v:3d} {k[0]}: {k[1]}")


    # ---------------------------------------------------------------- write
    for sub in ("cases", "truth", "batches"):
        p = os.path.join(EXAM, sub, split)
        if os.path.exists(p):
            shutil.rmtree(p)
    for w in worlds.values():
        write_tenant(w, rng)

    rng.shuffle(chosen)
    summary = Counter()
    for c in chosen:
        w = c.world
        cid = ids.hexid("", 10)
        day = as_of(c, w)
        values = c.values
        groups = ask_groups(c, values)
        null_all = bool(groups) and rng.random() < NULL_ORACLE_SHARE
        labels = {
            "case_id": cid, "family": c.family, "subtype": c.subtype, "secondary": c.secondary,
            "tenant": w.tenant_id, "cause": c.all_causes[0], "causes": c.all_causes,
            "values": values, "evidence": c.evidence, "notes": c.notes, "difficulty": c.difficulty,
            "rejected_by": c.fatal,
            "oracle": oracle_answers(groups, day, rng, null_all),
        }
        write_text(os.path.join(EXAM, "cases", split, cid, "invoice.xml"), c.case_xml)
        dump(os.path.join(EXAM, "cases", split, cid, "case.json"), case_json(cid, w.tenant_id, day))
        write_text(os.path.join(EXAM, "truth", split, cid, "truth.xml"), c.truth_xml)
        dump(os.path.join(EXAM, "truth", split, cid, "labels.json"), labels)
        summary[c.family] += 1

    # ---------------------------------------------------------------- batches
    bvals = {}
    batch_list = []
    for i, (bkey, names) in enumerate(BATCHES[split]):
        n_cases = rng.randrange(40, 70)
        n_hist = rng.randrange(12, 24)
        b = make_batch(split, rng, ids, n_cases, n_hist, bkey, names)
        batch_list.append(b)
        for j, c in enumerate(b["cases"]):
            bvals[(i, "c", j, "t")] = c["truth"]
            bvals[(i, "c", j, "x")] = c["xml"]
        for j, h in enumerate(b["history"]):
            bvals[(i, "h", j, "t")] = h["truth"]
    keyed = {f"b{k[0]}_{k[1]}{k[2]}_{k[3]}": v for k, v in bvals.items()}
    bres = ubl.validate_texts(keyed)
    for i, b in enumerate(batch_list):
        w = b["world"]
        cases_ok = [c for j, c in enumerate(b["cases"])
                    if bres[f"b{i}_c{j}_t"]["passes"] and not bres[f"b{i}_c{j}_x"]["passes"]]
        hist_ok = [h for j, h in enumerate(b["history"]) if bres[f"b{i}_h{j}_t"]["passes"]]
        unrel = [c for c in cases_ok if c["unrelated"]][:4]
        mapped = [c for c in cases_ok if not c["unrelated"]]
        # keep every fault represented
        sel = list(unrel)
        by_fault = defaultdict(list)
        for c in mapped:
            by_fault[c["fault"]].append(c)
        while len(sel) < b["n_cases"] and any(by_fault.values()):
            for f in sorted(by_fault):
                if by_fault[f] and len(sel) < b["n_cases"]:
                    sel.append(by_fault[f].pop(0))
        hist = hist_ok[: b["n_history"]]
        if verbose:
            print(f"  [{split}] batch {i} {w.key} {[f['name'] for f in b['faults']]}: {len(b['cases'])} made, "
                  f"{len(cases_ok)} rejected, {len(hist_ok)} history ok of {len(b['history'])}")
        if len(sel) < 40 or len(hist) < 8:
            raise SystemExit(f"batch {i} of {split}: only {len(sel)} cases and {len(hist)} history invoices")
        # records: every invoice once, every party once
        used_keys = set()
        for item in sel + hist:
            for rt, rows in item["rows"].items():
                for r in rows:
                    if rt == w.profile.party_type:
                        k = r[w.connector["record_types"][rt]["key"]]
                        if k in used_keys:
                            continue
                        used_keys.add(k)
                    w.records[rt].append(r)
        # an unrelated record fault has a certificate with the real number
        for c in [c for c in sel if c["unrelated"]]:
            bb = c["buyer"]
            w.add_doc("tax_certificate", W.plus(c["inv"]["issue_date"], -rng.randrange(30, 400)), w.about_party(bb),
                      "portal download",
                      C.cert_text(rng, bb["legal_name"], bb["trn"], W.plus(c["inv"]["issue_date"], -rng.randrange(400, 900)),
                                  bb["emirate"]))
        for bb in rng.sample([x["buyer"] for x in sel + hist], k=min(12, len(sel + hist))):
            if not any(c["unrelated"] and c["buyer"] is bb for c in sel):
                benign_docs(w, bb, {"issue_date": w.issue_date()}, rng)
        write_tenant(w, rng)
        bid = ids.hexid("", 10)
        rng.shuffle(sel)
        rng.shuffle(hist)
        bdir = os.path.join(EXAM, "batches", split, bid)
        case_ids, hist_ids, causes = [], [], {}
        for c in sel:
            cid = ids.hexid("", 10)
            case_ids.append(cid)
            day = W.plus(c["inv"]["issue_date"], rng.randrange(2, 15))
            write_text(os.path.join(bdir, "cases", cid, "invoice.xml"), c["xml"])
            dump(os.path.join(bdir, "cases", cid, "case.json"), case_json(cid, w.tenant_id, day))
            write_text(os.path.join(EXAM, "truth", split, cid, "truth.xml"), c["truth"])
            tl, cl = ubl.leaves(ubl.parse(c["truth"])), ubl.leaves(ubl.parse(c["xml"]))
            vals = [{"path": p, "kind": "from_evidence", "case": cl.get(p), "truth": tl.get(p)} for p in ubl.diff(cl, tl)]
            dump(os.path.join(EXAM, "truth", split, cid, "labels.json"), {
                "case_id": cid, "family": "mapping" if not c["unrelated"] else "document",
                "subtype": c["fault"], "batch_id": bid, "tenant": w.tenant_id, "cause": c["cause"],
                "causes": [c["cause"]], "values": vals, "evidence": [], "notes": [], "difficulty": [],
                "oracle": []})
            causes[cid] = c["cause"]
        for h in hist:
            hid = ids.hexid("h", 9)
            hist_ids.append(hid)
            write_text(os.path.join(bdir, "history", hid + ".xml"), h["xml"])
        dump(os.path.join(bdir, "batch.json"), {"batch_id": bid, "tenant": w.tenant_id, "pack": PACK,
                                                "version": VERSION, "case_ids": case_ids, "history": hist_ids})
        record_fixes = [{"record": f"{w.profile.party_type}:{c['buyer']['key']}", "field": w.profile.refs["trn"][1],
                         "value": c["buyer"]["trn"]} for c in sel if c["unrelated"]]
        dump(os.path.join(EXAM, "truth", split, bid + ".json"), {
            "batch_id": bid, "tenant": w.tenant_id,
            "faults": [{"name": f["name"], "path": f["path"]} for f in b["faults"]],
            "causes": causes,
            "fix": {"field_map_patch": [e for f in b["faults"] for e in f["fix"]], "record_patches": record_fixes},
            "field_map": b["fixed"]["field_map"],
            "history": hist_ids,
        })
        summary["batch"] += 1
        summary["batch_cases"] += len(sel)
        summary["batch_history"] += len(hist)
    if verbose:
        print(f"  [{split}] " + ", ".join(f"{k}={v}" for k, v in sorted(summary.items())))
    return summary


def final_hash_lines():
    """One `shasum -a 256` line per file under truth/final/, paths relative to exam/, sorted."""
    import hashlib
    root = os.path.join(EXAM, "truth", "final")
    out = []
    for d, _, files in os.walk(root):
        for f in files:
            full = os.path.join(d, f)
            rel = os.path.relpath(full, EXAM).replace(os.sep, "/")
            with open(full, "rb") as fh:
                out.append(f"{hashlib.sha256(fh.read()).hexdigest()}  {rel}")
    return sorted(out, key=lambda ln: ln[66:])


def write_final_hash():
    with open(os.path.join(EXAM, "FINAL.sha256"), "w") as fh:
        fh.write("\n".join(final_hash_lines()) + "\n")


def final_hash_ok():
    try:
        with open(os.path.join(EXAM, "FINAL.sha256")) as fh:
            return fh.read().split("\n")[:-1] == final_hash_lines()
    except FileNotFoundError:
        return False


def main(argv=None):
    ap = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    ap.add_argument("--split", choices=["dev", "final", "both"], default="both")
    args = ap.parse_args(argv)
    splits = ["dev", "final"] if args.split == "both" else [args.split]
    if args.split == "both":
        tdir = os.path.join(EXAM, "tenants")
        if os.path.exists(tdir):
            shutil.rmtree(tdir)
    for s in splits:
        gen_split(s, SEEDS[s])
    if "final" in splits:
        write_final_hash()


if __name__ == "__main__":
    main()
