package dev.secondpass.radar;

import org.w3c.dom.Document;
import org.w3c.dom.Element;
import org.w3c.dom.Node;

import javax.xml.parsers.DocumentBuilderFactory;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Reads rule source files (Schematron) into a list of rules, without running them. */
public final class RuleIndex {
    private static final String SCH = "http://purl.oclc.org/dsdl/schematron";
    private static final String XSL = "http://www.w3.org/1999/XSL/Transform";
    private static final Pattern VARIABLE = Pattern.compile("\\$([A-Za-z_][\\w.-]*)");
    private static final Pattern FUNCTION = Pattern.compile("([A-Za-z_][\\w.-]*:[A-Za-z_][\\w.-]*)\\s*\\(");

    /** Rules of one document type, by rule id. The same id in several places is merged into one entry. */
    public static Map<String, RuleDef> load(String docType, List<Path> schematronFiles) {
        Map<String, List<String>> logic = new TreeMap<>();
        Map<String, String> flag = new LinkedHashMap<>();
        Map<String, String> text = new LinkedHashMap<>();
        for (Path file : schematronFiles) {
            Document d = parse(file);
            Map<String, String> functions = new LinkedHashMap<>();
            for (Element f : descendants(d.getDocumentElement(), XSL, "function")) {
                functions.put(f.getAttribute("name"), squash(f.getTextContent() + attributesDeep(f)));
            }
            Map<String, String> schemaLets = lets(d.getDocumentElement());
            for (Element pattern : descendants(d.getDocumentElement(), SCH, "pattern")) {
                Map<String, String> patternLets = new LinkedHashMap<>(schemaLets);
                patternLets.putAll(lets(pattern));
                for (Element rule : children(pattern, "rule")) {
                    Map<String, String> scope = new LinkedHashMap<>(patternLets);
                    scope.putAll(lets(rule));
                    String context = squash(rule.getAttribute("context"));
                    for (Element check : children(rule, "assert", "report")) {
                        String id = check.getAttribute("id");
                        if (id.isEmpty()) continue;
                        String test = squash(check.getAttribute("test"));
                        StringBuilder b = new StringBuilder();
                        b.append(check.getLocalName()).append(" at [").append(context).append("] test [").append(test).append("]");
                        for (String dep : dependencies(context + " " + test, scope, functions)) b.append(" with ").append(dep);
                        logic.computeIfAbsent(id, k -> new ArrayList<>()).add(b.toString());
                        flag.merge(id, check.getAttribute("flag").isEmpty() ? "fatal" : check.getAttribute("flag"),
                                (a, c) -> a.equals(c) ? a : "mixed");
                        text.putIfAbsent(id, squash(check.getTextContent()));
                    }
                }
            }
        }
        Map<String, RuleDef> out = new TreeMap<>();
        logic.forEach((id, parts) -> out.put(id, new RuleDef(docType, id, flag.get(id), text.get(id),
                String.join(" ;; ", new TreeSet<>(parts)))));
        return out;
    }

    /** Variables and functions a rule relies on, followed through to the ones those rely on. */
    private static List<String> dependencies(String expr, Map<String, String> lets, Map<String, String> functions) {
        Map<String, String> found = new TreeMap<>();
        List<String> todo = new ArrayList<>(List.of(expr));
        while (!todo.isEmpty()) {
            String e = todo.remove(todo.size() - 1);
            Matcher v = VARIABLE.matcher(e);
            while (v.find()) {
                String name = v.group(1);
                if (lets.containsKey(name) && found.putIfAbsent("$" + name, lets.get(name)) == null) todo.add(lets.get(name));
            }
            Matcher f = FUNCTION.matcher(e);
            while (f.find()) {
                String name = f.group(1);
                if (functions.containsKey(name) && found.putIfAbsent(name + "()", functions.get(name)) == null) todo.add(functions.get(name));
            }
        }
        List<String> out = new ArrayList<>();
        found.forEach((k, val) -> out.add(k + " = [" + val + "]"));
        return out;
    }

    private static Map<String, String> lets(Element parent) {
        Map<String, String> out = new LinkedHashMap<>();
        for (Element l : children(parent, "let")) out.put(l.getAttribute("name"), squash(l.getAttribute("value")));
        return out;
    }

    private static List<Element> children(Element parent, String... names) {
        List<Element> out = new ArrayList<>();
        for (Node n = parent.getFirstChild(); n != null; n = n.getNextSibling()) {
            if (n instanceof Element e && SCH.equals(e.getNamespaceURI()) && List.of(names).contains(e.getLocalName())) out.add(e);
        }
        return out;
    }

    private static List<Element> descendants(Element root, String ns, String name) {
        List<Element> out = new ArrayList<>();
        var list = root.getElementsByTagNameNS(ns, name);
        for (int i = 0; i < list.getLength(); i++) out.add((Element) list.item(i));
        return out;
    }

    private static String attributesDeep(Element e) {
        StringBuilder b = new StringBuilder();
        var all = e.getElementsByTagName("*");
        for (int i = -1; i < all.getLength(); i++) {
            Element x = i < 0 ? e : (Element) all.item(i);
            var attrs = x.getAttributes();
            for (int j = 0; j < attrs.getLength(); j++) b.append(' ').append(attrs.item(j).getNodeName()).append('=').append(attrs.item(j).getNodeValue());
        }
        return b.toString();
    }

    static String squash(String s) {
        return s == null ? "" : s.replaceAll("\\s+", " ").strip();
    }

    private static Document parse(Path file) {
        try {
            DocumentBuilderFactory f = DocumentBuilderFactory.newInstance();
            f.setNamespaceAware(true);
            f.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true);
            return f.newDocumentBuilder().parse(Files.newInputStream(file));
        } catch (Exception e) {
            throw new IllegalStateException("Cannot read rule source " + file + ": " + e.getMessage(), e);
        }
    }

    private RuleIndex() {}
}
