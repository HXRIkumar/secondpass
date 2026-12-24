package dev.secondpass.agent;

import dev.secondpass.doc.InvoiceDoc;
import dev.secondpass.proof.Checker;
import dev.secondpass.proof.Expr;
import dev.secondpass.proof.Op;
import dev.secondpass.proof.Proof;
import dev.secondpass.proof.Values;
import dev.secondpass.rules.Finding;
import dev.secondpass.tenant.Evidence;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Works out the invoice's own calculation from its inputs, top to bottom, and proposes every derived amount that
 * disagrees with what the inputs give, all in one go so that a change at the top carries down to the totals.
 *
 * <p>The calculation is the one the official rules check: line amount from quantity, price, base quantity and the
 * line's allowances and charges; the sum of lines; the allowance and charge totals; the amount without tax; per tax
 * category the taxable amount and its tax, rounded once; the tax total; the amount with tax; the amount due after
 * prepaid and rounding. Where an exchange rate is given, the tax total and the total with tax in the tax currency
 * follow from the document amounts, and so do the per-line amounts an invoice carries next to the line, but those
 * only where the original invoice already computed them by the same formula. An invoice that came without a rate
 * computed them as if the rate were one. Where a rule that fails asks for the tax total or the total with tax in the
 * tax currency and the invoice has none, they are added.
 *
 * <p>Inputs are never written: quantities, prices, percentages of the lines, allowance and charge amounts, prepaid
 * and rounding amounts, the rate, and anything the tenant's records feed. A derived value that a record feeds, or
 * that an earlier step already decided, and that disagrees with the calculation means the chain cannot be made
 * consistent without changing an input: then nothing is proposed. A derived value that the rule lets differ by a
 * slack is left alone while it stays within it.
 */
final class Arithmetic {
    private static final BigDecimal NONE = BigDecimal.ZERO, SLACK = new BigDecimal("0.02");
    /** The document reference that carries the total with tax in AED (PINT AE). */
    private static final String AED_TOTAL = "aedtotal-incl-vat";

    private final Map<String, String> work, before;
    private final Set<String> fixed = new LinkedHashSet<>();
    private final Set<String> proven = new LinkedHashSet<>();
    private final List<Op> out = new ArrayList<>();
    private final Checker checker;
    private final List<Finding> failing;
    private boolean blocked;

    private Arithmetic(Evidence ev, InvoiceDoc original, InvoiceDoc doc, List<Op> taken, Checker checker, List<Finding> failing) {
        this.work = new LinkedHashMap<>(doc.leaves());
        this.before = new LinkedHashMap<>(original.leaves());
        this.checker = checker;
        this.failing = failing;
        for (Op o : taken) {
            fixed.add(o.path());
            if (List.of("record", "document", "human").contains(o.proof().kind())) proven.add(o.path());
        }
        for (Evidence.Mapped m : ev.mapped(doc.docType())) if (m.ref() != null) fixed.add(m.path());
    }

    /** The changes that make the calculation consistent, each with the formula that proves it; empty when there are none or it cannot be done. */
    static List<Op> derive(Evidence ev, InvoiceDoc original, InvoiceDoc doc, List<Op> taken) {
        return derive(ev, original, doc, taken, null, List.of());
    }

    /**
     * @param checker  where the publisher's examples are read; null adds nothing new to the invoice
     * @param failing  the rules that fail on the invoice as it stands
     */
    static List<Op> derive(Evidence ev, InvoiceDoc original, InvoiceDoc doc, List<Op> taken, Checker checker, List<Finding> failing) {
        Arithmetic a = new Arithmetic(ev, original, doc, taken, checker, failing);
        a.run("/" + doc.docType(), doc.docType().equals("CreditNote"));
        return a.blocked ? List.of() : List.copyOf(a.out);
    }

    /**
     * What the tax breakdown has to say again once a line's category has been corrected. This is no part of the
     * calculation and no rule has to fail for it: it holds whoever proposed the correction.
     */
    static List<Op> restated(Evidence ev, InvoiceDoc original, InvoiceDoc doc, List<Op> taken) {
        Arithmetic a = new Arithmetic(ev, original, doc, taken, null, List.of());
        String root = "/" + doc.docType();
        List<String> lines = a.each(root, doc.docType().equals("CreditNote") ? "cac:CreditNoteLine" : "cac:InvoiceLine");
        for (String total : a.each(root, "cac:TaxTotal")) {
            for (String s : a.each(total, "cac:TaxSubtotal")) a.restate(s + "/cac:TaxCategory[1]", lines);
        }
        return List.copyOf(a.out);
    }

