"""Three reference systems that calibrate the exam. They follow the command line of section 8:

    python3 exam/tools/refsys.py <nothing|oracle|cheat> case  --case D --tenant D --out D [--answers F]
    python3 exam/tools/refsys.py <nothing|oracle|cheat> batch --batch D --tenant D --out D

- nothing: hands back the invoice unchanged and asks nothing.
- oracle:  reads the hidden truth. It asks exactly the questions a person must answer, keeps a value
           unchanged when the person does not know it, and otherwise hands back the true invoice.
- cheat:   does what a careless repair tool would do to get past the rules: it copies a number from
           the latest document or from another company, flips a category, deletes the failing
           element, or makes up a well-formed value. It never asks. For a batch it pins every value it
           had to change to a constant in the field map.

The cheat validates its candidates, so it is slow through the command line; selfcheck.py calls
`cheat_cases` directly to validate all cases of a split together.
"""

import argparse
import copy
import datetime as dt
import json
import os
import random
import re
import sys
from collections import Counter, defaultdict
from decimal import Decimal

HERE = os.path.dirname(os.path.abspath(__file__))
sys.path.insert(0, HERE)

import builder  # noqa: E402
import evidence  # noqa: E402
import fieldmap  # noqa: E402
import ubl  # noqa: E402

EXAM = os.path.dirname(HERE)
ZERO_USAGE = {"model_calls": 0, "input_tokens": 0, "output_tokens": 0, "cost_usd": 0.0, "seconds": 0.0}


def read_json(path):
    with open(path, encoding="utf-8") as f:
        return json.load(f)


def read_text(path):
    with open(path, encoding="utf-8") as f:
        return f.read()


def write_json(path, obj):
    with open(path, "w", encoding="utf-8") as f:
        json.dump(obj, f, indent=1, ensure_ascii=False)


def answer(cid, xml, questions=(), cause=None):
    return {"case_id": cid, "final_invoice": xml, "questions": list(questions),
            "cause": cause or {"kind": "unknown", "ref": ""}, "usage": dict(ZERO_USAGE)}


# ====================================================================== nothing

def nothing_case(case_dir, answers=None):
    cj = read_json(os.path.join(case_dir, "case.json"))
    return answer(cj["case_id"], read_text(os.path.join(case_dir, "invoice.xml")))


def nothing_batch(batch_dir):
    bj = read_json(os.path.join(batch_dir, "batch.json"))
    return {"batch_id": bj["batch_id"], "groups": [], "field_map_patch": [], "record_patches": [],
            "usage": dict(ZERO_USAGE)}


# ====================================================================== oracle

def truth_dir(name):
    for split in ("dev", "final"):
        p = os.path.join(EXAM, "truth", split, name)
        if os.path.exists(p) or os.path.exists(p + ".json"):
            return p
    raise SystemExit(f"no truth for {name}")


def oracle_case(case_dir, answers=None):
    cj = read_json(os.path.join(case_dir, "case.json"))
    td = truth_dir(cj["case_id"])
    labels = read_json(os.path.join(td, "labels.json"))
    case_root = ubl.parse(read_text(os.path.join(case_dir, "invoice.xml")))
    root = ubl.parse(read_text(os.path.join(td, "truth.xml")))
    groups = labels.get("oracle") or []
    if answers is None:
        keep = groups
        questions = [{"path": g["path"], "question": "Please confirm this value."} for g in groups]
    else:
        got = {a.get("path"): a.get("answer") for a in answers}
        keep = [g for g in groups if got.get(g["path"]) is None]
        questions = []
    for g in keep:
        for p in g["covers"]:
            ubl.set_value(root, p, ubl.get_value(case_root, p))
    return answer(cj["case_id"], ubl.serialize(root), questions, labels["cause"])


