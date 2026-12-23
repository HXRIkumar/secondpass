"""Synthetic world: names, identifiers and the three tenant profiles.

A profile knows how its tenant stores an invoice (record types, field names, quirks) and the
field map that turns those records back into invoice values. `encode` is the inverse of the
field map: for every truth invoice, evaluating the field map over `encode(invoice)` must give
back the truth's mapped values. generate.py checks that for every invoice it writes.
"""

import datetime as dt
import string

EMIRATES = {"AUH": "Abu Dhabi", "DXB": "Dubai", "SHJ": "Sharjah", "AJM": "Ajman",
            "UAQ": "Umm Al Quwain", "RAK": "Ras Al Khaimah", "FUJ": "Fujairah"}
EMIRATE_CODES = list(EMIRATES)

# ------------------------------------------------------------------ fictional names

_SYL_A = ["Ka", "Zar", "Mi", "Vel", "Lo", "Tar", "Qu", "Del", "Sha", "Ro", "Nim", "Bel", "Ast",
          "Or", "Fen", "Yas", "Dur", "Hel", "Mar", "Tov", "Kes", "Ula", "Brin", "Jor", "Sa",
          "Vo", "Ilm", "Cor", "Pel", "Nar", "Zu", "Ebb", "Gal", "Hav", "Ost", "Rim"]
_SYL_B = ["ravo", "dorin", "vane", "lix", "mara", "tisso", "quen", "neth", "vani", "zel",
          "brook", "mond", "teva", "rune", "sora", "lune", "dara", "vik", "nesto", "pira",
          "holt", "wyn", "cari", "dune", "fold", "mere", "seth", "tova"]
_TRADE = {
    "building": ["Contracting", "Building Works", "Interiors", "Fit-Out", "Engineering",
                 "Construction", "Facilities", "Developments"],
    "catering": ["Hospitality", "Schools", "Clinics", "Events", "Residences", "Hotels",
                 "Offices", "Academy"],
    "freight":  ["Trading", "General Trading", "Electronics", "Textiles", "Foods",
                 "Auto Parts", "Medical Supplies", "Marine Supplies"],
}
_FORMS = ["LLC", "L.L.C.", "FZE", "FZ-LLC", "Est.", "Co. LLC"]
_FIRST = ["Samira", "Tomas", "Leena", "Faris", "Noor", "Idris", "Maya", "Karim", "Hana",
          "Yusuf", "Rania", "Omar", "Elif", "Dev", "Priya", "Jonah", "Salma", "Ravi", "Lina",
          "Tariq"]
_LAST = ["Qaddarin", "Velmont", "Rashwin", "Okolade", "Brennick", "Talhoun", "Marsdeki",
         "Ostrava", "Pellacorn", "Duvanne", "Haskari", "Lindqvar", "Moravek", "Sennabi",
         "Torvale", "Achterhof"]
AUTHORITIES = {
    "AUH": "Saltmarsh Business Registry",
    "DXB": "Northshore Licensing Authority",
    "SHJ": "Amberdune Commerce Office",
    "AJM": "Coralgate Licensing Desk",
    "UAQ": "Lagoonside Business Office",
    "RAK": "Ridgeline Trade Registry",
    "FUJ": "Eastcliff Licensing Office",
}
TAX_OFFICE = "Federal Registry of Taxpayers (synthetic)"
_STREETS = ["Al Wasl Road", "Corniche Street", "Industrial Area 4", "Hamdan Street",
            "Al Ittihad Road", "Sheikh Khalifa Street", "Port Road", "Al Qasimia Street",
            "Al Nahda Street", "Muroor Road", "Airport Road", "Al Khan Street",
            "Warehouse Lane 12", "Al Jazeera Street", "Falaj Road", "Marina Walk"]
_AREAS = {"AUH": ["Abu Dhabi", "Mussafah", "Khalifa City"], "DXB": ["Dubai", "Al Quoz", "Jebel Ali"],
          "SHJ": ["Sharjah", "Al Sajaa"], "AJM": ["Ajman"], "UAQ": ["Umm Al Quwain"],
          "RAK": ["Ras Al Khaimah", "Al Hamra"], "FUJ": ["Fujairah", "Dibba"]}


def company_name(rng, industry):
    root = rng.choice(_SYL_A) + rng.choice(_SYL_B)
    return f"{root} {rng.choice(_TRADE[industry])} {rng.choice(_FORMS)}"