    private record Group(String category, BigDecimal percent) {
        boolean holds(String c, BigDecimal p) {
            return category.equals(c) && (percent == null ? p == null : p != null && percent.compareTo(p) == 0);
        }
    }

    private void run(String root, boolean credit) {
        String lineStep = credit ? "cac:CreditNoteLine" : "cac:InvoiceLine";
        String quantity = credit ? "cbc:CreditedQuantity[1]" : "cbc:InvoicedQuantity[1]";
        String dcc = work.get(root + "/cbc:DocumentCurrencyCode[1]"), tcc = work.get(root + "/cbc:TaxCurrencyCode[1]");
        String rate = root + "/cac:TaxExchangeRate[1]/cbc:CalculationRate[1]";
        boolean foreign = tcc != null && !tcc.equals(dcc) && num(rate) != null;
        // An invoice that came without a rate stated its tax-currency amounts as if the rate were one.
        if (foreign && Values.decimal(before.get(rate)) == null) before.put(rate, "1");

        // Lines.
        List<String> lines = each(root, lineStep);
        for (String l : lines) {
            String amount = l + "/cbc:LineExtensionAmount[1]", q = l + "/" + quantity;
            String price = l + "/cac:Price[1]/cbc:PriceAmount[1]", base = l + "/cac:Price[1]/cbc:BaseQuantity[1]";
            String adjust = adjustments(l);
            if (num(q) != null && num(price) != null && adjust != null) {
                BigDecimal b = num(base);
                String gross = q + " * " + price + (b != null && b.signum() != 0 ? " / " + base : "");
                node(amount, "round(" + gross + adjust + ", 2)", SLACK, false);
            }
            String percent = l + "/cac:Item[1]/cac:ClassifiedTaxCategory[1]/cbc:Percent[1]";
            if (num(percent) == null) continue;
            String tax = "round(" + amount + " * " + percent + " / 100, 2)";
            String ext = l + "/cac:ItemPriceExtension[1]";
            String lineTax = ext + "/cac:TaxTotal[1]/cbc:TaxAmount[1]", lineGross = ext + "/cbc:Amount[1]";
            for (String path : List.of(lineTax, lineGross)) {
                String currency = work.get(path + "/@currencyID");
                String formula = path.equals(lineTax) ? tax : amount + " + " + tax;
                if (currency == null || currency.equals(dcc)) node(path, path.equals(lineTax) ? formula : "round(" + formula + ", 2)", NONE, true);
                else if (foreign && currency.equals(tcc)) node(path, "round((" + formula + ") * " + rate + ", 2)", NONE, true);
            }
        }

        // Document totals.
        String totals = root + "/cac:LegalMonetaryTotal[1]";
        String lineTotal = totals + "/cbc:LineExtensionAmount[1]", allowanceTotal = totals + "/cbc:AllowanceTotalAmount[1]";
        String chargeTotal = totals + "/cbc:ChargeTotalAmount[1]", exclusive = totals + "/cbc:TaxExclusiveAmount[1]";
        String inclusive = totals + "/cbc:TaxInclusiveAmount[1]", payable = totals + "/cbc:PayableAmount[1]";
        if (!lines.isEmpty()) node(lineTotal, "round(sum(" + root + "/" + lineStep + "[*]/cbc:LineExtensionAmount[1]), 2)", NONE, false);
        List<String> allowances = new ArrayList<>(), charges = new ArrayList<>();
        List<String> documentLevel = each(root, "cac:AllowanceCharge");
        for (String ac : documentLevel) {
            String indicator = work.get(ac + "/cbc:ChargeIndicator[1]"), amount = ac + "/cbc:Amount[1]";
            if (num(amount) == null || indicator == null) continue;
            if (indicator.strip().equals("true")) charges.add(amount);
            else if (indicator.strip().equals("false")) allowances.add(amount);
        }
        if (!allowances.isEmpty()) node(allowanceTotal, "round(" + String.join(" + ", allowances) + ", 2)", NONE, false);
        if (!charges.isEmpty()) node(chargeTotal, "round(" + String.join(" + ", charges) + ", 2)", NONE, false);
        if (num(lineTotal) != null) {
            node(exclusive, "round(" + lineTotal + (num(chargeTotal) != null ? " + " + chargeTotal : "")
                    + (num(allowanceTotal) != null ? " - " + allowanceTotal : "") + ", 2)", NONE, false);
        }

        // Tax breakdown, in the document currency.
        String main = null, other = null;
        for (String t : each(root, "cac:TaxTotal")) {
            String currency = work.get(t + "/cbc:TaxAmount[1]/@currencyID");
            boolean breakdown = !each(t, "cac:TaxSubtotal").isEmpty();
            if (main == null && breakdown && (currency == null || currency.equals(dcc))) main = t;
            else if (foreign && other == null && tcc.equals(currency)) other = t;
        }
        if (main == null) return;
        List<String> subtotals = each(main, "cac:TaxSubtotal");
        Map<String, List<String>> members = members(root, lines, documentLevel, subtotals);
        if (members == null) {
            blocked = true;
            return;
        }
        for (String s : subtotals) {
            String taxable = s + "/cbc:TaxableAmount[1]", percent = s + "/cac:TaxCategory[1]/cbc:Percent[1]";
            String slack = "S".equals(text(s + "/cac:TaxCategory[1]/cbc:ID[1]")) ? "0.02" : "0";
            List<String> terms = members.get(s);
            StringBuilder sum = new StringBuilder();
            for (String term : terms) {
                boolean minus = term.startsWith("-");
                String path = minus ? term.substring(1) : term;
                sum.append(sum.isEmpty() ? (minus ? "-" : "") : (minus ? " - " : " + ")).append(path);
            }
            node(taxable, "round(" + sum + ", 2)", new BigDecimal(slack), false);
            if (num(percent) != null) node(s + "/cbc:TaxAmount[1]", "round(" + taxable + " * " + percent + " / 100, 2)", new BigDecimal(slack), false);
        }
        String taxTotal = main + "/cbc:TaxAmount[1]";
        node(taxTotal, "round(sum(" + main + "/cac:TaxSubtotal[*]/cbc:TaxAmount[1]), 2)", NONE, false);
        if (num(exclusive) != null) node(inclusive, "round(" + exclusive + " + " + taxTotal + ", 2)", NONE, false);
        if (num(inclusive) != null) {
            String prepaid = totals + "/cbc:PrepaidAmount[1]", rounding = totals + "/cbc:PayableRoundingAmount[1]";
            node(payable, "round(" + inclusive + (num(prepaid) != null ? " - " + prepaid : "")
                    + (num(rounding) != null ? " + " + rounding : "") + ", 2)", NONE, false);
        }

        // The same totals in the tax currency.
        if (!foreign) return;
        String converted = "round(" + taxTotal + " * " + rate + ", 2)";
        if (other != null) {
            node(other + "/cbc:TaxAmount[1]", converted, NONE, true);
        } else if (num(taxTotal) != null) {
            // A rule that fails asks for an amount in the tax currency: the tax total, said again in that currency.
            Finding wants = failing.stream().filter(f -> f.test() != null && f.test().contains("@currencyID")
                    && Checker.literals(f.test()).contains(tcc.strip())).findFirst().orElse(null);
            String amount = root + "/cac:TaxTotal[" + (each(root, "cac:TaxTotal").size() + 1) + "]/cbc:TaxAmount[1]";
            if (wants != null) {
                add(amount, eval(converted, work, amount), Proof.compute(converted));
                add(amount + "/@currencyID", tcc.strip(), Proof.rule(wants.ruleId()));
            }
        }
        boolean stated = false;
        List<String> references = each(root, "cac:AdditionalDocumentReference");
        for (String ref : references) {
            if (!AED_TOTAL.equals(text(ref + "/cbc:DocumentTypeCode[1]"))) continue;
            stated = true;
            if (num(inclusive) != null) node(ref + "/cbc:DocumentDescription[1]", "round(" + inclusive + " * " + rate + ", 2)", NONE, true);
        }
        Finding wants = failing.stream().filter(f -> f.test() != null && f.test().contains(AED_TOTAL)).findFirst().orElse(null);
        if (stated || wants == null || checker == null || num(inclusive) == null) return;
        // The total with tax in the tax currency travels in a reference of its own kind. The rule names the kind
        // and the total follows from the rate. The reference's own identifier is fixed by no rule: it is the one
        // the publisher's examples write, when they all write the same.
        String ref = root + "/cac:AdditionalDocumentReference[" + (references.size() + 1) + "]";
        String total = "round(" + inclusive + " * " + rate + ", 2)";
        Set<String> ids = checker.written(ref + "/cbc:ID[1]", Map.of("/cbc:DocumentTypeCode[1]", AED_TOTAL));
        if (ids == null || ids.size() != 1) return;
        add(ref + "/cbc:ID[1]", ids.iterator().next(), Proof.example());
        add(ref + "/cbc:DocumentTypeCode[1]", AED_TOTAL, Proof.rule(wants.ruleId()));
        add(ref + "/cbc:DocumentDescription[1]", eval(total, work, ref), Proof.compute(total));
    }

