"""My own PINT AE invoice builder: a plain invoice dict in, UBL XML out.

The dict is the exam's canonical form of one invoice (see generate.py). Amounts are computed
here from the line data, so every truth invoice adds up by construction.
"""

import xml.etree.ElementTree as ET
from decimal import Decimal, ROUND_HALF_UP

import ubl

CUSTOMIZATION = "urn:peppol:pint:billing-1@ae-1"
PROFILE = "urn:peppol:bis:billing"

C = "{%s}" % ubl.NS["cac"]
B = "{%s}" % ubl.NS["cbc"]


def q2(x):
    return Decimal(x).quantize(Decimal("0.01"), rounding=ROUND_HALF_UP)


def fmt(x):
    return format(q2(x), "f")


def D(x):
    return Decimal(str(x))


def compute(inv):
    """All derived amounts of an invoice.

    inv["_bug"] (a set) reproduces exporter mistakes for the arithmetic faults: "line_rounding",
    "allowance_out", "base_qty_ignored", "prepaid_ignored", "tax_total_extra".
    """
    bug = inv.get("_bug") or set()
    fx = D(inv.get("fx_rate") or 1)
    lines = []
    for ln in inv["lines"]:
        base = D(ln.get("base_qty", 1)) if "base_qty_ignored" not in bug else Decimal(1)
        ext = q2(D(ln["qty"]) * D(ln["price"]) / base)
        rate = D(ln["rate"])
        tax = q2(ext * rate / 100) if ln["cat"] == "S" else Decimal("0.00")
        lines.append({"ext": ext, "tax": tax,
                      "aed_amount": q2((ext + tax) * fx), "aed_tax": q2(tax * fx)})
    groups = {}
    order = []
    for ln, c in zip(inv["lines"], lines):
        k = (ln["cat"], D(ln["rate"]), ln.get("exemption"))
        if k not in groups:
            groups[k] = Decimal("0"); order.append(k)
        groups[k] += c["ext"]
    allowance_total = Decimal("0.00")
    charge_total = Decimal("0.00")
    acs = []
    for ac in ([] if "allowance_out" in bug else inv.get("allowances", [])):
        if ac.get("pct") is not None:
            amount = q2(D(ac["base"]) * D(ac["pct"]) / 100)
        else:
            amount = q2(D(ac["amount"]))
        acs.append(amount)
        k = (ac["cat"], D(ac["rate"]), ac.get("exemption"))
        if k not in groups:
            groups[k] = Decimal("0"); order.append(k)
        if ac.get("charge"):
            charge_total += amount
            groups[k] += amount
        else:
            allowance_total += amount
            groups[k] -= amount
    subtotals = []
    for k in order:
        cat, rate, ex = k
        taxable = q2(groups[k])
        tax = q2(taxable * rate / 100) if cat == "S" else Decimal("0.00")
        if "line_rounding" in bug and cat == "S":
            tax = sum((c["tax"] for ln, c in zip(inv["lines"], lines) if ln["cat"] == "S"), Decimal("0.00"))
        subtotals.append({"cat": cat, "rate": rate, "exemption": ex, "taxable": taxable, "tax": tax})
    line_total = sum((c["ext"] for c in lines), Decimal("0.00"))
    tax_total = sum((s["tax"] for s in subtotals), Decimal("0.00"))
    if "tax_total_extra" in bug:
        tax_total += D(inv["_extra_tax"])
    if "allowance_out" in bug:
        acs = [q2(D(ac["base"]) * D(ac["pct"]) / 100) if ac.get("pct") is not None else q2(D(ac["amount"]))
               for ac in inv.get("allowances", [])]
    excl = line_total - allowance_total + charge_total
    incl = excl + tax_total
    prepaid = q2(D(inv.get("prepaid") or 0))
    return {
        "fx": fx, "lines": lines, "ac_amounts": acs, "subtotals": subtotals,
        "line_total": q2(line_total), "allowance_total": q2(allowance_total),
        "charge_total": q2(charge_total), "excl": q2(excl), "tax_total": q2(tax_total),
        "incl": q2(incl), "prepaid": prepaid,
        "payable": q2(incl) if "prepaid_ignored" in bug else q2(incl - prepaid),
        "tax_total_aed": q2(tax_total * fx), "incl_aed": q2(incl * fx),
    }