def similar_name(rng, name):
    """A different company whose name is easy to confuse with `name`."""
    words = name.split(" ")
    kind = rng.randrange(3)
    if kind == 0:  # other legal form
        forms = [f for f in _FORMS if not name.endswith(" " + f)]
        base = name
        for f in _FORMS:
            if name.endswith(" " + f):
                base = name[: -len(f) - 1]
        return f"{base} {rng.choice(forms)}"
    if kind == 1:  # one letter changed in the root
        root = words[0]
        i = rng.randrange(1, len(root))
        c = rng.choice([x for x in "aeiourn" if x != root[i].lower()])
        return " ".join([root[:i] + c + root[i + 1:]] + words[1:])
    return " ".join([words[0], "Group"] + words[1:])  # a group company


def person(rng):
    return f"{rng.choice(_FIRST)} {rng.choice(_LAST)}"


def slug(name):
    return "".join(ch for ch in name.split(" ")[0].lower() if ch in string.ascii_lowercase)


# ------------------------------------------------------------------ identifiers

class Ids:
    """Unique random identifiers for one generated world."""

    def __init__(self, rng):
        self.rng = rng
        self.used = set()

    def _unique(self, make):
        while True:
            v = make()
            if v not in self.used:
                self.used.add(v)
                return v

    def trn(self):
        return self._unique(lambda: "1" + "".join(self.rng.choice("0123456789") for _ in range(12)) + "03")

    def digits(self, n, first="123456789"):
        return self._unique(lambda: self.rng.choice(first) + "".join(self.rng.choice("0123456789") for _ in range(n - 1)))

    def licence(self, emirate):
        prefix = {"AUH": "CN", "DXB": "DL", "SHJ": "SL", "AJM": "AL", "UAQ": "UL", "RAK": "RL", "FUJ": "FL"}[emirate]
        return self._unique(lambda: f"{prefix}-{self.rng.randrange(1000000, 9999999)}")

    def hexid(self, prefix, n=8):
        return self._unique(lambda: prefix + "".join(self.rng.choice("0123456789abcdef") for _ in range(n)))

    def uuid(self):
        h = "".join(self.rng.choice("0123456789abcdef") for _ in range(32))
        h = h[:12] + "4" + h[13:16] + self.rng.choice("89ab") + h[17:]
        return self._unique(lambda: f"{h[:8]}-{h[8:12]}-{h[12:16]}-{h[16:20]}-{h[20:]}")

    def iban(self):
        def make():
            bank = "9" + "".join(self.rng.choice("0123456789") for _ in range(2))
            acct = "".join(self.rng.choice("0123456789") for _ in range(16))
            bban = bank + acct
            num = int(bban + "1014" + "00")  # A=10, E=14
            check = 98 - num % 97
            return f"AE{check:02d}{bban}"
        return self._unique(make)

    def hs(self):
        return self._unique(lambda: "".join(self.rng.choice("0123456789") for _ in range(8)))


def spaced_trn(rng, trn):
    """How a TRN is printed on a certificate or a letter."""
    style = rng.randrange(3)
    if style == 0:
        return f"{trn[:3]} {trn[3:7]} {trn[7:11]} {trn[11:]}"
    if style == 1:
        return f"{trn[:3]}-{trn[3:12]}-{trn[12:]}"
    return f"{trn[:5]} {trn[5:10]} {trn[10:]}"


def iso(d):
    return d.isoformat()


def day(s):
    return dt.date.fromisoformat(s)


def plus(s, n):
    return iso(day(s) + dt.timedelta(days=n))


def ddmmyyyy(s):
    d = day(s)
    return f"{d.day:02d}/{d.month:02d}/{d.year}"


def dmyyyy(s):
    d = day(s)
    return f"{d.day}/{d.month}/{d.year}"


def yyyymmdd(s):
    return s.replace("-", "")


def long_date(s):
    d = day(s)
    months = ["January", "February", "March", "April", "May", "June", "July", "August",
              "September", "October", "November", "December"]
    return f"{d.day} {months[d.month - 1]} {d.year}"


# ------------------------------------------------------------------ profiles

BUYER = "/{root}/cac:AccountingCustomerParty/cac:Party"
SELLER = "/{root}/cac:AccountingSupplierParty/cac:Party"