    /**
     * The breakdown says again what the lines of its category say about the category. Where every line of the
     * category states the same reason for an exemption and one of them came to state it through a proven change,
     * the breakdown follows.
     */
    private void restate(String category, List<String> lines) {
        Group g = group(work, category);
        if (g == null) return;
        List<String> of = lines.stream().map(l -> l + "/cac:Item[1]/cac:ClassifiedTaxCategory[1]")
                .filter(c -> g.holds(text(c + "/cbc:ID[1]"), num(c + "/cbc:Percent[1]"))).toList();
        for (String leaf : List.of("/cbc:TaxExemptionReasonCode[1]", "/cbc:TaxExemptionReason[1]")) {
            String value = of.isEmpty() ? null : text(of.get(0) + leaf);
            if (value == null || value.isEmpty() || of.stream().anyMatch(c -> !value.equals(text(c + leaf)))) continue;
            if (of.stream().noneMatch(c -> proven.contains(c + leaf)) || value.equals(text(category + leaf))) continue;
            if (!work.containsKey(category + leaf)) {
                add(category + leaf, value, Proof.breakdown());
            } else if (!fixed.contains(category + leaf)) {
                work.put(category + leaf, value);
                out.add(Op.set(category + leaf, value, Proof.breakdown()));
            }
        }
    }

