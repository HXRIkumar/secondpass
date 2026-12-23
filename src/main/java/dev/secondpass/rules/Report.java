package dev.secondpass.rules;

import java.util.List;
import java.util.Set;
import java.util.TreeSet;

/** The result of running one rule pack on one document. */
public record Report(String pack, String version, String docType, List<Finding> findings, int firedRules) {

    public boolean passes() {
        return findings.stream().noneMatch(Finding::fatal);
    }

    public Set<String> fatalRuleIds() {
        Set<String> ids = new TreeSet<>();
        for (Finding f : findings) if (f.fatal()) ids.add(f.ruleId());
        return ids;
    }

    public Set<String> warningRuleIds() {
        Set<String> ids = new TreeSet<>();
        for (Finding f : findings) if (!f.fatal()) ids.add(f.ruleId());
        return ids;
    }
}