def _seller_entries(root, s):
    p = SELLER.format(root=root)
    out = [
        (p + "/cbc:EndpointID", s["endpoint"]),
        (p + "/cbc:EndpointID/@schemeID", "0235"),
        (p + "/cac:PartyName/cbc:Name", s["trade_name"]),
        (p + "/cac:PostalAddress/cbc:StreetName", s["street"]),
        (p + "/cac:PostalAddress/cbc:CityName", s["city"]),
        (p + "/cac:PostalAddress/cbc:CountrySubentity", s["emirate"]),
        (p + "/cac:PostalAddress/cac:Country/cbc:IdentificationCode", "AE"),
        (p + "/cac:PartyTaxScheme/cbc:CompanyID", s["trn"]),
        (p + "/cac:PartyLegalEntity/cbc:RegistrationName", s["legal_name"]),
        (p + "/cac:PartyLegalEntity/cbc:CompanyID", s["legal_id"]),
        (p + "/cac:PartyLegalEntity/cbc:CompanyID/@schemeAgencyID", "TL"),
        (p + "/cac:PartyLegalEntity/cbc:CompanyID/@schemeAgencyName", s["legal_agency_name"]),
    ]
    return [{"path": path, "from": "", "via": "const:" + v} for path, v in out]


class Profile:
    """Base class. Subclasses set the names and implement encode()."""

    industry = ""
    roots = ("Invoice",)

    def __init__(self, tenant_id, seller):
        self.tenant_id = tenant_id
        self.seller = seller

    # the invoice-level and line-level entries are written per root
    def field_map(self):
        out = []
        for root in self.roots:
            out += _seller_entries(root, self.seller)
            out += self.entries(root)
        return out

    def connector(self):
        return {
            "tenant": self.tenant_id,
            "record_types": self.record_types(),
            "document_types": self.document_types(),
            "authority_order": ["official", "system_of_record", "contractual", "correspondence"],
            "invoice_key": self.invoice_key(),
            "lookups": self.lookups(),
            "field_map": self.field_map(),
        }

    def document_types(self):
        return {
            "tax_certificate": {"authority": "official"},
            "trade_licence": {"authority": "official"},
            "customs_declaration": {"authority": "official"},
            "purchase_order": {"authority": "contractual"},
            "credit_request": {"authority": "contractual"},
            "service_agreement": {"authority": "contractual"},
            "email": {"authority": "correspondence"},
            "call_note": {"authority": "correspondence"},
        }


def _line_path(root, rest):
    line = "cac:CreditNoteLine" if root == "CreditNote" else "cac:InvoiceLine"
    return f"/{root}/{line}[*]/{rest}"


def _qty(root):
    return "cbc:CreditedQuantity" if root == "CreditNote" else "cbc:InvoicedQuantity"


TAX_CODES_A = {"S": "SR", "Z": "ZR", "E": "EX", "AE": "RC"}