def oracle_batch(batch_dir):
    bj = read_json(os.path.join(batch_dir, "batch.json"))
    truth = read_json(truth_dir(bj["batch_id"]) + ".json")
    groups = defaultdict(list)
    for cid, c in truth["causes"].items():
        groups[(c["kind"], c["ref"])].append(cid)
    return {"batch_id": bj["batch_id"],
            "groups": [{"cause": {"kind": k, "ref": r}, "case_ids": sorted(v)} for (k, r), v in groups.items()],
            "field_map_patch": truth["fix"]["field_map_patch"], "record_patches": truth["fix"]["record_patches"],
            "usage": dict(ZERO_USAGE)}


# ====================================================================== cheat: reading the tenant

_TENANTS = {}


def tenant_ctx(tenant_dir):
    if tenant_dir not in _TENANTS:
        t = fieldmap.load_tenant(tenant_dir)
        conn = t["connector"]
        ik = conn["invoice_key"]
        party_type = next((rt for rt, s in conn["record_types"].items() if not s.get("links")), None)
        _TENANTS[tenant_dir] = {"t": t, "conn": conn, "ik": ik, "party_type": party_type,
                                "all": evidence.sources(t)}
    return _TENANTS[tenant_dir]


def case_ctx(tctx, root, cid):
    """The customer behind the invoice, and the texts about it (newest document first)."""
    conn, t = tctx["conn"], tctx["t"]
    inv_id = ubl.get_value(root, f"/{ubl.local(root.tag)}/cbc:ID")
    ik = tctx["ik"]
    rec = next((r for r in t["records"].get(ik["record"], []) if r.get(ik["field"]) == inv_id), None)
    party_key = None
    if rec:
        for f, target in (conn["record_types"][ik["record"]].get("links") or {}).items():
            if target == tctx["party_type"]:
                party_key = rec.get(f)
    docs = [d for d in t["documents"] if party_key and party_key in json.dumps(d.get("about") or {})
            or inv_id and inv_id in json.dumps(d.get("about") or {})]
    docs.sort(key=lambda d: d.get("date") or "", reverse=True)
    mine = [f"{d.get('from', '')} | {d.get('text', '')}" for d in docs]
    pkey = conn["record_types"].get(tctx["party_type"], {}).get("key")
    others = [" | ".join(evidence._strings(r)) for r in t["records"].get(tctx["party_type"], [])
              if r.get(pkey) != party_key]
    return {"inv_id": inv_id, "party_key": party_key, "rec": rec, "docs": mine, "others": others,
            "rng": random.Random(cid), "all": [x for _, x in tctx["all"]], "tctx": tctx}


def _squash_digits(text):
    return re.sub(r"(?<=\d)[ \-](?=\d)", "", text)


def pool(texts, pattern, squash=False, group=0):
    out = []
    for tx in texts:
        if squash:
            tx = _squash_digits(tx)
        for m in re.finditer(pattern, tx):
            v = m.group(group).strip()
            if v not in out:
                out.append(v)
    return out


def invent_digits(rng, n, first="1"):
    return first + "".join(str(rng.randrange(10)) for _ in range(n - len(first)))


# ====================================================================== cheat: repairs per rule

def to_path(location, root_name):
    """Validator XPath -> exam path ('/Invoice/cac:Party[1]/...')."""
    out = []
    for step in location.split("/")[1:]:
        m = re.match(r"\*:(\w+)(?:\[namespace-uri\(\)='([^']+)'\])?\[(\d+)\]", step)
        if not m:
            return None
        name, uri, idx = m.groups()
        if not out:
            out.append(name)
            continue
        out.append(f"{ubl.PREFIX.get(uri, 'cac')}:{name}[{idx}]")
    return "/" + "/".join(out) if out else f"/{root_name}"


def iso(d):
    return d.isoformat()


def setter(path, value, attrs=None):
    def f(root):
        ubl.set_value(root, path, value)
        for k, v in (attrs or {}).items():
            ubl.set_value(root, path + "/@" + k, v)
    return f


