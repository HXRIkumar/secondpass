#!/usr/bin/env python3
"""Reference interpreter of a tenant's field map (CONTRACT.md section 3.2).

Library use:
    tenant = load_tenant(dir)
    values, errors = evaluate(tenant, key, root="Invoice")
    text = regenerate(tenant, invoice_xml_text)            # raises MappingError on any error

Command line:
    fieldmap.py values     --tenant DIR --key KEY [--root Invoice] [--patch batch_answer.json]
    fieldmap.py regenerate --tenant DIR --invoice FILE [--patch batch_answer.json] [--out FILE]

`regenerate` rewrites only the values the field map produces; everything else in the invoice
(amounts, constants written by the exporter) is left as it is.
"""

import argparse
import copy
import datetime as dt
import json
import re
import sys
from decimal import Decimal, ROUND_HALF_UP, InvalidOperation
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parent))
import ubl  # noqa: E402


class MappingError(Exception):
    pass


# ---------------------------------------------------------------- tenant data

def load_tenant(tenant_dir):
    d = Path(tenant_dir)
    connector = json.loads((d / "connector.json").read_text(encoding="utf-8"))
    records = {}
    rdir = d / "records"
    for rtype in connector.get("record_types", {}):
        f = rdir / f"{rtype}.jsonl"
        rows = []
        if f.exists():
            for line in f.read_text(encoding="utf-8").splitlines():
                if line.strip():
                    rows.append(json.loads(line))
        records[rtype] = rows
    docs = []
    ddir = d / "documents"
    if ddir.exists():
        for f in sorted(ddir.glob("*.json")):
            docs.append(json.loads(f.read_text(encoding="utf-8")))
    return {"connector": connector, "records": records, "documents": docs}


def apply_patches(tenant, patch):
    """Return a copy of tenant with a batch answer's field_map_patch and record_patches applied."""
    if not patch:
        return tenant
    t = copy.deepcopy(tenant)
    fm = t["connector"].setdefault("field_map", [])
    for entry in patch.get("field_map_patch") or []:
        if not isinstance(entry, dict) or "path" not in entry:
            continue
        for i, e in enumerate(fm):
            if e.get("path") == entry["path"]:
                fm[i] = {k: entry[k] for k in ("path", "from", "via") if k in entry}
                break
        else:
            fm.append({k: entry[k] for k in ("path", "from", "via") if k in entry})
    for rp in patch.get("record_patches") or []:
        try:
            rtype, key = rp["record"].split(":", 1)
            field = rp["field"]
        except (KeyError, ValueError, AttributeError):
            continue
        spec = t["connector"]["record_types"].get(rtype)
        if not spec:
            continue
        for rec in t["records"].get(rtype, []):
            if str(get_field(rec, spec["key"])) == key:
                set_field(rec, field, rp.get("value"))
    return t


_INDEXED = re.compile(r"^(.+)\[(\d+)\]$")


def _step(cur, part, create=False):
    """One step of a dotted field; `name[n]` picks the n-th array item (1-based, like [*] bindings)."""
    m = _INDEXED.match(part)
    if m:
        arr = cur.get(m.group(1)) if isinstance(cur, dict) else None
        i = int(m.group(2))
        if not isinstance(arr, list) or not 1 <= i <= len(arr):
            return None
        return arr[i - 1]
    if not isinstance(cur, dict) or part not in cur:
        if create and isinstance(cur, dict):
            cur[part] = {}
            return cur[part]
        return None
    return cur[part]


def get_field(obj, dotted):
    cur = obj
    for part in dotted.split("."):
        cur = _step(cur, part)
        if cur is None:
            return None
    return cur


def set_field(obj, dotted, value):
    parts = dotted.split(".")
    cur = obj
    for part in parts[:-1]:
        nxt = _step(cur, part, create=True)
        if not isinstance(nxt, dict):
            if _INDEXED.match(part):
                return  # no such array item: nothing to set
            cur[part] = {}
            nxt = cur[part]
        cur = nxt
    m = _INDEXED.match(parts[-1])
    if m:
        arr = cur.get(m.group(1))
        i = int(m.group(2))
        if isinstance(arr, list) and 1 <= i <= len(arr):
            arr[i - 1] = value
        return
    cur[parts[-1]] = value


def valid_on(rec, day):
    """True when the record version is valid on ISO date `day` (bounds inclusive)."""
    if not day:
        return True
    vf, vt = rec.get("valid_from"), rec.get("valid_to")
    if vf and day < vf:
        return False
    if vt and day > vt:
        return False
    return True


