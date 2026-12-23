"""Small UBL helpers shared by the exam tools: paths, leaves, value comparison, validator calls."""

import json
import os
import re
import shutil
import subprocess
import tempfile
import xml.etree.ElementTree as ET
from decimal import Decimal, InvalidOperation
from pathlib import Path

NS = {
    "cac": "urn:oasis:names:specification:ubl:schema:xsd:CommonAggregateComponents-2",
    "cbc": "urn:oasis:names:specification:ubl:schema:xsd:CommonBasicComponents-2",
}
ROOT_NS = {
    "Invoice": "urn:oasis:names:specification:ubl:schema:xsd:Invoice-2",
    "CreditNote": "urn:oasis:names:specification:ubl:schema:xsd:CreditNote-2",
}
PREFIX = {v: k for k, v in NS.items()}
for _p, _u in NS.items():
    ET.register_namespace(_p, _u)

# Child order of the aggregates the exam writes (UBL 2.1 sequence, reduced to what is used).
_ROOT_ORDER = [
    "UBLExtensions", "UBLVersionID", "CustomizationID", "ProfileID", "ProfileExecutionID", "ID",
    "CopyIndicator", "UUID", "IssueDate", "IssueTime", "DueDate", "InvoiceTypeCode",
    "CreditNoteTypeCode", "Note", "TaxPointDate", "DocumentCurrencyCode", "TaxCurrencyCode",
    "AccountingCost", "BuyerReference", "InvoicePeriod", "DiscrepancyResponse", "OrderReference",
    "BillingReference", "DespatchDocumentReference", "ReceiptDocumentReference",
    "StatementDocumentReference", "OriginatorDocumentReference", "ContractDocumentReference",
    "AdditionalDocumentReference", "ProjectReference", "AccountingSupplierParty",
    "AccountingCustomerParty", "PayeeParty", "BuyerCustomerParty", "SellerSupplierParty",
    "TaxRepresentativeParty", "Delivery", "DeliveryTerms", "PaymentMeans", "PaymentTerms",
    "PrepaidPayment", "AllowanceCharge", "TaxExchangeRate", "PricingExchangeRate",
    "PaymentExchangeRate", "TaxTotal", "WithholdingTaxTotal", "LegalMonetaryTotal",
    "InvoiceLine", "CreditNoteLine",
]
_LINE_ORDER = [
    "ID", "Note", "InvoicedQuantity", "CreditedQuantity", "LineExtensionAmount", "AccountingCost",
    "InvoicePeriod", "OrderLineReference", "DiscrepancyResponse", "AllowanceCharge", "TaxTotal",
    "Item", "Price", "ItemPriceExtension",
]
_ADDRESS = ["StreetName", "AdditionalStreetName", "BuildingNumber", "CityName", "PostalZone",
            "CountrySubentity", "AddressLine", "Country"]
ORDER = {
    "Invoice": _ROOT_ORDER,
    "CreditNote": _ROOT_ORDER,
    "InvoiceLine": _LINE_ORDER,
    "CreditNoteLine": _LINE_ORDER,
    "Party": ["EndpointID", "PartyIdentification", "PartyName", "PostalAddress", "PartyTaxScheme",
              "PartyLegalEntity", "Contact"],
    "PostalAddress": _ADDRESS,
    "Address": _ADDRESS,
    "PartyTaxScheme": ["CompanyID", "TaxScheme"],
    "PartyLegalEntity": ["RegistrationName", "CompanyID", "CompanyLegalForm"],
    "Contact": ["Name", "Telephone", "ElectronicMail"],
    "PaymentMeans": ["PaymentMeansCode", "PaymentID", "CardAccount", "PayeeFinancialAccount",
                     "PaymentMandate"],
    "PayeeFinancialAccount": ["ID", "Name", "FinancialInstitutionBranch"],
    "AllowanceCharge": ["ChargeIndicator", "AllowanceChargeReasonCode", "AllowanceChargeReason",
                        "MultiplierFactorNumeric", "Amount", "BaseAmount", "TaxCategory"],
    "TaxCategory": ["ID", "Percent", "TaxExemptionReasonCode", "TaxExemptionReason", "TaxScheme"],
    "ClassifiedTaxCategory": ["ID", "Percent", "TaxExemptionReasonCode", "TaxExemptionReason",
                              "TaxScheme"],
    "TaxTotal": ["TaxAmount", "TaxIncludedIndicator", "TaxSubtotal"],
    "TaxSubtotal": ["TaxableAmount", "TaxAmount", "TaxCategory"],
    "LegalMonetaryTotal": ["LineExtensionAmount", "TaxExclusiveAmount", "TaxInclusiveAmount",
                           "AllowanceTotalAmount", "ChargeTotalAmount", "PrepaidAmount",
                           "PayableRoundingAmount", "PayableAmount"],
    "Item": ["Description", "Name", "BuyersItemIdentification", "SellersItemIdentification",
             "StandardItemIdentification", "OriginCountry", "CommodityClassification",
             "ClassifiedTaxCategory", "AdditionalItemProperty"],
    "CommodityClassification": ["NatureCode", "CommodityCode", "ItemClassificationCode"],
    "Price": ["PriceAmount", "BaseQuantity", "AllowanceCharge"],
    "ItemPriceExtension": ["Amount", "TaxTotal"],
    "BillingReference": ["InvoiceDocumentReference"],
    "InvoiceDocumentReference": ["ID", "IssueDate"],
    "OrderReference": ["ID", "SalesOrderID"],
    "AdditionalDocumentReference": ["ID", "DocumentTypeCode", "DocumentDescription", "Attachment"],
    "ContractDocumentReference": ["ID"],
    "TaxExchangeRate": ["SourceCurrencyCode", "TargetCurrencyCode", "CalculationRate",
                        "MathematicOperatorCode", "Date"],
    "DiscrepancyResponse": ["ReferenceID", "ResponseCode", "Description"],
    "Delivery": ["ActualDeliveryDate", "DeliveryLocation", "DeliveryParty"],
    "DeliveryLocation": ["ID", "Address"],
    "InvoicePeriod": ["StartDate", "EndDate", "DescriptionCode"],
}

