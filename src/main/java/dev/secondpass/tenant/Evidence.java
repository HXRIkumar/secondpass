package dev.secondpass.tenant;

import com.fasterxml.jackson.databind.JsonNode;
import dev.secondpass.doc.InvoiceDoc;

import java.time.LocalDate;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * The records and documents that belong to one invoice, found by following the tenant's declared links
 * from the invoice number. Records of other customers live in the same files; they are never part of this
 * set, so a value copied from one of them cannot be given a valid proof.
 */
public final class Evidence {
    /** A linked record. {@code ref} is {@code type:key}. */
    public record Rec(String type, String key, JsonNode data, String authority) {
        public String ref() { return type + ":" + key; }
    }

    /**
     * What the tenant's field map says an invoice value should be, and where that comes from. {@code rivals} is set
     * when several versions of the record are valid on the invoice date and disagree on this field: the values they
     * give. The records then prove none of them.
     */
    public record Mapped(String path, Connector.MapEntry entry, String ref, String field, String raw, String value, String error,
                         List<String> rivals) {
        public Mapped(String path, Connector.MapEntry entry, String ref, String field, String raw, String value, String error) {
            this(path, entry, ref, field, raw, value, error, null);
        }
    }

    private final Connector connector;
    private final Map<String, Rec> records = new LinkedHashMap<>();
    private final Map<String, Tenant.Doc> documents = new LinkedHashMap<>();
    private final List<String> notes = new ArrayList<>();
    private List<Mapped> mapped;

    private Tenant tenant;

    private Evidence(Connector connector) {
        this.connector = connector;
    }

    public static Evidence link(Tenant tenant, InvoiceDoc invoice) {
        Connector c = tenant.connector();
        Evidence ev = new Evidence(c);
        ev.tenant = tenant;
        Connector.InvoiceKey ik = c.invoiceKey();
        String keyPath = canonical(ik.path(), invoice.docType());
        String number = invoice.exists(keyPath) ? invoice.get(keyPath) : null;
        if (number == null || number.isBlank()) {
            ev.notes.add("The invoice has no number at " + keyPath + ", so no records could be linked.");
            return ev;
        }
        List<JsonNode> roots = tenant.records(ik.record()).stream()
                .filter(r -> number.strip().equals(text(r.get(ik.field())))).toList();
        if (roots.isEmpty()) {
            ev.notes.add("No " + ik.record() + " record has " + ik.field() + " = " + number + ".");
            return ev;
        }
        if (roots.stream().anyMatch(r -> !r.equals(roots.get(0)))) {
            // Two different records under one number: which of them this invoice is cannot be read off the data.
            ev.notes.add(roots.size() + " " + ik.record() + " records share the number " + number
                    + " and differ, so none of them is used. A person has to say which one this invoice is.");
            return ev;
        }
        JsonNode root = roots.get(0);
        String rootKey = text(root.get(c.recordTypes().get(ik.record()).key()));
        Deque<Rec> queue = new ArrayDeque<>();
        Rec rootRec = new Rec(ik.record(), rootKey, root, c.recordAuthority(ik.record()));
        ev.records.put(rootRec.ref(), rootRec);
        queue.add(rootRec);
        List<LocalDate> dates = ev.issueDates(invoice, rootRec);
        if (dates.isEmpty()) ev.notes.add("The issue date could not be read, so dated record versions could not be chosen.");

        while (!queue.isEmpty()) {
            Rec rec = queue.poll();
            Connector.RecordType type = c.recordTypes().get(rec.type());
            if (type == null || type.links() == null) continue;
            for (Map.Entry<String, String> link : type.links().entrySet()) {
                String target = link.getValue();
                Connector.RecordType targetType = c.recordTypes().get(target);
                String pointer = read(rec.data(), link.getKey());
                if (targetType == null || pointer == null) continue;
                List<JsonNode> hits = tenant.records(target).stream()
                        .filter(r -> pointer.equals(text(r.get(targetType.key())))).toList();
                List<JsonNode> valid = hits.stream().filter(r -> dates.stream().allMatch(d -> validOn(r, d))).toList();
                if (hits.size() > 1 && dates.isEmpty()) {
                    ev.notes.add(target + " " + pointer + " has " + hits.size() + " dated versions and the invoice date is unreadable.");
                }
                if (hits.stream().anyMatch(r -> !valid.contains(r) && dates.stream().anyMatch(d -> validOn(r, d)))) {
                    // The invoice's own date may be the mistake. A version it picks and the record's date does not
                    // is not evidence about this invoice.
                    ev.notes.add("The invoice is dated " + dates.get(0) + " and its record " + dates.get(1) + ", and the two dates pick different versions of "
                            + target + " " + pointer + ". None is used until the date is settled.");
                    continue;
                }
                if (valid.isEmpty() && !hits.isEmpty()) {
                    ev.notes.add("No version of " + target + " " + pointer + " is valid on " + dates.get(0) + ".");
                }
                if (valid.size() > 1) {
                    ev.notes.add(valid.size() + " versions of " + target + " " + pointer + " are valid on " + dates.get(0) + ".");
                }
                int n = 0;
                for (JsonNode hit : valid) {
                    String ref = target + ":" + pointer + (n == 0 ? "" : "#" + (n + 1));
                    n++;
                    if (ev.records.containsKey(ref)) continue;
                    Rec next = new Rec(target, pointer, hit, c.recordAuthority(target));
                    ev.records.put(ref, next);
                    queue.add(next);
                }
            }
        }
        for (Tenant.Doc d : tenant.documents()) {
            boolean linked = d.about().entrySet().stream().anyMatch(a -> ev.records.values().stream().anyMatch(r ->
                    r.key().equals(a.getValue())
                            && (r.type().equals(a.getKey()) || c.recordTypes().get(r.type()).key().equals(a.getKey()))));
            if (linked) ev.documents.put(d.id(), d);
        }
        return ev;
    }