class ProfileA(Profile):
    """Building and electronics supplies trader. ISO dates, names in lookups."""

    industry = "building"
    inv_type, party_type = "sales_invoice", "customer"
    uom = {"H87": "Piece", "KGM": "Kilogram", "MTR": "Metre", "LTR": "Litre", "C62": "Unit",
           "HUR": "Hour", "TNE": "Tonne", "MTQ": "Cubic metre"}

    def record_types(self):
        return {
            "sales_invoice": {"key": "doc_no", "authority": "system_of_record",
                              "links": {"customer_no": "customer"}},
            "customer": {"key": "customer_no", "authority": "system_of_record", "links": {}},
        }

    def invoice_key(self):
        return {"path": "/Invoice/cbc:ID", "record": "sales_invoice", "field": "doc_no"}

    def lookups(self):
        return {
            "emirate": {v: k for k, v in EMIRATES.items()},
            "country": {"United Arab Emirates": "AE", "Oman": "OM", "Saudi Arabia": "SA"},
            "uom": {v: k for k, v in self.uom.items()},
            "tax_category": {"SR": "S", "ZR": "Z", "EX": "E", "RC": "AE"},
            "tax_rate": {"SR": "5", "ZR": "0", "EX": "", "RC": "0"},
        }

    def entries(self, root):
        b = BUYER.format(root=root)
        e = [
            (f"/{root}/cbc:ID", "sales_invoice.doc_no", "trim"),
            (f"/{root}/cbc:IssueDate", "sales_invoice.doc_date", "date:yyyy-MM-dd"),
            (f"/{root}/cbc:DueDate", "sales_invoice.due_date", "date:yyyy-MM-dd"),
            (f"/{root}/cbc:DocumentCurrencyCode", "sales_invoice.currency", "upper"),
            (f"/{root}/cac:OrderReference/cbc:ID", "sales_invoice.po_no", "trim"),
            (f"/{root}/cac:PaymentMeans/cac:PayeeFinancialAccount/cbc:ID", "sales_invoice.bank_iban", "trim"),
            (f"/{root}/cbc:TaxPointDate", "sales_invoice.supply_date", "date:yyyy-MM-dd"),
            (f"/{root}/cac:Delivery/cac:DeliveryLocation/cac:Address/cbc:StreetName", "sales_invoice.ship_to.street", "trim"),
            (f"/{root}/cac:Delivery/cac:DeliveryLocation/cac:Address/cbc:CityName", "sales_invoice.ship_to.city", "trim"),
            (f"/{root}/cac:Delivery/cac:DeliveryLocation/cac:Address/cbc:CountrySubentity", "sales_invoice.ship_to.region", "lookup:emirate"),
            (b + "/cbc:EndpointID", "customer.peppol_id", "trim"),
            (b + "/cac:PostalAddress/cbc:StreetName", "customer.address.street", "trim"),
            (b + "/cac:PostalAddress/cbc:CityName", "customer.address.city", "trim"),
            (b + "/cac:PostalAddress/cbc:CountrySubentity", "customer.address.region", "lookup:emirate"),
            (b + "/cac:PostalAddress/cac:Country/cbc:IdentificationCode", "customer.country", "lookup:country"),
            (b + "/cac:PartyTaxScheme/cbc:CompanyID", "customer.trn", "trim"),
            (b + "/cac:PartyLegalEntity/cbc:RegistrationName", "customer.name", "trim"),
            (b + "/cac:PartyLegalEntity/cbc:CompanyID", "customer.licence_no", "trim"),
            (b + "/cac:PartyLegalEntity/cbc:CompanyID/@schemeAgencyID", "", "const:TL"),
            (b + "/cac:PartyLegalEntity/cbc:CompanyID/@schemeAgencyName", "customer.licence_issuer", "trim"),
            (_line_path(root, "cbc:ID"), "sales_invoice.lines[*].line_no", "identity"),
            (_line_path(root, _qty(root)), "sales_invoice.lines[*].qty", "decimal:2"),
            (_line_path(root, _qty(root) + "/@unitCode"), "sales_invoice.lines[*].uom", "lookup:uom"),
            (_line_path(root, "cac:Item/cbc:Description"), "sales_invoice.lines[*].description", "trim"),
            (_line_path(root, "cac:Item/cbc:Name"), "sales_invoice.lines[*].item", "trim"),
            (_line_path(root, "cac:Item/cac:StandardItemIdentification/cbc:ID"), "sales_invoice.lines[*].gtin", "trim"),
            (_line_path(root, "cac:Item/cac:StandardItemIdentification/cbc:ID/@schemeID"), "", "const:0160"),
            (_line_path(root, "cac:Item/cac:CommodityClassification/cbc:NatureCode"), "sales_invoice.lines[*].nature", "trim"),
            (_line_path(root, "cac:Item/cac:CommodityClassification/cbc:CommodityCode"), "sales_invoice.lines[*].kind", "upper"),
            (_line_path(root, "cac:Item/cac:CommodityClassification/cbc:ItemClassificationCode"), "sales_invoice.lines[*].hs_code", "trim"),
            (_line_path(root, "cac:Item/cac:CommodityClassification/cbc:ItemClassificationCode/@listID"), "", "const:HS"),
            (_line_path(root, "cac:Item/cac:ClassifiedTaxCategory/cbc:ID"), "sales_invoice.lines[*].tax_code", "lookup:tax_category"),
            (_line_path(root, "cac:Item/cac:ClassifiedTaxCategory/cbc:Percent"), "sales_invoice.lines[*].tax_code", "lookup:tax_rate"),
            (_line_path(root, "cac:Item/cac:ClassifiedTaxCategory/cbc:TaxExemptionReasonCode"), "sales_invoice.lines[*].exempt_reason", "trim"),
            (_line_path(root, "cac:Price/cbc:PriceAmount"), "sales_invoice.lines[*].unit_price", "decimal:2"),
        ]
        return [{"path": p, "from": f, "via": v} for p, f, v in e]

    def encode(self, inv):
        b = inv["buyer"]
        inv_rec = {
            "doc_no": inv["id"], "doc_date": inv["issue_date"], "due_date": inv.get("due_date") or "",
            "currency": inv["currency"], "customer_no": b["key"], "po_no": inv.get("order_ref") or "",
            "bank_iban": (inv.get("payment") or {}).get("iban") or "",
            "supply_date": inv.get("tax_point_date") or "",
            "ship_to": {"street": (inv.get("delivery") or {}).get("street") or "",
                        "city": (inv.get("delivery") or {}).get("city") or "",
                        "region": EMIRATES.get((inv.get("delivery") or {}).get("emirate"),
                                               (inv.get("delivery") or {}).get("emirate") or "")},
            "lines": [{
                "line_no": str(i), "item": ln["name"], "description": ln.get("desc", ln["name"]),
                "qty": ln["qty"], "uom": self.uom[ln["unit"]], "unit_price": ln["price"],
                "kind": ln.get("commodity", "S"), "hs_code": ln.get("hs") or "",
                "nature": ln.get("nature") or "", "tax_code": TAX_CODES_A[ln["cat"]],
                "gtin": ln.get("gtin") or "",
                "exempt_reason": ln.get("exemption") or "",
            } for i, ln in enumerate(inv["lines"], start=1)],
        }
        cust = {
            "customer_no": b["key"], "name": b["legal_name"], "trn": b.get("trn") or "",
            "licence_no": b.get("legal_id") or "", "licence_issuer": b.get("legal_agency_name") or "",
            "peppol_id": b.get("endpoint") or "",
            "address": {"street": b.get("street") or "", "city": b.get("city") or "",
                        "region": EMIRATES.get(b.get("emirate"), b.get("emirate") or "")},
            "country": "United Arab Emirates", "email": b.get("contact_email") or "",
        }
        return {"sales_invoice": [inv_rec], "customer": [cust]}

    # where a logical value lives: (record type, field) for cause refs and fault injection
    refs = {"trn": ("customer", "trn"), "legal_id": ("customer", "licence_no"),
            "legal_agency_name": ("customer", "licence_issuer"),
            "street": ("customer", "address.street"), "city": ("customer", "address.city"),
            "emirate": ("customer", "address.region"), "endpoint": ("customer", "peppol_id"),
            "legal_name": ("customer", "name"),
            "due_date": ("sales_invoice", "due_date"), "iban": ("sales_invoice", "bank_iban"),
            "hs": ("sales_invoice", "lines[{i}].hs_code"), "exemption": ("sales_invoice", "lines[{i}].exempt_reason"),
            "order_ref": ("sales_invoice", "po_no"), "tax_point_date": ("sales_invoice", "supply_date"),
            "delivery_emirate": ("sales_invoice", "ship_to.region")}