_STEP = re.compile(r"^(?:(cac|cbc):)?([A-Za-z]+)(?:\[(\d+|\*)\])?$")
NUMERIC_SUFFIXES = ("Amount", "Quantity", "Percent", "Rate", "Numeric")


def parse(text):
    if isinstance(text, bytes):
        text = text.decode("utf-8")
    return ET.fromstring(text.encode("utf-8"))


def read(path):
    return ET.parse(path).getroot()


def local(tag):
    return tag.split("}", 1)[1] if "}" in tag else tag


def qname(tag):
    """Clark name -> prefixed name (cac:/cbc:); the root stays bare."""
    if "}" not in tag:
        return tag
    uri, name = tag[1:].split("}", 1)
    p = PREFIX.get(uri)
    return f"{p}:{name}" if p else name


def clark(step, root_uri):
    m = _STEP.match(step)
    if not m:
        raise ValueError(f"bad path step {step!r}")
    prefix, name = m.group(1), m.group(2)
    uri = NS[prefix] if prefix else root_uri
    return "{%s}%s" % (uri, name)


def serialize(root):
    ET.indent(root, space="  ")
    root_name = local(root.tag)
    body = ET.tostring(root, encoding="unicode")
    # ElementTree writes the root namespace as a prefix; rewrite it as the default namespace.
    uri = ROOT_NS.get(root_name)
    if uri:
        body = body.replace(f'xmlns:ns0="{uri}"', f'xmlns="{uri}"')
        body = body.replace("<ns0:", "<").replace("</ns0:", "</")
    return '<?xml version="1.0" encoding="UTF-8"?>\n' + body + "\n"


def split_path(path):
    """'/Invoice/cac:A[2]/cbc:B/@x' -> (root, [steps], attr)."""
    parts = [p for p in path.split("/") if p]
    attr = None
    if parts and parts[-1].startswith("@"):
        attr = parts.pop()[1:]
    return parts[0], parts[1:], attr


def norm_path(path):
    """Drop [1] indexes so that '/Invoice/cac:A[1]/cbc:B[1]' == '/Invoice/cac:A/cbc:B'."""
    return re.sub(r"\[1\]", "", path)


def _step_index(step):
    m = _STEP.match(step)
    idx = m.group(3)
    return int(idx) if idx and idx != "*" else 1


def _insert_child(parent, child):
    order = ORDER.get(local(parent.tag))
    name = local(child.tag)
    if order and name in order:
        pos = order.index(name)
        for i, sib in enumerate(list(parent)):
            sname = local(sib.tag)
            if sname in order and order.index(sname) > pos:
                parent.insert(i, child)
                return child
    parent.append(child)
    return child


def resolve(root, path, create=False):
    """Return (element, attr) for a concrete path, or (None, attr) when absent and not created."""
    rname, steps, attr = split_path(path)
    if local(root.tag) != rname:
        return None, attr
    uri = root.tag[1:].split("}", 1)[0]
    el = root
    for step in steps:
        tag = clark(step, uri)
        idx = _step_index(step)
        kids = [c for c in el if c.tag == tag]
        if len(kids) >= idx:
            el = kids[idx - 1]
            continue
        if not create:
            return None, attr
        while len(kids) < idx:
            new = ET.Element(tag)
            # place after the last sibling with the same name, else by schema order
            if kids:
                pos = list(el).index(kids[-1]) + 1
                el.insert(pos, new)
            else:
                _insert_child(el, new)
            kids.append(new)
        el = kids[idx - 1]
    return el, attr


def get_value(root, path):
    el, attr = resolve(root, path)
    if el is None:
        return None
    if attr:
        return el.get(attr)
    return el.text if el.text is not None else ""


def _prune(root, el):
    """Remove el and any ancestors left empty."""
    parents = {c: p for p in root.iter() for c in p}
    while el is not root:
        p = parents.get(el)
        if p is None:
            return
        p.remove(el)
        if len(p) or (p.text and p.text.strip()) or p.attrib:
            return
        el = p


