package dev.secondpass.radar;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeSet;

/** Compares two versions of a rule set, rule by rule, from their source. */
public final class RuleDiff {

    public enum Kind {
        /** New in the newer version. */
        ADDED,
        /** Gone from the newer version. */
        REMOVED,
        /** What the rule tests, or where it applies, changed. */
        LOGIC,
        /** Same test; it moved between warning and fatal. */
        SEVERITY,
        /** Only the message shown to people changed. */
        MESSAGE
    }

    public record Change(String docType, String id, Kind kind, String oldFlag, String newFlag,
                         String oldLogic, String newLogic, String oldText, String newText) {}

    public static List<Change> diff(Map<String, RuleDef> before, Map<String, RuleDef> after) {
        List<Change> out = new ArrayList<>();
        TreeSet<String> ids = new TreeSet<>(before.keySet());
        ids.addAll(after.keySet());
        for (String id : ids) {
            RuleDef a = before.get(id), b = after.get(id);
            String docType = (a != null ? a : b).docType();
            if (a == null) out.add(new Change(docType, id, Kind.ADDED, null, b.flag(), null, b.logic(), null, b.text()));
            else if (b == null) out.add(new Change(docType, id, Kind.REMOVED, a.flag(), null, a.logic(), null, a.text(), null));
            else if (!a.logic().equals(b.logic())) out.add(change(a, b, Kind.LOGIC));
            else if (!a.flag().equals(b.flag())) out.add(change(a, b, Kind.SEVERITY));
            else if (!a.text().equals(b.text())) out.add(change(a, b, Kind.MESSAGE));
        }
        return out;
    }

    private static Change change(RuleDef a, RuleDef b, Kind kind) {
        return new Change(a.docType(), a.id(), kind, a.flag(), b.flag(), a.logic(), b.logic(), a.text(), b.text());
    }

    private RuleDiff() {}
}