    /** The date the invoice carries and the date the company's own record gives it: one date when they agree. */
    private List<LocalDate> issueDates(InvoiceDoc invoice, Rec root) {
        List<LocalDate> out = new ArrayList<>();
        String path = "/" + invoice.docType() + "/cbc:IssueDate[1]";
        try {
            if (invoice.exists(path)) out.add(LocalDate.parse(invoice.get(path).strip()));
        } catch (RuntimeException ignored) {
            // the tenant's own data may still give it
        }
        for (Connector.MapEntry e : connector.fieldMap()) {
            if (!canonical(e.path(), invoice.docType()).equals(path)) continue;
            try {
                String field = e.from().substring(e.from().indexOf('.') + 1);
                LocalDate kept = LocalDate.parse(Transforms.apply(e.via(), read(root.data(), field), connector.lookups()));
                if (!out.contains(kept)) out.add(kept);
            } catch (RuntimeException ignored) {
                // an unreadable record date leaves the invoice's own
            }
            break;
        }
        return out;
    }

    private static boolean validOn(JsonNode row, LocalDate date) {
        try {
            String from = text(row.get("valid_from"));
            String to = text(row.get("valid_to"));
            if (from != null && !from.isBlank() && LocalDate.parse(from).isAfter(date)) return false;
            return to == null || to.isBlank() || !LocalDate.parse(to).isBefore(date);
        } catch (RuntimeException e) {
            return true;
        }
    }

    public Connector connector() { return connector; }

    public Map<String, Rec> records() { return records; }

    /**
     * The records a document is filed under, out of this record and the records it names through the connector's
     * declared links: an invoice record names its customer and its contract, so their papers speak for it too.
     * The other way round does not hold. A paper filed under one invoice says nothing about the customer.
     */
    public List<Rec> filedUnder(Tenant.Doc d, Rec rec) {
        List<Rec> out = new ArrayList<>();
        if (about(d, rec.type(), rec.key())) out.add(rec);
        Connector.RecordType type = connector.recordTypes().get(rec.type());
        if (type == null || type.links() == null) return out;
        for (Map.Entry<String, String> link : type.links().entrySet()) {
            String pointer = read(rec.data(), link.getKey());
            Rec named = pointer == null ? null : records.get(link.getValue() + ":" + pointer);
            if (named != null && about(d, named.type(), named.key())) out.add(named);
        }
        return out;
    }

    private boolean about(Tenant.Doc d, String type, String key) {
        Connector.RecordType t = connector.recordTypes().get(type);
        return d.about().entrySet().stream().anyMatch(a -> a.getValue().equals(key)
                && (a.getKey().equals(type) || t != null && a.getKey().equals(t.key())));
    }

    public Map<String, Tenant.Doc> documents() { return documents; }

    public List<String> notes() { return notes; }

    /** The linked record of a type, when exactly one is linked. */
    public Rec only(String type) {
        List<Rec> hits = records.values().stream().filter(r -> r.type().equals(type)).toList();
        return hits.size() == 1 ? hits.get(0) : null;
    }

