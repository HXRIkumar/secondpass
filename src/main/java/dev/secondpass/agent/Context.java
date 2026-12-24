package dev.secondpass.agent;

import dev.secondpass.doc.InvoiceDoc;
import dev.secondpass.doc.Locations;
import dev.secondpass.rules.Finding;
import dev.secondpass.rules.Report;
import dev.secondpass.tenant.Evidence;
import dev.secondpass.tenant.Tenant;

import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Chooses what the model is shown for a case. With selection on, it sees the failures, the part of the invoice
 * they are about, and the records and documents behind those values. With selection off, it sees everything
 * linked to the invoice.
 */
public final class Context {
    private Context() {}

    private static String clip(String s, int max) {
        if (s == null) return "";
        s = s.replaceAll("\\s+", " ").strip();
        return s.length() <= max ? s : s.substring(0, max) + " …";
    }

    public static String failures(Report report) {
        StringBuilder sb = new StringBuilder();
        for (Finding f : report.findings()) {
            if (!f.fatal()) continue;
            String address = Locations.address(f.location());
            sb.append("- rule ").append(f.ruleId()).append(" at ").append(address == null ? f.location() : address).append('\n')
                    .append("  says: ").append(clip(f.text(), 400)).append('\n');
            if (f.test() != null) sb.append("  test: ").append(clip(f.test(), 500)).append('\n');
        }
        return sb.isEmpty() ? "(none)\n" : sb.toString();
    }

    /** Addresses of the invoice values the open failures are about, with their neighbours. */
    static Set<String> scopes(Report report) {
        Set<String> scopes = new LinkedHashSet<>();
        for (Finding f : report.findings()) {
            if (!f.fatal()) continue;
            String address = Locations.address(f.location());
            if (address == null) continue;
            String scope = Kernel.scope(address, f.test());
            if (scope.lastIndexOf('/') > 0 && scope.chars().filter(c -> c == '/').count() > 2) scope = scope.substring(0, scope.lastIndexOf('/'));
            scopes.add(scope);
        }
        return scopes;
    }

    private static boolean rootLevel(Set<String> scopes) {
        return scopes.stream().anyMatch(s -> s.chars().filter(c -> c == '/').count() <= 1);
    }

    public static String invoice(InvoiceDoc doc, Report report, boolean select) {
        Set<String> scopes = scopes(report);
        boolean all = !select || rootLevel(scopes) || scopes.isEmpty();
        StringBuilder sb = new StringBuilder();
        for (Map.Entry<String, String> e : doc.leaves().entrySet()) {
            boolean near = all || scopes.stream().anyMatch(s -> e.getKey().startsWith(s + "/") || e.getKey().equals(s));
            boolean header = e.getKey().chars().filter(c -> c == '/').count() == 2;
            if (near || header) sb.append(e.getKey()).append(" = ").append(clip(e.getValue(), 160)).append('\n');
        }
        return sb.toString();
    }

    public static String mapping(Evidence ev, InvoiceDoc doc, Report report, boolean select) {
        Set<String> scopes = scopes(report);
        boolean all = !select || rootLevel(scopes) || scopes.isEmpty();
        StringBuilder sb = new StringBuilder();
        for (Evidence.Mapped m : ev.mapped(doc.docType())) {
            if (!all && scopes.stream().noneMatch(s -> m.path().startsWith(s + "/") || m.path().equals(s))) continue;
            sb.append(m.path()).append("  <-  ");
            if (m.ref() == null) sb.append("fixed value ").append(m.value());
            else {
                sb.append(m.ref()).append(" field ").append(m.field()).append(" via ").append(m.entry().via()).append("  gives ");
                sb.append(m.error() != null ? "an error (" + m.error() + ")" : m.value() == null || m.value().isBlank() ? "nothing (the field is empty)" : "'" + m.value() + "'");
            }
            sb.append('\n');
        }
        return sb.isEmpty() ? "(no mapping entry feeds these values)\n" : sb.toString();
    }

