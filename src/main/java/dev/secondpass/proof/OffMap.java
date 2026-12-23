package dev.secondpass.proof;

import com.fasterxml.jackson.databind.JsonNode;
import dev.secondpass.tenant.Evidence;
import dev.secondpass.tenant.Transforms;

import java.util.ArrayList;
import java.util.List;
import java.util.function.Predicate;

/**
 * What to do when the tenant's own mapping gives a value that the rules reject. The search stays inside the
 * record the mapping already points at (same subject), tries the same field read another way first and then
 * the neighbouring fields, and returns a value only when exactly one works. Two working values mean a person
 * has to choose.
 */
public final class OffMap {
    private OffMap() {}

    public record Found(String value, String field, String via, String why) {}

    static final List<String> VIAS = List.of("identity", "trim", "upper", "nospace",
            "date:dd/MM/yyyy", "date:MM/dd/yyyy", "date:yyyy-MM-dd", "date:dd-MM-yyyy", "date:MM-dd-yyyy", "date:yyyy/MM/dd",
            "date:dd.MM.yyyy", "date:yyyyMMdd", "date:ddMMyyyy", "date:d/M/yyyy", "date:M/d/yyyy", "date:dd MMM yyyy",
            "decimal:2", "decimal:0", "decimal:3", "decimal:4");

    static final List<String> DECOYS = List.of("X", "0");

    /**
     * @param m     the mapping's entry for the address
     * @param works says whether a value at that address removes a failure without adding one
     */
    public static Found unique(Evidence ev, Evidence.Mapped m, Predicate<String> works) {
        if (m.ref() == null) return new Found(null, null, null, "The mapping gives this field a fixed value, not a record field.");
        Evidence.Rec rec = ev.records().get(m.ref());
        if (rec == null) return new Found(null, null, null, "The mapped record is not linked.");
        if (m.error() == null && m.value() != null && works.test(m.value())) {
            return new Found(null, null, null, "The mapping's own value works, so nothing else may be used.");
        }
        // Passing the rules only tells two readings apart when the rules look at the value. Where they accept a
        // meaningless one (a rule that only asks for the field to be present), "it passes" proves nothing.
        for (String decoy : DECOYS) {
            if (works.test(decoy)) return new Found(null, null, null,
                    "The rules accept any value here, so passing them cannot show which field of " + m.ref() + " is the right one.");
        }
        List<Found> hits = new ArrayList<>();
        for (String via : VIAS) {
            if (via.equals(m.entry().via())) continue;
            consider(hits, m.raw(), m.field(), via, ev, works);
        }
        if (hits.size() == 1) return hits.get(0);
        if (hits.size() > 1) return new Found(null, null, null, "The same source field can be read " + hits.size()
                + " ways that all pass (" + hits.stream().map(Found::value).toList() + "), so a person has to choose.");

        // An empty field is most often a fact nobody has recorded. That a neighbouring field happens to pass the
        // rules in its place is not a reason to think the mapping points at the wrong one.
        if (m.raw() == null || m.raw().isBlank()) return new Found(null, null, null,
                m.ref() + "." + m.field() + " is empty, and another field of the same record passing the rules does not show that it belongs here.");

        int dot = m.field().lastIndexOf('.');
        String prefix = dot < 0 ? "" : m.field().substring(0, dot);
        JsonNode container = prefix.isEmpty() ? rec.data() : at(rec.data(), prefix);
        if (container != null && container.isObject()) {
            String ownVia = m.entry().via() == null ? "identity" : m.entry().via();
            for (var f : container.properties()) {
                String field = prefix.isEmpty() ? f.getKey() : prefix + "." + f.getKey();
                if (field.equals(m.field()) || f.getValue().isContainerNode() || f.getValue().isNull()) continue;
                int before = hits.size();
                consider(hits, f.getValue().asText(), field, ownVia, ev, works);
                if (hits.size() == before && !ownVia.equals("trim")) consider(hits, f.getValue().asText(), field, "trim", ev, works);
            }
        }
        if (hits.size() == 1) return hits.get(0);
        if (hits.isEmpty()) return new Found(null, null, null, "No field of " + m.ref() + " gives a value that passes.");
        return new Found(null, null, null, hits.size() + " fields of " + m.ref() + " give different passing values ("
                + hits.stream().map(h -> h.field() + "=" + h.value()).toList() + "), so a person has to choose.");
    }

    private static void consider(List<Found> hits, String raw, String field, String via, Evidence ev, Predicate<String> works) {
        if (raw == null) return;
        String value;
        try {
            value = Transforms.apply(via, raw, ev.connector().lookups());
        } catch (RuntimeException e) {
            return;
        }
        if (value == null || value.isBlank()) return;
        if (hits.stream().anyMatch(h -> Values.same(h.value(), value))) return;
        if (works.test(value)) hits.add(new Found(value, field, via, null));
    }

    private static JsonNode at(JsonNode data, String field) {
        JsonNode cur = data;
        for (String step : field.split("\\.")) {
            if (cur == null) return null;
            int br = step.indexOf('[');
            if (br >= 0) {
                cur = cur.get(step.substring(0, br));
                if (cur != null) cur = cur.get(Integer.parseInt(step.substring(br + 1, step.length() - 1)));
            } else {
                cur = cur.get(step);
            }
        }
        return cur;
    }
}