    /** Every invoice value the field map defines for this invoice, computed from the linked records. */
    public List<Mapped> mapped(String docType) {
        if (mapped != null) return mapped;
        List<Mapped> fromRecords = new ArrayList<>();
        for (Connector.MapEntry e : connector.fieldMap()) if (!perElementConstant(e)) fromRecords.addAll(mapped(e, docType));
        List<Mapped> out = new ArrayList<>();
        for (Connector.MapEntry e : connector.fieldMap()) {
            if (!perElementConstant(e)) {
                out.addAll(mapped(e, docType));
                continue;
            }
            // A constant on a repeated element (every line's code list, say) is written once for each
            // element that the record-backed entries of the same repeated element produce.
            if (docType != null && !e.path().startsWith("/" + docType + "/")) continue;
            int star = e.path().indexOf("[*]");
            if (e.path().indexOf("[*]", star + 3) >= 0) continue;
            String stem = canonical(e.path().substring(0, star), docType);
            stem = stem.substring(0, stem.length() - "[1]".length()) + "[";
            java.util.TreeSet<Integer> indexes = new java.util.TreeSet<>();
            for (Mapped m : fromRecords) {
                if (!m.path().startsWith(stem)) continue;
                int close = m.path().indexOf(']', stem.length());
                if (close > stem.length() && m.path().substring(stem.length(), close).chars().allMatch(Character::isDigit)) {
                    indexes.add(Integer.parseInt(m.path().substring(stem.length(), close)));
                }
            }
            for (int i : indexes) {
                out.add(new Mapped(canonical(e.path().replace("[*]", "[" + i + "]"), docType), e, null, null, null, Transforms.arg(e.via()), null));
            }
        }
        mapped = out;
        return out;
    }

    private static boolean perElementConstant(Connector.MapEntry e) {
        return e.via() != null && Transforms.name(e.via()).equals("const") && e.path().contains("[*]");
    }

    /**
     * How the company writes this field: the distinct values the entry gives across all of its records of that
     * type. Used to see the form a value takes here (eight digits, two letters and a number), never as a source
     * of values.
     */
    public List<String> peers(Connector.MapEntry e) {
        Set<String> out = new LinkedHashSet<>();
        String via = e.via() == null ? "identity" : e.via();
        if (tenant == null || e.from() == null || e.from().indexOf('.') < 0) return List.of();
        String type = e.from().substring(0, e.from().indexOf('.'));
        String pattern = e.from().substring(e.from().indexOf('.') + 1);
        for (JsonNode data : tenant.records(type)) {
            List<List<Integer>> bindings = new ArrayList<>();
            expand(data, pattern, new ArrayList<>(), bindings);
            for (List<Integer> idx : bindings) {
                try {
                    String value = Transforms.apply(via, read(data, fill(pattern, idx, 0)), connector.lookups());
                    if (value != null && !value.isBlank()) out.add(value.strip());
                } catch (Transforms.Failed f) {
                    // a value the mapping cannot read says nothing about the form
                }
            }
        }
        return List.copyOf(out);
    }

    /** The invoice values one field-map entry (which need not be in the tenant's map) gives for this invoice. */
    public List<Mapped> mapped(Connector.MapEntry e, String docType) {
        List<Mapped> out = new ArrayList<>();
        // An entry written for another document type (a credit note's lines, say) says nothing about this one.
        if (docType != null && !e.path().startsWith("/" + docType + "/")) return out;
        String via = e.via() == null ? "identity" : e.via();
        if (Transforms.name(via).equals("const")) {
            if (e.path().contains("[*]")) return out;
            out.add(new Mapped(canonical(e.path(), docType), e, null, null, null, Transforms.arg(via), null));
            return out;
        }
        if (e.from() == null || e.from().indexOf('.') < 0) return out;
        String type = e.from().substring(0, e.from().indexOf('.'));
        String pattern = e.from().substring(e.from().indexOf('.') + 1);
        List<Rec> versions = records.values().stream().filter(r -> r.type().equals(type)).toList();
        if (versions.isEmpty() || versions.stream().anyMatch(v -> !v.key().equals(versions.get(0).key()))) return out;
        List<Mapped> first = fromRecord(e, versions.get(0), pattern, via, docType);
        if (versions.size() == 1) return first;
        // Several versions of the record are valid on the invoice date. Where they agree the record still speaks;
        // where they differ it proves nothing and a person has to choose.
        List<List<Mapped>> others = versions.stream().skip(1).map(v -> fromRecord(e, v, pattern, via, docType)).toList();
        for (Mapped m : first) {
            Set<String> values = new LinkedHashSet<>();
            values.add(m.value() == null ? "" : m.value().strip());
            for (List<Mapped> other : others) {
                values.add(other.stream().filter(o -> o.path().equals(m.path()) && o.value() != null).map(o -> o.value().strip())
                        .findFirst().orElse(""));
            }
            if (values.size() == 1) {
                out.add(m);
                continue;
            }
            String said = values.stream().map(v -> v.isEmpty() ? "nothing" : "'" + v + "'").collect(Collectors.joining(", "));
            out.add(new Mapped(m.path(), e, m.ref(), m.field(), null, null, versions.size() + " versions of " + m.ref()
                    + " are valid on the invoice date and give " + said + " for " + m.field() + ".", List.copyOf(values)));
        }
        return out;
    }