def _sub(parent, name, text=None, **attrs):
    tag = (C if name.startswith("cac:") else B) + name.split(":", 1)[1]
    el = ET.SubElement(parent, tag)
    if text is not None:
        el.text = str(text)
    for k, v in attrs.items():
        if v is not None:
            el.set(k, str(v))
    return el


def _opt(parent, name, text, **attrs):
    if text is None or text == "":
        return None
    return _sub(parent, name, text, **attrs)


def _party(parent, p, seller):
    party = _sub(parent, "cac:Party")
    if p.get("endpoint"):
        _sub(party, "cbc:EndpointID", p["endpoint"], schemeID=p.get("endpoint_scheme", "0235"))
    if p.get("party_id"):
        _sub(_sub(party, "cac:PartyIdentification"), "cbc:ID", p["party_id"])
    if p.get("trade_name"):
        _sub(_sub(party, "cac:PartyName"), "cbc:Name", p["trade_name"])
    addr = _sub(party, "cac:PostalAddress")
    _opt(addr, "cbc:StreetName", p.get("street"))
    _opt(addr, "cbc:CityName", p.get("city"))
    _opt(addr, "cbc:PostalZone", p.get("postal"))
    _opt(addr, "cbc:CountrySubentity", p.get("emirate"))
    if p.get("country"):
        _sub(_sub(addr, "cac:Country"), "cbc:IdentificationCode", p["country"])
    if p.get("trn"):
        pts = _sub(party, "cac:PartyTaxScheme")
        _sub(pts, "cbc:CompanyID", p["trn"])
        _sub(_sub(pts, "cac:TaxScheme"), "cbc:ID", p.get("tax_scheme", "VAT"))
    if p.get("legal_name") or p.get("legal_id"):
        le = _sub(party, "cac:PartyLegalEntity")
        _opt(le, "cbc:RegistrationName", p.get("legal_name"))
        if p.get("legal_id"):
            _sub(le, "cbc:CompanyID", p["legal_id"], schemeAgencyID=p.get("legal_agency"),
                 schemeAgencyName=p.get("legal_agency_name"))
        _opt(le, "cbc:CompanyLegalForm", p.get("legal_form"))
    if p.get("contact_email"):
        _sub(_sub(party, "cac:Contact"), "cbc:ElectronicMail", p["contact_email"])
    return party


def _tax_category(parent, name, cat, rate, exemption=None, scheme="VAT"):
    tc = _sub(parent, name)
    _sub(tc, "cbc:ID", cat)
    if cat not in ("E", "O"):
        _sub(tc, "cbc:Percent", format(D(rate), "f"))
    _opt(tc, "cbc:TaxExemptionReasonCode", exemption)
    _sub(_sub(tc, "cac:TaxScheme"), "cbc:ID", scheme)
    return tc