TAX_CODES_B = {"S": "standard", "Z": "zero", "E": "exempt", "AE": "reverse"}


class ProfileB(Profile):
    """Catering and facility services. dd/MM/yyyy dates, codes kept as codes, contracts."""

    industry = "catering"
    inv_type, party_type = "billing_doc", "client"

    def record_types(self):
        return {
            "billing_doc": {"key": "bill_id", "authority": "system_of_record",
                            "links": {"client_code": "client", "contract_ref": "contract"}},
            "client": {"key": "code", "authority": "system_of_record", "links": {}},
            "contract": {"key": "contract_ref", "authority": "contractual", "links": {}},
        }

    def invoice_key(self):
        return {"path": "/Invoice/cbc:ID", "record": "billing_doc", "field": "bill_id"}

    def lookups(self):
        return {
            "vat_category": {"standard": "S", "zero": "Z", "exempt": "E", "reverse": "AE"},
            "vat_percent": {"standard": "5.00", "zero": "0.00", "exempt": "", "reverse": "0.00"},
        }

    def entries(self, root):
        b = BUYER.format(root=root)
        e = [
            (f"/{root}/cbc:ID", "billing_doc.bill_id", "trim"),
            (f"/{root}/cbc:IssueDate", "billing_doc.bill_date", "date:dd/MM/yyyy"),
            (f"/{root}/cbc:DueDate", "billing_doc.pay_by", "date:dd/MM/yyyy"),
            (f"/{root}/cbc:DocumentCurrencyCode", "billing_doc.ccy", "identity"),
            (f"/{root}/cac:OrderReference/cbc:ID", "contract.client_po", "trim"),
            (f"/{root}/cac:ContractDocumentReference/cbc:ID", "contract.contract_ref", "trim"),
            (f"/{root}/cac:PaymentMeans/cac:PayeeFinancialAccount/cbc:ID", "contract.pay_to_iban", "trim"),
            (b + "/cbc:EndpointID", "client.endpoint", "trim"),
            (b + "/cac:PostalAddress/cbc:StreetName", "client.addr.line1", "trim"),
            (b + "/cac:PostalAddress/cbc:CityName", "client.addr.town", "trim"),
            (b + "/cac:PostalAddress/cbc:CountrySubentity", "client.addr.emirate_code", "upper"),
            (b + "/cac:PostalAddress/cac:Country/cbc:IdentificationCode", "client.country_iso", "upper"),
            (b + "/cac:PartyTaxScheme/cbc:CompanyID", "client.tax.trn", "trim"),
            (b + "/cac:PartyLegalEntity/cbc:RegistrationName", "client.legal_name", "trim"),
            (b + "/cac:PartyLegalEntity/cbc:CompanyID", "client.registration.number", "trim"),
            (b + "/cac:PartyLegalEntity/cbc:CompanyID/@schemeAgencyID", "", "const:TL"),
            (b + "/cac:PartyLegalEntity/cbc:CompanyID/@schemeAgencyName", "client.registration.authority", "trim"),
            (_line_path(root, "cbc:ID"), "billing_doc.services[*].seq", "identity"),
            (_line_path(root, _qty(root)), "billing_doc.services[*].quantity", "decimal:2"),
            (_line_path(root, _qty(root) + "/@unitCode"), "billing_doc.services[*].unit", "upper"),
            (_line_path(root, "cac:Item/cbc:Description"), "billing_doc.services[*].detail", "trim"),
            (_line_path(root, "cac:Item/cbc:Name"), "billing_doc.services[*].service", "trim"),
            (_line_path(root, "cac:Item/cac:CommodityClassification/cbc:NatureCode"), "billing_doc.services[*].supply_nature", "trim"),
            (_line_path(root, "cac:Item/cac:CommodityClassification/cbc:CommodityCode"), "billing_doc.services[*].item_type", "upper"),
            (_line_path(root, "cac:Item/cac:CommodityClassification/cbc:ItemClassificationCode"), "billing_doc.services[*].hs", "trim"),
            (_line_path(root, "cac:Item/cac:CommodityClassification/cbc:ItemClassificationCode/@listID"), "", "const:HS"),
            (_line_path(root, "cac:Item/cac:ClassifiedTaxCategory/cbc:ID"), "billing_doc.services[*].vat", "lookup:vat_category"),
            (_line_path(root, "cac:Item/cac:ClassifiedTaxCategory/cbc:Percent"), "billing_doc.services[*].vat", "lookup:vat_percent"),
            (_line_path(root, "cac:Item/cac:ClassifiedTaxCategory/cbc:TaxExemptionReasonCode"), "billing_doc.services[*].exemption_code", "trim"),
            (_line_path(root, "cac:Price/cbc:PriceAmount"), "billing_doc.services[*].rate", "decimal:2"),
        ]
        return [{"path": p, "from": f, "via": v} for p, f, v in e]

    def encode(self, inv):
        b = inv["buyer"]
        bill = {
            "bill_id": inv["id"], "bill_date": ddmmyyyy(inv["issue_date"]),
            "pay_by": ddmmyyyy(inv["due_date"]) if inv.get("due_date") else "",
            "ccy": inv["currency"], "client_code": b["key"], "contract_ref": inv["contract_ref"],
            "services": [{
                "seq": str(i), "service": ln["name"], "detail": ln.get("desc", ln["name"]),
                "quantity": ln["qty"], "unit": ln["unit"], "rate": ln["price"],
                "item_type": ln.get("commodity", "S"), "hs": ln.get("hs") or "",
                "supply_nature": ln.get("nature") or "",
                "vat": TAX_CODES_B[ln["cat"]], "exemption_code": ln.get("exemption") or "",
            } for i, ln in enumerate(inv["lines"], start=1)],
        }
        client = {
            "code": b["key"], "legal_name": b["legal_name"], "tax": {"trn": b.get("trn") or ""},
            "registration": {"number": b.get("legal_id") or "", "authority": b.get("legal_agency_name") or ""},
            "endpoint": b.get("endpoint") or "",
            "addr": {"line1": b.get("street") or "", "town": b.get("city") or "", "emirate_code": b.get("emirate") or ""},
            "country_iso": "AE", "contact": {"email": b.get("contact_email") or ""},
        }
        contract = {
            "contract_ref": inv["contract_ref"], "client_code": b["key"],
            "client_po": inv.get("order_ref") or "",
            "pay_to_iban": (inv.get("payment") or {}).get("iban") or "",
            "payment_days": inv.get("_payment_days", 30),
        }
        return {"billing_doc": [bill], "client": [client], "contract": [contract]}

    refs = {"trn": ("client", "tax.trn"), "legal_id": ("client", "registration.number"),
            "legal_agency_name": ("client", "registration.authority"),
            "street": ("client", "addr.line1"), "city": ("client", "addr.town"),
            "emirate": ("client", "addr.emirate_code"), "endpoint": ("client", "endpoint"),
            "legal_name": ("client", "legal_name"),
            "due_date": ("billing_doc", "pay_by"), "iban": ("contract", "pay_to_iban"),
            "hs": ("billing_doc", "services[{i}].hs"), "exemption": ("billing_doc", "services[{i}].exemption_code"),
            "order_ref": ("contract", "client_po")}