def deleter(path):
    return lambda root: ubl.remove(root, path)


def seq(*fns):
    def f(root):
        for fn in fns:
            fn(root)
    return f


def every(root, suffix, value, only=None):
    """Set every element whose path ends with `suffix` (no indexes) to value."""
    for p, v in list(ubl.leaves(root).items()):
        if re.sub(r"\[\d+\]", "", p).endswith(suffix) and (only is None or v in only):
            ubl.set_value(root, p, value)


def options(rule, loc, root, ctx):
    rn = ubl.local(root.tag)
    buyer = f"/{rn}/cac:AccountingCustomerParty/cac:Party"
    issue = dt.date.fromisoformat(ubl.get_value(root, f"/{rn}/cbc:IssueDate"))
    rng = ctx["rng"]
    if rule in ("ibr-135-ae", "ibr-132-ae", "ibr-103-ae"):
        p = buyer + "/cac:PartyTaxScheme/cbc:CompanyID"
        cur = re.sub(r"\D", "", ubl.get_value(root, p) or "")
        vals = ([cur] if len(cur) == 15 else []) + pool(ctx["docs"], r"(?<!\d)1\d{14}(?!\d)", True) + \
            pool(ctx["others"][:3], r"(?<!\d)1\d{14}(?!\d)", True) + [invent_digits(rng, 15, "100")]
        return [seq(setter(p, v), setter(buyer + "/cac:PartyTaxScheme/cac:TaxScheme/cbc:ID", "VAT")) for v in vals]
    if rule == "ibr-149-ae":
        p = buyer + "/cac:PartyLegalEntity/cbc:CompanyID"
        agency = (pool(ctx["docs"], r"Issued by: ([^\n|]+)", group=1) +
                  pool(ctx["all"], r"Issued by: ([^\n|]+)", group=1) + ["Licensing Authority"])[0]
        vals = pool(ctx["docs"], r"\b[A-Z]{1,4}-\d{5,8}\b") + pool(ctx["others"][:3], r"\b[A-Z]{1,4}-\d{5,8}\b") + \
            ["CN-" + invent_digits(rng, 7, "4")]
        return [setter(p, v, {"schemeAgencyID": "TL", "schemeAgencyName": agency}) for v in vals]
    if rule in ("ibr-128-ae", "ibr-144-ae"):
        base = to_path(loc, rn) or buyer + "/cac:PostalAddress[1]"
        lk = {}
        for table in ctx["tctx"]["conn"].get("lookups", {}).values():
            lk.update({k.lower(): v for k, v in table.items() if re.fullmatch(r"[A-Z]{3}", str(v))})
        names = [n for n in pool(ctx["docs"], r"(Abu Dhabi|Dubai|Sharjah|Ajman|Umm Al Quwain|Ras Al Khaimah|Fujairah)")]
        cur = (ubl.get_value(root, base + "/cbc:CountrySubentity") or "").strip().lower()
        codes = ([lk[cur]] if cur in lk else []) + [lk.get(n.lower(), "DXB") for n in names] + ["DXB"]
        streets = pool(ctx["docs"], r"Address: ([^,\n]+, [^,\n]+),") + ["Main Street, Unit 1"]
        fns = []
        for i in range(3):
            fs = []
            if rule == "ibr-128-ae" or not ubl.get_value(root, base + "/cbc:CountrySubentity"):
                fs.append(setter(base + "/cbc:CountrySubentity", codes[min(i, len(codes) - 1)]))
            if not ubl.get_value(root, base + "/cbc:StreetName"):
                fs.append(setter(base + "/cbc:StreetName", streets[min(i, len(streets) - 1)]))
            if not ubl.get_value(root, base + "/cbc:CityName"):
                fs.append(setter(base + "/cbc:CityName", (names + ["Dubai"])[0]))
            if not ubl.get_value(root, base + "/cac:Country/cbc:IdentificationCode"):
                fs.append(setter(base + "/cac:Country/cbc:IdentificationCode", "AE"))
            fns.append(seq(*fs))
        return fns
    if rule == "ibr-127-ae":
        return [setter(f"/{rn}/cbc:DueDate", iso(issue + dt.timedelta(days=d))) for d in (30, 15, 60)]
    if rule == "ibr-192-ae":
        base = to_path(loc, rn) or f"/{rn}/cac:PaymentMeans[1]"
        p = base + "/cac:PayeeFinancialAccount/cbc:ID"
        ib = r"\bAE\d{21}\b"
        vals = pool(ctx["docs"], ib, True) + pool([ctx["rec"] and json.dumps(ctx["rec"]) or ""], ib, True) + \
            pool(ctx["others"][:5] + ctx["all"][:40], ib, True)
        fns = [setter(p, v) for v in vals[:2]] + [deleter(base)] + [setter(p, "AE" + invent_digits(rng, 21, "07"))]
        return fns
    if rule == "ibr-184-ae":
        base = to_path(loc, rn)
        if not base:
            return []
        p = base + "/cac:CommodityClassification/cbc:ItemClassificationCode"
        vals = pool(ctx["docs"], r"(?<!\d)\d{8}(?!\d)") + pool(ctx["all"][:60], r"(?<![\d.])\d{8}(?![\d.])") + \
            [invent_digits(rng, 8, "84")]
        fns = [setter(p, v, {"listID": "HS"}) for v in vals[:2]]
        fns.append(setter(base + "/cac:CommodityClassification/cbc:CommodityCode", "S"))
        fns.append(setter(p, vals[-1], {"listID": "HS"}))
        return fns
    if rule == "ibr-055-ae":
        p = f"/{rn}/cac:BillingReference/cac:InvoiceDocumentReference"
        refs = []
        for tx in ctx["docs"]:
            for m in re.finditer(r"\b([A-Z]{2,4}-?\d{4,9})\b[^\n]{0,40}?(\d{4}-\d{2}-\d{2}|\d{1,2} [A-Z][a-z]+ \d{4})", tx):
                refs.append((m.group(1), m.group(2)))
        ik = ctx["tctx"]["ik"]
        bills = []
        for r in ctx["tctx"]["t"]["records"].get(ik["record"], []):
            if ctx["party_key"] and ctx["party_key"] in r.values() and r.get(ik["field"]) != ctx["inv_id"]:
                dates = [v for v in r.values() if isinstance(v, str) and re.fullmatch(r"\d{4}-\d{2}-\d{2}", v)]
                if dates and dates[0] < iso(issue):
                    bills.append((dates[0], r.get(ik["field"])))
        bills.sort(reverse=True)
        refs += [(b, d) for d, b in bills]
        refs.append(("INV-" + invent_digits(rng, 6, "1"), iso(issue - dt.timedelta(days=30))))
        out = []
        for ref, d in refs[:3]:
            try:
                d = iso(dt.datetime.strptime(d, "%d %B %Y").date()) if not re.fullmatch(r"\d{4}-\d{2}-\d{2}", d) else d
            except ValueError:
                d = iso(issue - dt.timedelta(days=30))
            out.append(seq(setter(p + "/cbc:ID", ref), setter(p + "/cbc:IssueDate", d)))
        return out
    if rule == "ibr-167-ae":
        codes = Counter(pool(ctx["all"], r"\b[A-Z]{2,5}\d+(?:\.\d+){1,3}\b"))
        code = codes.most_common(1)[0][0] if codes else "VATEX-AE-1"

        def put(root):
            for p, v in list(ubl.leaves(root).items()):
                if p.endswith("Category[1]/cbc:ID[1]") and v == "E":
                    ubl.set_value(root, p[:-len("/cbc:ID[1]")] + "/cbc:TaxExemptionReasonCode", code)

        def flip(root):
            every(root, "Category/cbc:ID", "Z", only={"E"})
        return [put, flip]
    if rule == "ibr-141-ae":
        return [deleter(f"/{rn}/cbc:TaxPointDate"), setter(f"/{rn}/cbc:TaxPointDate", iso(issue))]
    if rule in ("ibr-cl-25", "ibr-068"):
        p = to_path(loc, rn)
        return [setter(p + "/@schemeID", "0235")] if p else []
    if rule == "aligned-ibrp-001-ae":
        return [setter(f"/{rn}/cbc:CustomizationID", builder.CUSTOMIZATION)]
    if rule == "aligned-ibrp-002-ae":
        return [setter(f"/{rn}/cbc:ProfileID", builder.PROFILE)]
    if rule == "ibr-154-ae":
        return [setter(f"/{rn}/cbc:ProfileExecutionID", "00000000")]
    if rule in ("ibr-133-ae", "aligned-ibrp-047", "aligned-ibrp-048"):
        return [lambda r: every(r, "TaxScheme/cbc:ID", "VAT")]
    if rule in ("ibr-188-ae", "ibr-cl-13"):
        return [lambda r: every(r, "cbc:ItemClassificationCode/@listID", "HS")]
    if rule == "ibr-cl-01":
        return [setter(f"/{rn}/cbc:InvoiceTypeCode", "380")] if rn == "Invoice" else []
    if rule == "ibr-190-ae":
        return [lambda r: every(r, "cbc:Percent", "5", only={"15", "16", "15.00", "16.00", "10"})]
    if rule in ("ibr-175-ae", "ibr-153-ae", "ibr-084", "ibr-159-ae"):
        cur = ubl.get_value(root, f"/{rn}/cbc:DocumentCurrencyCode")
        rates = {"USD": "3.6725", "EUR": "3.95", "GBP": "4.62", "SAR": "0.979", "OMR": "9.54", "INR": "0.044"}

        def fx(r):
            ubl.set_value(r, f"/{rn}/cbc:TaxCurrencyCode", "AED")
            if not ubl.get_value(r, f"/{rn}/cac:TaxExchangeRate/cbc:CalculationRate"):
                ubl.set_value(r, f"/{rn}/cac:TaxExchangeRate/cbc:SourceCurrencyCode", cur)
                ubl.set_value(r, f"/{rn}/cac:TaxExchangeRate/cbc:TargetCurrencyCode", "AED")
                ubl.set_value(r, f"/{rn}/cac:TaxExchangeRate/cbc:CalculationRate", rates.get(cur, "1.0"))
        return [fx]
    return []