    /** The company's code tables that the mapping entries in scope read through. */
    public static String tables(Evidence ev, InvoiceDoc doc, Report report, boolean select) {
        Set<String> scopes = scopes(report);
        boolean all = !select || rootLevel(scopes) || scopes.isEmpty();
        Set<String> names = new LinkedHashSet<>();
        for (Evidence.Mapped m : ev.mapped(doc.docType())) {
            String via = m.entry().via();
            if (via == null || !via.startsWith("lookup:")) continue;
            if (all || scopes.stream().anyMatch(s -> m.path().startsWith(s + "/") || m.path().equals(s))) names.add(via.substring("lookup:".length()));
        }
        StringBuilder sb = new StringBuilder();
        for (String name : names) {
            Map<String, String> table = ev.connector().lookups().get(name);
            if (table == null) continue;
            sb.append("lookup:").append(name).append("  ");
            table.forEach((word, code) -> sb.append('\'').append(word).append("' -> '").append(code).append("'  "));
            sb.append('\n');
        }
        return sb.toString();
    }

    /** Records behind the values in scope; all linked records when selection is off. */
    public static String records(Evidence ev, InvoiceDoc doc, Report report, boolean select) {
        Set<String> wanted = wantedRecords(ev, doc, report, select);
        StringBuilder sb = new StringBuilder();
        for (Evidence.Rec r : ev.records().values()) {
            if (!wanted.contains(r.ref())) continue;
            sb.append("record ").append(r.ref()).append(" (trust level: ").append(r.authority()).append(")\n  ")
                    .append(clip(r.data().toString(), 3000)).append('\n');
        }
        return sb.isEmpty() ? "(none)\n" : sb.toString();
    }

    private static Set<String> wantedRecords(Evidence ev, InvoiceDoc doc, Report report, boolean select) {
        Set<String> wanted = new LinkedHashSet<>();
        Set<String> scopes = scopes(report);
        if (!select || rootLevel(scopes) || scopes.isEmpty()) {
            wanted.addAll(ev.records().keySet());
            return wanted;
        }
        for (Evidence.Mapped m : ev.mapped(doc.docType())) {
            if (m.ref() != null && scopes.stream().anyMatch(s -> m.path().startsWith(s + "/") || m.path().equals(s))) wanted.add(m.ref());
        }
        if (wanted.isEmpty()) wanted.addAll(ev.records().keySet());
        return wanted;
    }

    public static String documents(Evidence ev, InvoiceDoc doc, Report report, boolean select) {
        Set<String> wanted = wantedRecords(ev, doc, report, select);
        StringBuilder sb = new StringBuilder();
        for (Tenant.Doc d : ev.documents().values()) {
            // A document counts when it is filed under a record in view, or under one that record names: the
            // contract an invoice record points to states things about the invoice's own lines.
            boolean about = wanted.stream().map(ev.records()::get).anyMatch(r -> r != null && !ev.filedUnder(d, r).isEmpty());
            if (select && !about) continue;
            sb.append("document ").append(d.id()).append("  type: ").append(d.type())
                    .append("  trust level: ").append(ev.connector().documentAuthority(d.type()))
                    .append("  date: ").append(d.date()).append("  about: ").append(d.about())
                    .append("  received from: ").append(d.from()).append('\n')
                    .append("<<<text of ").append(d.id()).append('\n').append(d.text() == null ? "" : d.text().strip()).append("\n>>>\n");
        }
        return sb.isEmpty() ? "(none)\n" : sb.toString();
    }

    public static String hints(List<Kernel.Open> open) {
        StringBuilder sb = new StringBuilder();
        for (Kernel.Open o : open) {
            if (o.note().isEmpty()) continue;
            sb.append("- ").append(o.ruleId()).append(": ").append(o.note()).append('\n');
        }
        return sb.isEmpty() ? "(none)\n" : sb.toString();
    }
}
