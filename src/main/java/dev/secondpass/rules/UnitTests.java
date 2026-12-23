package dev.secondpass.rules;

import net.sf.saxon.s9api.QName;
import net.sf.saxon.s9api.SaxonApiException;
import net.sf.saxon.s9api.XdmNode;
import net.sf.saxon.s9api.XdmNodeKind;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/**
 * Runs a publisher's own unit tests (the testSet files that ship next to the rules) and checks
 * each expected outcome. A test names rule ids it expects to hold (success), to fail as fatal
 * (error, optionally with a count) or to fail as a warning (warning). The documents in these
 * tests are fragments, so only the business rules run, not the structure schema.
 */
public final class UnitTests {
    private static final String NS = "http://difi.no/xsd/vefa/validator/1.0";

    private UnitTests() {}

    public static Map<String, Object> run(Validator validator, String packId, String version, Path dir) throws IOException {
        RulePack pack = validator.pack(packId, version);
        List<Path> files;
        try (var walk = Files.walk(dir)) {
            files = walk.filter(p -> p.toString().endsWith(".xml")).sorted().toList();
        }
        Map<String, Integer> skipped = new TreeMap<>();
        Map<String, int[]> counts = new LinkedHashMap<>(); // kind -> {total, as expected}
        for (String kind : List.of("success", "error", "warning")) counts.put(kind, new int[2]);
        int[] negativeTests = new int[2];                 // tests expecting a failure -> {total, every one fired}
        List<Map<String, Object>> problems = new ArrayList<>();
        int testFiles = 0, run = 0;

        for (Path file : files) {
            XdmNode doc;
            try {
                doc = validator.parse(Files.readAllBytes(file));
            } catch (SaxonApiException e) {
                continue;
            }
            XdmNode set = firstElement(doc);
            if (set == null || !set.getNodeName().equals(new QName(NS, "testSet"))) continue;
            testFiles++;
            int index = 0;
            for (XdmNode test : elements(set, "test")) {
                index++;
                XdmNode assertion = elements(test, "assert").stream().findFirst().orElse(null);
                XdmNode invoice = null;
                for (XdmNode c : elements(test, null)) if (!NS.equals(c.getNodeName().getNamespace().toString())) invoice = c;
                if (assertion == null || invoice == null) continue;
                String root = invoice.getNodeName().getLocalName();
                if (!pack.docTypes().containsKey(root)) {
                    skipped.merge(root, 1, Integer::sum);
                    continue;
                }
                run++;
                Report report = validator.validate(packId, version, invoice.toString().getBytes(StandardCharsets.UTF_8));
                for (Finding f : report.findings()) {
                    if (f.ruleId().startsWith("SP-")) problems.add(problem(dir, file, index, "-", f.ruleId(), f.text()));
                }
                boolean negative = false, allFired = true;
                for (XdmNode e : elements(assertion, null)) {
                    String kind = e.getNodeName().getLocalName();
                    if (!counts.containsKey(kind)) continue;
                    String id = e.getStringValue().strip();
                    long fatal = report.findings().stream().filter(f -> f.ruleId().equals(id) && f.fatal()).count();
                    long warning = report.findings().stream().filter(f -> f.ruleId().equals(id) && !f.fatal()).count();
                    String number = e.getAttributeValue(new QName("number"));
                    boolean ok = switch (kind) {
                        case "success" -> fatal == 0 && warning == 0;
                        case "error" -> fatal > 0 && (number == null || fatal == Long.parseLong(number));
                        default -> warning > 0;
                    };
                    counts.get(kind)[0]++;
                    if (ok) counts.get(kind)[1]++;
                    if (!kind.equals("success")) {
                        negative = true;
                        allFired &= ok;
                    }
                    if (!ok) {
                        String expected = kind + (number == null ? "" : " x" + number);
                        String got = fatal + " fatal, " + warning + " warning";
                        problems.add(problem(dir, file, index, expected, id, got));
                    }
                }
                if (negative) {
                    negativeTests[0]++;
                    if (allFired) negativeTests[1]++;
                }
            }
        }

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("pack", packId);
        out.put("version", version);
        out.put("test_files", testFiles);
        out.put("tests_run", run);
        out.put("tests_skipped_no_rules_for_root", skipped);
        Map<String, Object> assertions = new LinkedHashMap<>();
        counts.forEach((kind, c) -> assertions.put(kind, tally("expected", c[0], "as_expected", c[1])));
        out.put("assertions", assertions);
        out.put("tests_expecting_a_failure", tally("tests", negativeTests[0], "every_expected_rule_fired", negativeTests[1]));
        out.put("problems", problems);
        return out;
    }

    private static Map<String, Integer> tally(String allName, int all, String okName, int ok) {
        Map<String, Integer> t = new LinkedHashMap<>();
        t.put(allName, all);
        t.put(okName, ok);
        t.put("not_as_expected", all - ok);
        return t;
    }

    private static Map<String, Object> problem(Path dir, Path file, int test, String expected, String rule, String got) {
        Map<String, Object> p = new LinkedHashMap<>();
        p.put("file", dir.relativize(file).toString());
        p.put("test", test);
        p.put("rule", rule);
        p.put("expected", expected);
        p.put("got", got);
        return p;
    }

    private static XdmNode firstElement(XdmNode node) {
        for (XdmNode c : node.children()) if (c.getNodeKind() == XdmNodeKind.ELEMENT) return c;
        return null;
    }

    /** Child elements, all of them or those in the test namespace with this local name. */
    private static List<XdmNode> elements(XdmNode node, String local) {
        List<XdmNode> list = new ArrayList<>();
        for (XdmNode c : node.children()) {
            if (c.getNodeKind() != XdmNodeKind.ELEMENT) continue;
            if (local == null || c.getNodeName().equals(new QName(NS, local))) list.add(c);
        }
        return list;
    }
}