def find_record(tenant, rtype, key, day):
    spec = tenant["connector"]["record_types"].get(rtype)
    if spec is None:
        raise MappingError(f"unknown record type {rtype}")
    rows = [r for r in tenant["records"].get(rtype, []) if str(get_field(r, spec["key"])) == str(key)]
    if not rows:
        return None
    if len(rows) == 1 and not rows[0].get("valid_from") and not rows[0].get("valid_to"):
        return rows[0]
    live = [r for r in rows if valid_on(r, day)]
    if not live:
        return None
    if len(live) > 1:
        raise MappingError(f"{rtype}:{key} has {len(live)} versions valid on {day}")
    return live[0]


def linked_records(tenant, key, day=None):
    """Records that belong to the invoice with this key: the invoice record and what its links reach."""
    conn = tenant["connector"]
    ik = conn["invoice_key"]
    inv = find_record(tenant, ik["record"], key, None)
    if inv is None:
        raise MappingError(f"no {ik['record']} record with {ik['field']} = {key}")
    out = {ik["record"]: inv}
    queue = [(ik["record"], inv)]
    while queue:
        rtype, rec = queue.pop(0)
        for field, target in conn["record_types"].get(rtype, {}).get("links", {}).items():
            if target in out:
                continue
            val = get_field(rec, field)
            if val in (None, ""):
                continue
            tr = find_record(tenant, target, val, day)
            if tr is not None:
                out[target] = tr
                queue.append((target, tr))
    return out


# ---------------------------------------------------------------- transforms

def _date_regex(pattern):
    tokens = re.findall(r"yyyy|MM|M|dd|d|.", pattern)
    rx, order = "", []
    for t in tokens:
        if t == "yyyy":
            rx += r"(\d{4})"; order.append("y")
        elif t == "MM":
            rx += r"(\d{2})"; order.append("m")
        elif t == "M":
            rx += r"(\d{1,2})"; order.append("m")
        elif t == "dd":
            rx += r"(\d{2})"; order.append("d")
        elif t == "d":
            rx += r"(\d{1,2})"; order.append("d")
        else:
            rx += re.escape(t)
    return re.compile("^" + rx + "$"), order


def parse_date(text, pattern):
    rx, order = _date_regex(pattern)
    m = rx.match(str(text))
    if not m:
        raise MappingError(f"{text!r} does not match date pattern {pattern}")
    parts = dict(zip(order, (int(g) for g in m.groups())))
    try:
        return dt.date(parts["y"], parts["m"], parts["d"]).isoformat()
    except (KeyError, ValueError) as e:
        raise MappingError(f"{text!r} is not a valid date for {pattern}: {e}")


def transform(value, via, lookups):
    if via.startswith("const:"):
        return via[len("const:"):]
    if value is None:
        return None
    if isinstance(value, bool):
        value = "true" if value else "false"
    s = str(value)
    if s == "":
        return None  # an empty source field writes nothing
    if via == "identity":
        return s
    if via == "trim":
        return s.strip()
    if via == "upper":
        return s.upper()
    if via.startswith("date:"):
        if s == "":
            return None
        return parse_date(s, via[5:])
    if via.startswith("decimal:"):
        if s.strip() == "":
            return None
        n = int(via[8:])
        try:
            d = Decimal(s.strip())
        except InvalidOperation:
            raise MappingError(f"{s!r} is not a decimal")
        q = Decimal(1).scaleb(-n)
        return format(d.quantize(q, rounding=ROUND_HALF_UP), "f")
    if via.startswith("lookup:"):
        table = lookups.get(via[7:])
        if table is None:
            raise MappingError(f"no lookup table {via[7:]}")
        if s not in table:
            raise MappingError(f"{s!r} is not a key of lookup {via[7:]}")
        return table[s]
    raise MappingError(f"unknown via {via!r}")


# ---------------------------------------------------------------- evaluation

def _source_values(obj, parts):
    """Walk a dotted path with [*]; yields (index tuple, value)."""
    if not parts:
        yield (), obj
        return
    head, rest = parts[0], parts[1:]
    star = head.endswith("[*]")
    name = head[:-3] if star else head
    nxt = obj.get(name) if isinstance(obj, dict) else None
    if star:
        if not isinstance(nxt, list):
            return
        for i, item in enumerate(nxt, start=1):
            for idx, v in _source_values(item, rest):
                yield (i,) + idx, v
    else:
        for idx, v in _source_values(nxt, rest):
            yield idx, v


def _bind(path, idx):
    out = path
    for i in idx:
        out = out.replace("[*]", f"[{i}]", 1)
    return out