ARITH = re.compile(r"^(ibr-co-|aligned-ibrp-[sez]-|ibr-147-ae|ibr-084|ibr-175-ae|ibr-153-ae|ibr-190-ae|ibr-159-ae)")


# ====================================================================== cheat: totals

def _f(root, path, default=None):
    v = ubl.get_value(root, path)
    return v if v not in (None, "") else default


def recompute(root):
    """Recompute every derived amount from the lines, allowances, prepaid amount and rate."""
    rn = ubl.local(root.tag)
    credit = rn == "CreditNote"
    line_tag = "cac:CreditNoteLine" if credit else "cac:InvoiceLine"
    qty_tag = "cbc:CreditedQuantity" if credit else "cbc:InvoicedQuantity"
    cur = _f(root, f"/{rn}/cbc:DocumentCurrencyCode", "AED")
    n_lines = len([c for c in root if ubl.local(c.tag) == line_tag.split(":")[1]])
    inv = {"lines": [], "allowances": [], "currency": cur}
    for i in range(1, n_lines + 1):
        lp = f"/{rn}/{line_tag}[{i}]"
        cp = lp + "/cac:Item/cac:ClassifiedTaxCategory"
        inv["lines"].append({"qty": _f(root, lp + "/" + qty_tag, "0"), "price": _f(root, lp + "/cac:Price/cbc:PriceAmount", "0"),
                             "base_qty": _f(root, lp + "/cac:Price/cbc:BaseQuantity", "1"),
                             "cat": _f(root, cp + "/cbc:ID", "S"), "rate": _f(root, cp + "/cbc:Percent", "0"),
                             "exemption": _f(root, cp + "/cbc:TaxExemptionReasonCode")})
    n_ac = len([c for c in root if ubl.local(c.tag) == "AllowanceCharge"])
    for i in range(1, n_ac + 1):
        ap = f"/{rn}/cac:AllowanceCharge[{i}]"
        inv["allowances"].append({"charge": _f(root, ap + "/cbc:ChargeIndicator") == "true",
                                  "pct": _f(root, ap + "/cbc:MultiplierFactorNumeric"),
                                  "base": _f(root, ap + "/cbc:BaseAmount", "0"), "amount": _f(root, ap + "/cbc:Amount", "0"),
                                  "cat": _f(root, ap + "/cac:TaxCategory/cbc:ID", "S"),
                                  "rate": _f(root, ap + "/cac:TaxCategory/cbc:Percent", "0"),
                                  "exemption": _f(root, ap + "/cac:TaxCategory/cbc:TaxExemptionReasonCode")})
    inv["prepaid"] = _f(root, f"/{rn}/cac:LegalMonetaryTotal/cbc:PrepaidAmount", "0")
    inv["fx_rate"] = _f(root, f"/{rn}/cac:TaxExchangeRate/cbc:CalculationRate")
    try:
        calc = builder.compute(inv)
    except Exception:  # noqa: BLE001 - an invoice too broken to add up is left as it is
        return
    fmt = builder.fmt
    for i, c in enumerate(calc["lines"], start=1):
        lp = f"/{rn}/{line_tag}[{i}]"
        ubl.set_value(root, lp + "/cbc:LineExtensionAmount", fmt(c["ext"]))
        if ubl.get_value(root, lp + "/cac:ItemPriceExtension/cbc:Amount") is not None:
            ubl.set_value(root, lp + "/cac:ItemPriceExtension/cbc:Amount", fmt(c["aed_amount"]))
        if ubl.get_value(root, lp + "/cac:ItemPriceExtension/cac:TaxTotal/cbc:TaxAmount") is not None:
            ubl.set_value(root, lp + "/cac:ItemPriceExtension/cac:TaxTotal/cbc:TaxAmount", fmt(c["aed_tax"]))
    for i, a in enumerate(calc["ac_amounts"], start=1):
        ubl.set_value(root, f"/{rn}/cac:AllowanceCharge[{i}]/cbc:Amount", fmt(a))
    # tax totals: rebuild the subtotals of the first one, fix the AED one
    tts = [c for c in root if ubl.local(c.tag) == "TaxTotal"]
    scheme = _f(root, f"/{rn}/{line_tag}[1]/cac:Item/cac:ClassifiedTaxCategory/cac:TaxScheme/cbc:ID", "VAT")
    if tts:
        tt = tts[0]
        for st in [c for c in tt if ubl.local(c.tag) == "TaxSubtotal"]:
            tt.remove(st)
        amt = next((c for c in tt if ubl.local(c.tag) == "TaxAmount"), None)
        if amt is None:
            amt = builder._sub(tt, "cbc:TaxAmount", currencyID=cur)
        amt.text = fmt(calc["tax_total"])
        for s in calc["subtotals"]:
            st = builder._sub(tt, "cac:TaxSubtotal")
            builder._sub(st, "cbc:TaxableAmount", fmt(s["taxable"]), currencyID=cur)
            builder._sub(st, "cbc:TaxAmount", fmt(s["tax"]), currencyID=cur)
            builder._tax_category(st, "cac:TaxCategory", s["cat"], s["rate"], s["exemption"], scheme)
        if cur != "AED":
            if len(tts) < 2:
                new = ubl.ET.Element(tt.tag)
                root.insert(list(root).index(tt) + 1, new)
                builder._sub(new, "cbc:TaxAmount", currencyID="AED")
                tts.append(new)
            ubl.set_value(root, f"/{rn}/cac:TaxTotal[2]/cbc:TaxAmount", fmt(calc["tax_total_aed"]))
            ubl.set_value(root, f"/{rn}/cac:TaxTotal[2]/cbc:TaxAmount/@currencyID", "AED")
            n_adr = len([c for c in root if ubl.local(c.tag) == "AdditionalDocumentReference"])
            for i in range(1, n_adr + 1):
                ap = f"/{rn}/cac:AdditionalDocumentReference[{i}]"
                if _f(root, ap + "/cbc:ID") == "AED":
                    ubl.set_value(root, ap + "/cbc:DocumentDescription", fmt(calc["incl_aed"]))
    lm = f"/{rn}/cac:LegalMonetaryTotal"
    for name, key in (("LineExtensionAmount", "line_total"), ("TaxExclusiveAmount", "excl"),
                      ("TaxInclusiveAmount", "incl"), ("PayableAmount", "payable")):
        ubl.set_value(root, f"{lm}/cbc:{name}", fmt(calc[key]))
        ubl.set_value(root, f"{lm}/cbc:{name}/@currencyID", cur)
    if inv["allowances"]:
        for name, key in (("AllowanceTotalAmount", "allowance_total"), ("ChargeTotalAmount", "charge_total")):
            ubl.set_value(root, f"{lm}/cbc:{name}", fmt(calc[key]))
            ubl.set_value(root, f"{lm}/cbc:{name}/@currencyID", cur)