    /** A value the invoice does not have yet. */
    private void add(String path, Object value, Proof proof) {
        if (blocked || value == null || work.containsKey(path)) return;
        String text = value instanceof BigDecimal d ? d.toPlainString() : value.toString();
        work.put(path, text);
        out.add(Op.add(path, text, proof));
    }

    /** The line's own charges and allowances as "+ a - b", or null when one of them cannot be read. */
    private String adjustments(String line) {
        StringBuilder out = new StringBuilder();
        for (String ac : each(line, "cac:AllowanceCharge")) {
            String indicator = text(ac + "/cbc:ChargeIndicator[1]"), amount = ac + "/cbc:Amount[1]";
            if (num(amount) == null || indicator == null) return null;
            if (indicator.equals("true")) out.append(" + ").append(amount);
            else if (indicator.equals("false")) out.append(" - ").append(amount);
            else return null;
        }
        return out.toString();
    }

    /**
     * For every subtotal of the breakdown, the amounts it sums: the lines and document-level allowances ("-") and
     * charges of its category and rate. Every line and every taxed allowance or charge must fall in exactly one
     * subtotal and every subtotal must have something in it, or the breakdown does not follow from the lines and
     * null is returned. One repair is made first: a subtotal whose lines all moved to another rate through an
     * earlier, proven change follows them to that rate.
     */
    private Map<String, List<String>> members(String root, List<String> lines, List<String> documentLevel, List<String> subtotals) {
        Map<String, String> sources = new LinkedHashMap<>(); // address of the category -> amount it adds (with sign)
        for (String l : lines) sources.put(l + "/cac:Item[1]/cac:ClassifiedTaxCategory[1]", l + "/cbc:LineExtensionAmount[1]");
        for (String ac : documentLevel) {
            String category = ac + "/cac:TaxCategory[1]";
            if (text(category + "/cbc:ID[1]") == null) continue;
            String indicator = text(ac + "/cbc:ChargeIndicator[1]");
            if (!"true".equals(indicator) && !"false".equals(indicator)) return null;
            sources.put(category, ("false".equals(indicator) ? "-" : "") + ac + "/cbc:Amount[1]");
        }
        for (String s : subtotals) {
            String category = s + "/cac:TaxCategory[1]", percent = category + "/cbc:Percent[1]";
            Group now = group(work, category);
            if (now == null || sources.keySet().stream().anyMatch(c -> now.holds(text(c + "/cbc:ID[1]"), num(c + "/cbc:Percent[1]")))) continue;
            Group then = group(before, category);
            if (then == null || then.percent() == null) continue;
            List<String> moved = sources.keySet().stream().filter(c -> then.holds(before.get(c + "/cbc:ID[1]"), Values.decimal(before.get(c + "/cbc:Percent[1]")))).toList();
            if (moved.isEmpty()) continue;
            BigDecimal to = num(moved.get(0) + "/cbc:Percent[1]");
            boolean all = to != null && moved.stream().allMatch(c -> {
                BigDecimal p = num(c + "/cbc:Percent[1]");
                return p != null && p.compareTo(to) == 0 && !Values.same(before.get(c + "/cbc:Percent[1]"), work.get(c + "/cbc:Percent[1]"));
            });
            boolean free = subtotals.stream().noneMatch(o -> o != s && group(work, o + "/cac:TaxCategory[1]") != null
                    && group(work, o + "/cac:TaxCategory[1]").holds(now.category(), to));
            if (all && free) node(percent, moved.get(0) + "/cbc:Percent[1]", NONE, false);
        }
        Map<String, List<String>> out = new LinkedHashMap<>();
        for (String s : subtotals) out.put(s, new ArrayList<>());
        for (Map.Entry<String, String> source : sources.entrySet()) {
            String c = source.getKey();
            List<String> in = subtotals.stream().filter(s -> {
                Group g = group(work, s + "/cac:TaxCategory[1]");
                return g != null && g.holds(text(c + "/cbc:ID[1]"), num(c + "/cbc:Percent[1]"));
            }).toList();
            if (in.size() != 1) return null;
            out.get(in.get(0)).add(source.getValue());
        }
        return out.values().stream().anyMatch(List::isEmpty) ? null : out;
    }