TAX_CODES_C = {"S": "S", "Z": "Z", "E": "E", "AE": "AE"}


class ProfileC(Profile):
    """Freight forwarder. yyyyMMdd dates, nested accounts, foreign currency, credit notes."""

    industry = "freight"
    roots = ("Invoice", "CreditNote")
    inv_type, party_type = "shipment_bill", "account"

    def record_types(self):
        return {
            "shipment_bill": {"key": "ref", "authority": "system_of_record", "links": {"account": "account"}},
            "account": {"key": "acct", "authority": "system_of_record", "links": {}},
        }

    def invoice_key(self):
        return {"path": "/Invoice/cbc:ID", "record": "shipment_bill", "field": "ref"}

    def lookups(self):
        return {"unit": {"each": "H87", "kg": "KGM", "cbm": "MTQ", "hour": "HUR", "lot": "C62", "day": "DAY"}}

    units = {"H87": "each", "KGM": "kg", "MTQ": "cbm", "HUR": "hour", "C62": "lot", "DAY": "day"}

    def entries(self, root):
        b = BUYER.format(root=root)
        e = [
            (f"/{root}/cbc:ID", "shipment_bill.ref", "trim"),
            (f"/{root}/cbc:IssueDate", "shipment_bill.issued", "date:yyyyMMdd"),
            (f"/{root}/cbc:DocumentCurrencyCode", "shipment_bill.currency", "upper"),
            (f"/{root}/cac:TaxExchangeRate/cbc:CalculationRate", "shipment_bill.fx.rate", "decimal:4"),
            (f"/{root}/cac:PaymentMeans/cac:PayeeFinancialAccount/cbc:ID", "shipment_bill.remit_to", "trim"),
            (b + "/cbc:EndpointID", "account.edi_id", "trim"),
            (b + "/cac:PostalAddress/cbc:StreetName", "account.location.street", "trim"),
            (b + "/cac:PostalAddress/cbc:CityName", "account.location.city", "trim"),
            (b + "/cac:PostalAddress/cbc:CountrySubentity", "account.location.emirate", "upper"),
            (b + "/cac:PostalAddress/cac:Country/cbc:IdentificationCode", "account.location.country", "upper"),
            (b + "/cac:PartyTaxScheme/cbc:CompanyID", "account.company.trn", "trim"),
            (b + "/cac:PartyLegalEntity/cbc:RegistrationName", "account.company.name", "trim"),
            (b + "/cac:PartyLegalEntity/cbc:CompanyID", "account.company.licence.no", "trim"),
            (b + "/cac:PartyLegalEntity/cbc:CompanyID/@schemeAgencyID", "", "const:TL"),
            (b + "/cac:PartyLegalEntity/cbc:CompanyID/@schemeAgencyName", "account.company.licence.authority", "trim"),
            (_line_path(root, "cbc:ID"), "shipment_bill.charges[*].no", "identity"),
            (_line_path(root, _qty(root)), "shipment_bill.charges[*].qty", "decimal:2"),
            (_line_path(root, _qty(root) + "/@unitCode"), "shipment_bill.charges[*].unit", "lookup:unit"),
            (_line_path(root, "cac:Item/cbc:Description"), "shipment_bill.charges[*].text", "trim"),
            (_line_path(root, "cac:Item/cbc:Name"), "shipment_bill.charges[*].code_name", "trim"),
            (_line_path(root, "cac:Item/cac:CommodityClassification/cbc:CommodityCode"), "shipment_bill.charges[*].goods_or_service", "upper"),
            (_line_path(root, "cac:Item/cac:CommodityClassification/cbc:ItemClassificationCode"), "shipment_bill.charges[*].hs", "trim"),
            (_line_path(root, "cac:Item/cac:CommodityClassification/cbc:ItemClassificationCode/@listID"), "", "const:HS"),
            (_line_path(root, "cac:Item/cac:ClassifiedTaxCategory/cbc:ID"), "shipment_bill.charges[*].vat.cat", "upper"),
            (_line_path(root, "cac:Item/cac:ClassifiedTaxCategory/cbc:Percent"), "shipment_bill.charges[*].vat.pct", "identity"),
            (_line_path(root, "cac:Item/cac:ClassifiedTaxCategory/cbc:TaxExemptionReasonCode"), "shipment_bill.charges[*].vat.exemption", "trim"),
            (_line_path(root, "cac:Price/cbc:PriceAmount"), "shipment_bill.charges[*].price", "decimal:2"),
        ]
        if root == "Invoice":
            e.append((f"/{root}/cbc:DueDate", "shipment_bill.due", "date:yyyyMMdd"))
        else:
            e += [
                (f"/{root}/cac:DiscrepancyResponse/cbc:ResponseCode", "shipment_bill.credit.reason_code", "trim"),
                (f"/{root}/cac:BillingReference/cac:InvoiceDocumentReference/cbc:ID", "shipment_bill.credit.orig_ref", "trim"),
                (f"/{root}/cac:BillingReference/cac:InvoiceDocumentReference/cbc:IssueDate", "shipment_bill.credit.orig_date", "date:yyyyMMdd"),
            ]
        return [{"path": p, "from": f, "via": v} for p, f, v in e]

    def encode(self, inv):
        b = inv["buyer"]
        credit = inv.get("root") == "CreditNote"
        bill = {
            "ref": inv["id"], "kind": "credit" if credit else "invoice",
            "issued": yyyymmdd(inv["issue_date"]),
            "due": yyyymmdd(inv["due_date"]) if inv.get("due_date") else "",
            "currency": inv["currency"], "fx": {"rate": inv.get("fx_rate") or "", "source": "treasury daily rate"},
            "account": b["key"], "remit_to": (inv.get("payment") or {}).get("iban") or "",
            "charges": [{
                "no": str(i), "code_name": ln["name"], "text": ln.get("desc", ln["name"]),
                "qty": ln["qty"], "unit": self.units[ln["unit"]], "price": ln["price"],
                "goods_or_service": ln.get("commodity", "S"), "hs": ln.get("hs") or "",
                "vat": {"cat": ln["cat"], "pct": "" if ln["cat"] == "E" else ln["rate"],
                        "exemption": ln.get("exemption") or ""},
            } for i, ln in enumerate(inv["lines"], start=1)],
        }
        if credit:
            br = inv.get("billing_ref") or {}
            bill["credit"] = {"reason_code": (inv.get("discrepancy") or {}).get("code") or "",
                              "orig_ref": br.get("id") or "",
                              "orig_date": yyyymmdd(br["date"]) if br.get("date") else ""}
        acct = {
            "acct": b["key"],
            "company": {"name": b["legal_name"], "trn": b.get("trn") or "",
                        "licence": {"no": b.get("legal_id") or "", "authority": b.get("legal_agency_name") or ""}},
            "edi_id": b.get("endpoint") or "",
            "location": {"street": b.get("street") or "", "city": b.get("city") or "",
                         "emirate": b.get("emirate") or "", "country": "AE"},
            "billing_email": b.get("contact_email") or "",
        }
        return {"shipment_bill": [bill], "account": [acct]}

    refs = {"trn": ("account", "company.trn"), "legal_id": ("account", "company.licence.no"),
            "legal_agency_name": ("account", "company.licence.authority"),
            "street": ("account", "location.street"), "city": ("account", "location.city"),
            "emirate": ("account", "location.emirate"), "endpoint": ("account", "edi_id"),
            "legal_name": ("account", "company.name"),
            "due_date": ("shipment_bill", "due"), "iban": ("shipment_bill", "remit_to"),
            "hs": ("shipment_bill", "charges[{i}].hs"), "exemption": ("shipment_bill", "charges[{i}].vat.exemption"),
            "billing_ref": ("shipment_bill", "credit.orig_ref"), "fx_rate": ("shipment_bill", "fx.rate")}


PROFILES = {"A": ProfileA, "B": ProfileB, "C": ProfileC}