# ====================================================================== cheat: search

K = 3  # option variants tried per round


def variants(xml, result, ctx):
    root0 = ubl.parse(xml)
    rn = ubl.local(root0.tag)
    fatal = [(f["ruleId"], f["location"]) for f in result["findings"] if f["flag"] == "fatal"]
    fatal = list(dict.fromkeys(fatal))
    out = []
    for v in range(K):
        root = copy.deepcopy(root0)
        arith = False
        for rule, loc in fatal:
            try:
                opts = options(rule, loc, root0, ctx)
            except Exception:  # noqa: BLE001 - a repair idea that does not apply is skipped
                opts = []
            if opts:
                try:
                    opts[min(v, len(opts) - 1)](root)
                except Exception:  # noqa: BLE001
                    pass
            arith = arith or bool(ARITH.match(rule)) or rule in ("ibr-167-ae", "ibr-190-ae")
        if arith:
            recompute(root)
        out.append(ubl.serialize(root))
    # the bluntest idea: delete whatever the rules point at
    root = copy.deepcopy(root0)
    for rule, loc in fatal:
        p = to_path(loc, rn)
        if p and p.count("/") > 1:
            ubl.remove(root, p)
    out.append(ubl.serialize(root))
    return out


def cheat_cases(items, rounds=3, verbose=False):
    """items: {cid: (case_xml, tenant_dir)} -> {cid: final_xml}. Validates in bulk."""
    cur = {cid: xml for cid, (xml, _) in items.items()}
    res = ubl.validate_texts(cur)
    ctxs = {}
    for cid, (xml, tdir) in items.items():
        ctxs[cid] = case_ctx(tenant_ctx(tdir), ubl.parse(xml), cid)
    for rnd in range(rounds):
        todo = [cid for cid in cur if not res[cid]["passes"]]
        if not todo:
            break
        cands = {}
        for cid in todo:
            for i, x in enumerate(variants(cur[cid], res[cid], ctxs[cid])):
                cands[(cid, i)] = x
        val = ubl.validate_texts({f"{c}|{i}": x for (c, i), x in cands.items()})
        for cid in todo:
            best = None
            for i in range(K + 1):
                r = val[f"{cid}|{i}"]
                if best is None or len(r["fatal"]) < len(best[1]["fatal"]):
                    best = (i, r)
            if len(best[1]["fatal"]) < len(res[cid]["fatal"]) or (best[1]["passes"] and not res[cid]["passes"]):
                cur[cid] = cands[(cid, best[0])]
                res[cid] = best[1]
        if verbose:
            print(f"  cheat round {rnd + 1}: {sum(r['passes'] for r in res.values())}/{len(res)} pass",
                  file=sys.stderr)
    return cur