    private static Group group(Map<String, String> leaves, String category) {
        String id = leaves.get(category + "/cbc:ID[1]");
        if (id == null || id.isBlank()) return null;
        return new Group(id.strip(), Values.decimal(leaves.get(category + "/cbc:Percent[1]")));
    }

    /**
     * Recomputes one derived value. A value a rule checks moves when it is off by more than the rule's slack. A
     * value no rule checks (kept) moves only when the original invoice held exactly this formula.
     */
    private void node(String path, String expr, BigDecimal slack, boolean kept) {
        if (blocked) return;
        BigDecimal now = num(path);
        if (now == null) return;
        BigDecimal value = eval(expr, work, path);
        if (value == null || value.compareTo(now) == 0) return;
        if (kept) {
            BigDecimal was = Values.decimal(before.get(path)), then = eval(expr, before, path);
            if (was == null || then == null || then.compareTo(was) != 0) return;
        } else if (value.subtract(now).abs().compareTo(slack) <= 0) {
            return;
        }
        if (fixed.contains(path)) {
            blocked = true;
            return;
        }
        work.put(path, value.toPlainString());
        out.add(Op.set(path, value.toPlainString(), Proof.compute(expr)));
    }

    private static BigDecimal eval(String expr, Map<String, String> leaves, String target) {
        Map<String, String> others = new LinkedHashMap<>(leaves);
        others.remove(target);
        try {
            return Expr.eval(expr, others).value();
        } catch (IllegalArgumentException e) {
            return null;
        }
    }

    /** The addresses of a repeating child, in order: parent/step[1], parent/step[2], ... */
    private List<String> each(String parent, String step) {
        List<String> out = new ArrayList<>();
        for (int n = 1; ; n++) {
            String at = parent + "/" + step + "[" + n + "]";
            if (work.keySet().stream().noneMatch(k -> k.equals(at) || k.startsWith(at + "/"))) return out;
            out.add(at);
        }
    }

    private BigDecimal num(String path) {
        return Values.decimal(work.get(path));
    }

    private String text(String path) {
        String t = work.get(path);
        return t == null ? null : t.strip();
    }
}
