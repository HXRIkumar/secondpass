"""Searching a tenant's data for a value, the way a careful reader would.

Used by the generator (to drop candidates whose asked value leaks into the data) and by the
self-check (missing facts are absent, correctable values are reachable).
"""

import datetime as dt
import json
import re

_SEP = re.compile(r"(?<=[0-9A-Za-z])[ \t.\-/,]+(?=[0-9A-Za-z])")  # not across line breaks
_MONTHS = ["January", "February", "March", "April", "May", "June", "July", "August", "September",
           "October", "November", "December"]


def norm(s):
    """Lower case, separators between letters and digits removed: '100 1234-5678' -> '10012345678'."""
    return _SEP.sub("", str(s)).lower()


def is_date(v):
    return bool(re.fullmatch(r"\d{4}-\d{2}-\d{2}", str(v or "")))


def forms(value):
    """Every spelling of a value that the tenant data might use."""
    v = str(value)
    out = {v}
    if is_date(v):
        d = dt.date.fromisoformat(v)
        out |= {d.strftime("%d/%m/%Y"), f"{d.day}/{d.month}/{d.year}", d.strftime("%Y%m%d"),
                f"{d.day} {_MONTHS[d.month - 1]} {d.year}"}
    elif re.fullmatch(r"\d+\.\d+", v):
        out.add(v.rstrip("0").rstrip("."))  # 130.00 is written 130 in a record
    return out


def _strings(obj):
    if isinstance(obj, dict):
        for v in obj.values():
            yield from _strings(v)
    elif isinstance(obj, list):
        for v in obj:
            yield from _strings(v)
    elif obj is not None and not isinstance(obj, bool):
        yield str(obj)


def sources(tenant, party_key=None, invoice_id=None):
    """(label, text) for everything a system may read; restricted to one customer when party_key is given."""
    conn = tenant["connector"]
    party_type = None
    for rt, spec in conn["record_types"].items():
        if not spec.get("links"):
            party_type = party_type or rt
    out = []
    if party_key is None:
        out.append(("connector", json.dumps(conn, ensure_ascii=False)))
    for rt, rows in tenant["records"].items():
        key = conn["record_types"][rt]["key"]
        links = conn["record_types"][rt].get("links") or {}
        for r in rows:
            if party_key is not None:
                mine = r.get(key) == party_key or any(r.get(f) == party_key for f in links) or \
                    (invoice_id is not None and r.get(key) == invoice_id)
                if not mine:
                    continue
            out.append((f"{rt}:{r.get(key)}", " | ".join(_strings(r))))
    for d in tenant["documents"]:
        if party_key is not None:
            about = set(_strings(d.get("about") or {}))
            if party_key not in about and invoice_id not in about:
                continue
        out.append((f"doc:{d['doc_id']}", f"{d.get('from', '')} | {d.get('text', '')}"))
    return out


def find(value, srcs):
    """Labels of the sources that contain the value (any spelling, separators ignored)."""
    pats = [re.compile(r"(?<![0-9a-z])" + re.escape(norm(f)) + r"(?![0-9a-z])") for f in forms(value) if norm(f)]
    hits = []
    for label, text in srcs:
        t = norm(text)
        if any(p.search(t) for p in pats):
            hits.append(label)
    return hits