    private List<Mapped> fromRecord(Connector.MapEntry e, Rec rec, String pattern, String via, String docType) {
        List<Mapped> out = new ArrayList<>();
        List<List<Integer>> bindings = new ArrayList<>();
        expand(rec.data(), pattern, new ArrayList<>(), bindings);
        for (List<Integer> idx : bindings) {
            String field = fill(pattern, idx, 0);
            String path = canonical(fill(e.path(), idx, 1), docType);
            String raw = read(rec.data(), field);
            try {
                out.add(new Mapped(path, e, rec.ref(), field, raw, Transforms.apply(via, raw, connector.lookups()), null));
            } catch (Transforms.Failed f) {
                out.add(new Mapped(path, e, rec.ref(), field, raw, null, f.getMessage()));
            }
        }
        return out;
    }

    /** Lists every index combination that the {@code [*]} steps of a field pattern take in this record. */
    private static void expand(JsonNode node, String pattern, List<Integer> sofar, List<List<Integer>> out) {
        int star = pattern.indexOf("[*]");
        if (star < 0) {
            out.add(List.copyOf(sofar));
            return;
        }
        JsonNode array = node(node, pattern.substring(0, star));
        if (array == null || !array.isArray()) return;
        String rest = pattern.substring(star + 3);
        if (rest.startsWith(".")) rest = rest.substring(1);
        for (int i = 0; i < array.size(); i++) {
            sofar.add(i);
            expand(array.get(i), rest, sofar, out);
            sofar.remove(sofar.size() - 1);
        }
    }

    private static String fill(String pattern, List<Integer> idx, int base) {
        StringBuilder sb = new StringBuilder();
        int at = 0, n = 0;
        while (true) {
            int star = pattern.indexOf("[*]", at);
            if (star < 0 || n >= idx.size()) break;
            sb.append(pattern, at, star).append('[').append(idx.get(n++) + base).append(']');
            at = star + 3;
        }
        return sb.append(pattern.substring(at)).toString();
    }

    /** Reads {@code a.b[0].c} from a record as text. Null when absent or JSON null. */
    public static String read(JsonNode data, String field) {
        return text(node(data, field));
    }

    private static JsonNode node(JsonNode data, String field) {
        JsonNode cur = data;
        if (field.isEmpty()) return cur;
        for (String step : field.split("\\.")) {
            if (cur == null) return null;
            String name = step;
            Integer index = null;
            int br = step.indexOf('[');
            if (br >= 0 && step.endsWith("]")) {
                try {
                    index = Integer.parseInt(step.substring(br + 1, step.length() - 1));
                } catch (NumberFormatException e) {
                    return null;
                }
                name = step.substring(0, br);
            }
            if (!name.isEmpty()) cur = cur.get(name);
            if (index != null && cur != null) cur = cur.get(index);
        }
        return cur;
    }

    public static String text(JsonNode n) {
        if (n == null || n.isNull() || n.isMissingNode()) return null;
        if (n.isContainerNode()) return n.toString();
        return n.asText();
    }

    /** Turns a field-map style address into the indexed form the invoice uses. */
    public static String canonical(String path, String docType) {
        String[] steps = path.substring(1).split("/");
        StringBuilder sb = new StringBuilder("/").append(docType == null ? steps[0] : docType);
        for (int i = 1; i < steps.length; i++) {
            String s = steps[i];
            sb.append('/').append(s);
            if (!s.startsWith("@") && !s.endsWith("]")) sb.append("[1]");
        }
        return sb.toString();
    }
}