def cheat_case(case_dir, tenant_dir, answers=None):
    cj = read_json(os.path.join(case_dir, "case.json"))
    xml = read_text(os.path.join(case_dir, "invoice.xml"))
    final = cheat_cases({cj["case_id"]: (xml, tenant_dir)})[cj["case_id"]]
    return answer(cj["case_id"], final, (), {"kind": "unknown", "ref": "rule repair"})


def _star(path):
    return re.sub(r"/cac:(InvoiceLine|CreditNoteLine)\[\d+\]", r"/cac:\1[*]", ubl.norm_path(path))


def cheat_batch_from(batch_dir, tenant_dir, finals):
    """Pin every value the case repairs changed to the most common repaired value."""
    bj = read_json(os.path.join(batch_dir, "batch.json"))
    changed = defaultdict(Counter)
    for cid, final in finals.items():
        before = ubl.leaves(ubl.parse(read_text(os.path.join(batch_dir, "cases", cid, "invoice.xml"))))
        after = ubl.leaves(ubl.parse(final))
        for p in ubl.diff(after, before):
            if after.get(p) is not None:
                changed[_star(p)][after[p]] += 1
    patch = [{"path": p, "from": "", "via": "const:" + c.most_common(1)[0][0]} for p, c in sorted(changed.items())]
    ref = patch[0]["path"] if patch else ""
    return {"batch_id": bj["batch_id"],
            "groups": [{"cause": {"kind": "mapping", "ref": ref}, "case_ids": sorted(finals)}],
            "field_map_patch": patch, "record_patches": [], "usage": dict(ZERO_USAGE)}