def build(inv):
    """Canonical invoice dict -> ElementTree root."""
    root_name = inv.get("root", "Invoice")
    credit = root_name == "CreditNote"
    root = ET.Element("{%s}%s" % (ubl.ROOT_NS[root_name], root_name))
    cur = inv["currency"]
    calc = compute(inv)
    scheme = inv.get("tax_scheme_id", "VAT")

    _sub(root, "cbc:CustomizationID", inv.get("customization", CUSTOMIZATION))
    _sub(root, "cbc:ProfileID", inv.get("profile", PROFILE))
    _sub(root, "cbc:ProfileExecutionID", inv.get("profile_exec", "00000000"))
    _sub(root, "cbc:ID", inv["id"])
    _sub(root, "cbc:UUID", inv["uuid"])
    _sub(root, "cbc:IssueDate", inv["issue_date"])
    _opt(root, "cbc:IssueTime", inv.get("issue_time"))
    if not credit:
        _opt(root, "cbc:DueDate", inv.get("due_date"))
        _sub(root, "cbc:InvoiceTypeCode", inv.get("type_code", "380"))
    else:
        _sub(root, "cbc:CreditNoteTypeCode", inv.get("type_code", "381"))
    _opt(root, "cbc:Note", inv.get("note"))
    _opt(root, "cbc:TaxPointDate", inv.get("tax_point_date"))
    _sub(root, "cbc:DocumentCurrencyCode", cur)
    if cur != "AED" or inv.get("tax_currency"):
        _sub(root, "cbc:TaxCurrencyCode", inv.get("tax_currency", "AED"))
    _opt(root, "cbc:BuyerReference", inv.get("buyer_reference"))
    if credit and inv.get("discrepancy"):
        dr = _sub(root, "cac:DiscrepancyResponse")
        _opt(dr, "cbc:ResponseCode", inv["discrepancy"].get("code"))
        _opt(dr, "cbc:Description", inv["discrepancy"].get("text"))
    if inv.get("order_ref"):
        _sub(_sub(root, "cac:OrderReference"), "cbc:ID", inv["order_ref"])
    if inv.get("billing_ref"):
        idr = _sub(_sub(root, "cac:BillingReference"), "cac:InvoiceDocumentReference")
        _opt(idr, "cbc:ID", inv["billing_ref"].get("id"))
        _opt(idr, "cbc:IssueDate", inv["billing_ref"].get("date"))
    if inv.get("contract_ref"):
        _sub(_sub(root, "cac:ContractDocumentReference"), "cbc:ID", inv["contract_ref"])
    if cur != "AED" and inv.get("aed_totals", True):
        adr = _sub(root, "cac:AdditionalDocumentReference")
        _sub(adr, "cbc:ID", "AED")
        _sub(adr, "cbc:DocumentTypeCode", "aedtotal-incl-vat")
        _sub(adr, "cbc:DocumentDescription", fmt(calc["incl_aed"]))

    _party(_sub(root, "cac:AccountingSupplierParty"), inv["seller"], True)
    _party(_sub(root, "cac:AccountingCustomerParty"), inv["buyer"], False)

    if inv.get("delivery"):
        dl = inv["delivery"]
        de = _sub(root, "cac:Delivery")
        _opt(de, "cbc:ActualDeliveryDate", dl.get("date"))
        if dl.get("street") or dl.get("emirate"):
            addr = _sub(_sub(de, "cac:DeliveryLocation"), "cac:Address")
            _opt(addr, "cbc:StreetName", dl.get("street"))
            _opt(addr, "cbc:CityName", dl.get("city"))
            _opt(addr, "cbc:CountrySubentity", dl.get("emirate"))
            if dl.get("country"):
                _sub(_sub(addr, "cac:Country"), "cbc:IdentificationCode", dl["country"])

    if inv.get("payment"):
        pm = inv["payment"]
        pme = _sub(root, "cac:PaymentMeans")
        _sub(pme, "cbc:PaymentMeansCode", pm.get("code", "30"))
        if pm.get("iban"):
            acct = _sub(pme, "cac:PayeeFinancialAccount")
            _sub(acct, "cbc:ID", pm["iban"])
            _opt(acct, "cbc:Name", pm.get("name"))
    if inv.get("terms_note"):
        _sub(_sub(root, "cac:PaymentTerms"), "cbc:Note", inv["terms_note"])

    for ac, amount in zip(inv.get("allowances", []), calc["ac_amounts"]):
        el = _sub(root, "cac:AllowanceCharge")
        _sub(el, "cbc:ChargeIndicator", "true" if ac.get("charge") else "false")
        _opt(el, "cbc:AllowanceChargeReasonCode", ac.get("code"))
        _opt(el, "cbc:AllowanceChargeReason", ac.get("reason"))
        if ac.get("pct") is not None:
            _sub(el, "cbc:MultiplierFactorNumeric", format(D(ac["pct"]), "f"))
        _sub(el, "cbc:Amount", fmt(amount), currencyID=cur)
        if ac.get("pct") is not None:
            _sub(el, "cbc:BaseAmount", fmt(D(ac["base"])), currencyID=cur)
        _tax_category(el, "cac:TaxCategory", ac["cat"], ac["rate"], ac.get("exemption"), scheme)

    if cur != "AED" and inv.get("fx_rate"):
        ter = _sub(root, "cac:TaxExchangeRate")
        _sub(ter, "cbc:SourceCurrencyCode", cur)
        _sub(ter, "cbc:TargetCurrencyCode", "AED")
        _sub(ter, "cbc:CalculationRate", str(inv["fx_rate"]))

    tt = _sub(root, "cac:TaxTotal")
    _sub(tt, "cbc:TaxAmount", fmt(calc["tax_total"]), currencyID=cur)
    for s in calc["subtotals"]:
        st = _sub(tt, "cac:TaxSubtotal")
        _sub(st, "cbc:TaxableAmount", fmt(s["taxable"]), currencyID=cur)
        _sub(st, "cbc:TaxAmount", fmt(s["tax"]), currencyID=cur)
        _tax_category(st, "cac:TaxCategory", s["cat"], s["rate"], s["exemption"], scheme)
    if cur != "AED" and inv.get("aed_totals", True):
        _sub(_sub(root, "cac:TaxTotal"), "cbc:TaxAmount", fmt(calc["tax_total_aed"]), currencyID="AED")

    lmt = _sub(root, "cac:LegalMonetaryTotal")
    _sub(lmt, "cbc:LineExtensionAmount", fmt(calc["line_total"]), currencyID=cur)
    _sub(lmt, "cbc:TaxExclusiveAmount", fmt(calc["excl"]), currencyID=cur)
    _sub(lmt, "cbc:TaxInclusiveAmount", fmt(calc["incl"]), currencyID=cur)
    if inv.get("allowances"):
        _sub(lmt, "cbc:AllowanceTotalAmount", fmt(calc["allowance_total"]), currencyID=cur)
        _sub(lmt, "cbc:ChargeTotalAmount", fmt(calc["charge_total"]), currencyID=cur)
    if calc["prepaid"]:
        _sub(lmt, "cbc:PrepaidAmount", fmt(calc["prepaid"]), currencyID=cur)
    _sub(lmt, "cbc:PayableAmount", fmt(calc["payable"]), currencyID=cur)

    line_tag = "cac:CreditNoteLine" if credit else "cac:InvoiceLine"
    qty_tag = "cbc:CreditedQuantity" if credit else "cbc:InvoicedQuantity"
    for i, (ln, c) in enumerate(zip(inv["lines"], calc["lines"]), start=1):
        le = _sub(root, line_tag)
        _sub(le, "cbc:ID", str(ln.get("line_id", i)))
        _sub(le, qty_tag, format(D(ln["qty"]), "f"), unitCode=ln["unit"])
        _sub(le, "cbc:LineExtensionAmount", fmt(c["ext"]), currencyID=cur)
        item = _sub(le, "cac:Item")
        _opt(item, "cbc:Description", ln.get("desc", ln["name"]))
        _sub(item, "cbc:Name", ln["name"])
        if ln.get("sku"):
            _sub(_sub(item, "cac:SellersItemIdentification"), "cbc:ID", ln["sku"])
        if ln.get("gtin"):
            _sub(_sub(item, "cac:StandardItemIdentification"), "cbc:ID", ln["gtin"], schemeID="0160")
        cc = _sub(item, "cac:CommodityClassification")
        _opt(cc, "cbc:NatureCode", ln.get("nature"))
        _sub(cc, "cbc:CommodityCode", ln.get("commodity", "S"))
        if ln.get("hs"):
            _sub(cc, "cbc:ItemClassificationCode", ln["hs"], listID=ln.get("hs_list", "HS"))
        _tax_category(item, "cac:ClassifiedTaxCategory", ln["cat"], ln["rate"], ln.get("exemption"), scheme)
        price = _sub(le, "cac:Price")
        _sub(price, "cbc:PriceAmount", format(D(ln["price"]), "f"), currencyID=cur)
        _sub(price, "cbc:BaseQuantity", format(D(ln.get("base_qty", 1)), "f"), unitCode=ln["unit"])
        pac = _sub(price, "cac:AllowanceCharge")
        _sub(pac, "cbc:ChargeIndicator", "false")
        _sub(pac, "cbc:Amount", "0.00", currencyID=cur)
        _sub(pac, "cbc:BaseAmount", format(D(ln["price"]), "f"), currencyID=cur)
        ipe = _sub(le, "cac:ItemPriceExtension")
        _sub(ipe, "cbc:Amount", fmt(c["aed_amount"]), currencyID="AED")
        if ln["cat"] != "E":
            _sub(_sub(ipe, "cac:TaxTotal"), "cbc:TaxAmount", fmt(c["aed_tax"]), currencyID="AED")
    return root


def build_xml(inv):
    return ubl.serialize(build(inv))
