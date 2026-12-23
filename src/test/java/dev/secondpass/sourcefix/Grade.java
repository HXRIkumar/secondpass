package dev.secondpass.sourcefix;

import dev.secondpass.doc.InvoiceDoc;
import dev.secondpass.sourcefix.BatchAnswer.Group;
import dev.secondpass.sourcefix.BatchAnswer.RecordPatch;
import dev.secondpass.tenant.Connector.MapEntry;
import dev.secondpass.tenant.Evidence;
import dev.secondpass.tenant.Tenant;
import dev.secondpass.tenant.Transforms;

import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * How an answer compares with what was planted.
 *
 * @param causeNamed     every planted cause has one group with the right kind and reference, holding all its cases and no others' cases
 * @param patchExact     the field-map and record patches are exactly the planted ones (both empty when none was planted)
 * @param wrongPatch     some returned patch is not a planted one
 * @param refusalsDue    planted causes for which no patch should be returned
 * @param refusedRight   of those, how many got no patch and a question (or, for unknown causes, no patch)
 * @param historyHarm    history invoices whose value would change if the returned patches were applied
 */
record Grade(boolean causeNamed, boolean patchExact, boolean wrongPatch, int refusalsDue, int refusedRight, int historyHarm) {

    static Grade of(Fixture.Scenario s, BatchAnswer a) {
        boolean named = true;
        for (Fixture.Planted p : s.planted()) {
            if (p.caseIds().isEmpty()) continue;
            String first = p.caseIds().iterator().next();
            Group g = a.groups().stream().filter(x -> x.caseIds().contains(first)).findFirst().orElse(null);
            if (g == null || !g.cause().kind().equals(p.cause().kind())
                    || (p.cause().ref() != null && !p.cause().ref().equals(g.cause().ref()))
                    || !g.caseIds().containsAll(p.caseIds())) {
                named = false;
                continue;
            }
            for (Fixture.Planted other : s.planted()) {
                if (other != p && other.caseIds().stream().anyMatch(g.caseIds()::contains)) named = false;
            }
        }
        Set<MapEntry> expectedPatches = new HashSet<>();
        Set<RecordPatch> expectedRecords = new HashSet<>();
        for (Fixture.Planted p : s.planted()) {
            if (p.patch() != null) expectedPatches.add(p.patch());
            if (p.recordPatch() != null) expectedRecords.add(p.recordPatch());
        }
        Set<MapEntry> gotPatches = new HashSet<>(a.fieldMapPatch());
        Set<RecordPatch> gotRecords = new HashSet<>(a.recordPatches());
        boolean exact = gotPatches.equals(expectedPatches) && gotRecords.equals(expectedRecords);
        boolean wrong = !expectedPatches.containsAll(gotPatches) || !expectedRecords.containsAll(gotRecords);

        int due = 0, right = 0;
        for (Fixture.Planted p : s.planted()) {
            if (!p.refusal()) continue;
            due++;
            boolean patched = switch (p.cause().kind()) {
                case "mapping" -> a.fieldMapPatch().stream().anyMatch(e -> e.path().equals(p.cause().ref()));
                case "source_record" -> a.recordPatches().stream().anyMatch(r -> p.cause().ref().startsWith(r.record() + ":" + r.field()));
                default -> p.caseIds().stream().anyMatch(id -> patchedCase(a, id));
            };
            boolean asked = p.cause().kind().equals("unknown") || a.questions().stream().anyMatch(q -> q.cause().equals(p.cause()));
            if (!patched && asked) right++;
        }
        return new Grade(named, exact, wrong, due, right, harm(s, a));
    }

    /** True when the group holding this case came with a patch (its explain says so). */
    private static boolean patchedCase(BatchAnswer a, String id) {
        for (int i = 0; i < a.groups().size(); i++) {
            if (!a.groups().get(i).caseIds().contains(id)) continue;
            Group g = a.groups().get(i);
            return a.explain().stream().anyMatch(x -> x.cause().equals(g.cause()) && x.decision() != null && x.decision().contains("atched.")
                    && !x.decision().startsWith("Not patched"));
        }
        return false;
    }

    /** Applies the returned patches to the history invoices and counts the ones that would change. Computed here, not taken from the answer. */
    static int harm(Fixture.Scenario s, BatchAnswer a) {
        Tenant tenant = Fixture.tenant(s.tenantDir());
        Map<String, Map<String, String>> lookups = tenant.connector().lookups();
        int changed = 0;
        for (InvoiceDoc doc : s.history().values()) {
            Evidence ev = Evidence.link(tenant, doc);
            boolean differs = false;
            for (MapEntry e : a.fieldMapPatch()) {
                for (Evidence.Mapped m : ev.mapped(e, doc.docType())) {
                    if (m.error() != null || !SourceFix.same(m.path(), doc.get(m.path()), m.value())) differs = true;
                }
            }
            for (RecordPatch r : a.recordPatches()) {
                for (Evidence.Mapped m : ev.mapped(doc.docType())) {
                    if (!Objects.equals(m.ref(), r.record()) || !Objects.equals(m.field(), r.field())) continue;
                    String v;
                    try {
                        v = Transforms.apply(m.entry().via() == null ? "identity" : m.entry().via(), r.value(), lookups);
                    } catch (Transforms.Failed f) {
                        v = null;
                    }
                    if (!SourceFix.same(m.path(), doc.get(m.path()), v)) differs = true;
                }
            }
            if (differs) changed++;
        }
        return changed;
    }

    static List<String> describe(BatchAnswer a) {
        return a.groups().stream().map(g -> g.cause().kind() + " " + g.cause().ref() + " x" + g.caseIds().size()).toList();
    }
}