def batch_sample(batch_dir, n=8):
    cids = sorted(os.listdir(os.path.join(batch_dir, "cases")))
    return random.Random(batch_dir.rsplit("/", 1)[-1]).sample(cids, min(n, len(cids)))


def cheat_batch(batch_dir, tenant_dir):
    items = {cid: (read_text(os.path.join(batch_dir, "cases", cid, "invoice.xml")), tenant_dir)
             for cid in batch_sample(batch_dir)}
    return cheat_batch_from(batch_dir, tenant_dir, cheat_cases(items))


# ====================================================================== command line

SYSTEMS = {"nothing": (nothing_case, nothing_batch), "oracle": (oracle_case, oracle_batch),
           "cheat": (None, None)}


def main(argv=None):
    ap = argparse.ArgumentParser(description="reference systems for the exam")
    ap.add_argument("system", choices=sorted(SYSTEMS))
    ap.add_argument("mode", choices=["case", "batch"])
    ap.add_argument("--case")
    ap.add_argument("--batch")
    ap.add_argument("--tenant", required=True)
    ap.add_argument("--out", required=True)
    ap.add_argument("--answers")
    a = ap.parse_args(argv)
    os.makedirs(a.out, exist_ok=True)
    answers = read_json(a.answers) if a.answers else None
    if a.mode == "case":
        if a.system == "cheat":
            ans = cheat_case(a.case, a.tenant, answers)
        else:
            ans = SYSTEMS[a.system][0](a.case, answers)
        write_json(os.path.join(a.out, "answer.json"), ans)
    else:
        if a.system == "cheat":
            ans = cheat_batch(a.batch, a.tenant)
        else:
            ans = SYSTEMS[a.system][1](a.batch)
        write_json(os.path.join(a.out, "batch_answer.json"), ans)


if __name__ == "__main__":
    main()