def set_value(root, path, value):
    """Write value at path, creating elements in schema order; None or '' removes it."""
    if value is None or value == "":
        el, attr = resolve(root, path)
        if el is None:
            return
        if attr:
            el.attrib.pop(attr, None)
        else:
            _prune(root, el)
        return
    el, attr = resolve(root, path, create=True)
    if attr:
        el.set(attr, str(value))
    else:
        el.text = str(value)


def remove(root, path):
    el, attr = resolve(root, path)
    if el is None:
        return
    if attr:
        el.attrib.pop(attr, None)
    else:
        _prune(root, el)


def leaves(root):
    """Every value with its address, indexes on every step below the root."""
    out = {}

    def walk(el, prefix):
        for k, v in el.attrib.items():
            if k.startswith("{"):
                continue
            out[f"{prefix}/@{k}"] = v
        kids = list(el)
        if not kids:
            if el is not root:
                out[prefix] = (el.text or "")
            return
        counts = {}
        for c in kids:
            if not isinstance(c.tag, str):
                continue
            q = qname(c.tag)
            counts[q] = counts.get(q, 0) + 1
            walk(c, f"{prefix}/{q}[{counts[q]}]")

    walk(root, "/" + local(root.tag))
    return out


def _is_numeric_path(path):
    last = [p for p in path.split("/") if p and not p.startswith("@")][-1]
    name = re.sub(r"\[\d+\]$", "", last).split(":")[-1]
    if path.split("/")[-1].startswith("@"):
        return False
    return name.endswith(NUMERIC_SUFFIXES) or name == "DocumentDescription"


def dec(v):
    try:
        return Decimal(str(v).strip())
    except (InvalidOperation, ValueError):
        return None


def equal(path, a, b):
    """Section 9: trimmed text equality; numbers compare as decimals; absent != present."""
    if a is None or b is None:
        return a is None and b is None
    a, b = a.strip(), b.strip()
    if a == b:
        return True
    if _is_numeric_path(path):
        da, db = dec(a), dec(b)
        return da is not None and db is not None and da == db
    return False


def diff(a_leaves, b_leaves):
    """Paths where two leaf maps differ."""
    out = []
    for p in sorted(set(a_leaves) | set(b_leaves)):
        if not equal(p, a_leaves.get(p), b_leaves.get(p)):
            out.append(p)
    return out


# ---------------------------------------------------------------- validator

def _find_jar():
    jar = os.environ.get("SECONDPASS_JAR")
    if jar:
        return jar
    here = Path(__file__).resolve()
    for parent in here.parents:
        cand = parent / "var" / "tools" / "validator.jar"
        if cand.exists():
            return str(cand)
    raise SystemExit("validator.jar not found: set SECONDPASS_JAR")


def _home(jar):
    home = os.environ.get("SECONDPASS_HOME")
    if home:
        return home
    return str(Path(jar).resolve().parents[2])


def validator_cmd():
    jar = _find_jar()
    return ["java", "-jar", jar], dict(os.environ, SECONDPASS_HOME=_home(jar))


def validate(path, pack="pint-ae", version="1.0.5"):
    """Validate one file; returns {'passes': bool, 'fatal': [rule ids], 'findings': [...]}."""
    return validate_many([path], pack, version)[str(path)]


def validate_many(paths, pack="pint-ae", version="1.0.5"):
    """Validate many files with one JVM start. Returns {str(path): result}."""
    paths = [str(p) for p in paths]
    if not paths:
        return {}
    cmd, env = validator_cmd()
    out = {}
    with tempfile.TemporaryDirectory(prefix="exam-val-") as tmp:
        names = {}
        for i, p in enumerate(paths):
            name = f"f{i:06d}.xml"
            try:
                shutil.copyfile(p, os.path.join(tmp, name))
            except OSError:
                Path(tmp, name).write_text("unreadable")
            names[name] = p
        proc = subprocess.run(cmd + ["validate-dir", pack, version, tmp], env=env,
                              capture_output=True, text=True)
        for line in proc.stdout.splitlines():
            line = line.strip()
            if not line.startswith("{"):
                continue
            rec = json.loads(line)
            src = names.get(rec.get("file"))
            if src is None:
                continue
            findings = rec.get("findings", [])
            fatal = sorted({f["ruleId"] for f in findings if f.get("flag") == "fatal"})
            out[src] = {"passes": not fatal, "fatal": fatal, "findings": findings}
    for p in paths:
        out.setdefault(p, {"passes": False, "fatal": ["NO-RESULT"], "findings": []})
    return out


def validate_texts(texts, pack="pint-ae", version="1.0.5"):
    """Validate XML strings keyed by any id. Returns {id: result}."""
    with tempfile.TemporaryDirectory(prefix="exam-txt-") as tmp:
        paths = {}
        for i, (k, t) in enumerate(texts.items()):
            p = os.path.join(tmp, f"t{i:06d}.xml")
            Path(p).write_text(t if isinstance(t, str) else "", encoding="utf-8")
            paths[k] = p
        res = validate_many(list(paths.values()), pack, version)
        return {k: res[p] for k, p in paths.items()}