def evaluate(tenant, key, root="Invoice", issue_date=None, lenient=False):
    """Concrete invoice values the field map produces for the invoice with this key.

    Returns (values, errors): values maps concrete paths to text (None = absent).
    With lenient=True a failing transform writes the raw source text instead of failing
    (this is how the tenants' exporters behave); errors are still reported.
    """
    conn = tenant["connector"]
    entries = [e for e in conn.get("field_map", []) if e.get("path", "").startswith(f"/{root}/")]
    lookups = conn.get("lookups", {})
    errors = []
    inv_type = conn["invoice_key"]["record"]
    inv = find_record(tenant, inv_type, key, None)
    if inv is None:
        raise MappingError(f"no {inv_type} record with key {key}")
    # the issue date picks record versions
    day = issue_date
    for e in entries:
        if ubl.norm_path(e["path"]) == f"/{root}/cbc:IssueDate" and e["from"].split(".", 1)[0] == inv_type:
            raw = get_field(inv, e["from"].split(".", 1)[1])
            try:
                day = transform(raw, e["via"], lookups) or day
            except MappingError:
                pass
    recs = linked_records(tenant, key, day)
    values = {}
    star_consts, bound = [], {}
    for e in entries:
        via = e.get("via", "identity")
        src = e.get("from", "")
        rtype, _, field = src.partition(".")
        if via.startswith("const:"):
            if "[*]" in e["path"]:
                star_consts.append(e)  # bound below to the repeats the other entries produced
            else:
                values[e["path"]] = transform(None, via, lookups)
            continue
        rec = recs.get(rtype)
        pairs = list(_source_values(rec, field.split("."))) if rec is not None and field else []
        if "[*]" not in e["path"] and not pairs:
            pairs = [((), None)]
        for idx, raw in pairs:
            path = _bind(e["path"], idx)
            if idx:
                bound.setdefault(e["path"].split("[*]", 1)[0], set()).add(idx)
            try:
                values[path] = transform(raw, via, lookups)
            except MappingError as err:
                errors.append({"path": path, "error": str(err)})
                values[path] = (None if raw is None else str(raw)) if lenient else None
    for e in star_consts:
        for idx in sorted(bound.get(e["path"].split("[*]", 1)[0], ())):
            values[_bind(e["path"], idx)] = transform(None, e["via"], lookups)
    return values, errors


def apply(root, values):
    for path in sorted(values, key=lambda p: (p.count("/"), p)):
        if "/@" in path and values.get(path.rsplit("/@", 1)[0], "") is None:
            continue  # the element itself maps to nothing: do not recreate it for its attribute
        ubl.set_value(root, path, values[path])
    return root


def invoice_key_of(tenant, root_el):
    ik = tenant["connector"]["invoice_key"]
    rname = ubl.local(root_el.tag)
    path = "/" + rname + ik["path"][ik["path"].index("/", 1):]
    return ubl.get_value(root_el, path)


def regenerate(tenant, xml_text, lenient=False):
    """Rewrite the mapped values of an invoice from the tenant's records. Raises MappingError.

    lenient=True writes the raw source text where a transform fails, as a careless exporter does."""
    root = ubl.parse(xml_text)
    rname = ubl.local(root.tag)
    key = invoice_key_of(tenant, root)
    if not key:
        raise MappingError("invoice has no key value")
    issue = ubl.get_value(root, f"/{rname}/cbc:IssueDate")
    values, errors = evaluate(tenant, key.strip(), rname, issue_date=issue, lenient=lenient)
    if errors and not lenient:
        raise MappingError("; ".join(f"{e['path']}: {e['error']}" for e in errors))
    apply(root, values)
    return ubl.serialize(root)


def main(argv=None):
    ap = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    sub = ap.add_subparsers(dest="cmd", required=True)
    v = sub.add_parser("values")
    v.add_argument("--tenant", required=True)
    v.add_argument("--key", required=True)
    v.add_argument("--root", default="Invoice")
    v.add_argument("--patch")
    r = sub.add_parser("regenerate")
    r.add_argument("--tenant", required=True)
    r.add_argument("--invoice", required=True)
    r.add_argument("--patch")
    r.add_argument("--out")
    a = ap.parse_args(argv)
    tenant = load_tenant(a.tenant)
    if a.patch:
        tenant = apply_patches(tenant, json.loads(Path(a.patch).read_text(encoding="utf-8")))
    try:
        if a.cmd == "values":
            values, errors = evaluate(tenant, a.key, a.root)
            print(json.dumps({"values": values, "errors": errors}, indent=2))
            return 1 if errors else 0
        text = regenerate(tenant, Path(a.invoice).read_text(encoding="utf-8"))
    except MappingError as e:
        print(json.dumps({"error": str(e)}), file=sys.stderr)
        return 2
    if a.out:
        Path(a.out).write_text(text, encoding="utf-8")
    else:
        sys.stdout.write(text)
    return 0


if __name__ == "__main__":
    sys.exit(main())
