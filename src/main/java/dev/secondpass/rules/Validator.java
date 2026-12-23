package dev.secondpass.rules;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import net.sf.saxon.s9api.Processor;
import net.sf.saxon.s9api.QName;
import net.sf.saxon.s9api.SaxonApiException;
import net.sf.saxon.s9api.XdmDestination;
import net.sf.saxon.s9api.XdmNode;
import net.sf.saxon.s9api.XdmNodeKind;
import net.sf.saxon.s9api.Xslt30Transformer;
import net.sf.saxon.s9api.XsltExecutable;
import net.sf.saxon.s9api.streams.Steps;

import javax.xml.transform.stream.StreamSource;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Runs the official rule files, unchanged, with the engine they were written for (Saxon).
 * Nothing in here interprets a rule. A model never decides whether an invoice passes.
 */
public final class Validator {
    private static final String SVRL = "http://purl.oclc.org/dsdl/svrl";

    private final Path home;
    private final Processor processor = new Processor(false);
    private final Map<String, RulePack> packs = new LinkedHashMap<>();
    private final Map<Path, XsltExecutable> compiled = new ConcurrentHashMap<>();

    public Validator(Path home) throws IOException {
        this.home = home;
        List<RulePack> list = new ObjectMapper().readValue(
                home.resolve("rulepacks.json").toFile(), new TypeReference<>() {});
        for (RulePack p : list) packs.put(p.key(), p);
    }

    /** The folder with rulepacks.json: SECONDPASS_HOME, or the current folder. */
    public static Path defaultHome() {
        String env = System.getenv("SECONDPASS_HOME");
        return Path.of(env != null ? env : "").toAbsolutePath();
    }

    public List<RulePack> packs() {
        return List.copyOf(packs.values());
    }

    public RulePack pack(String id, String version) {
        RulePack p = packs.get(id + "@" + version);
        if (p == null) throw new IllegalArgumentException("Unknown rule pack " + id + "@" + version);
        return p;
    }

    public Path root(RulePack pack) {
        return home.resolve(pack.root());
    }

    public Processor processor() {
        return processor;
    }

    public Report validate(String packId, String version, byte[] xml) {
        RulePack pack = pack(packId, version);
        try {
            XdmNode doc = processor.newDocumentBuilder().build(new StreamSource(new ByteArrayInputStream(xml)));
            String docType = rootName(doc);
            List<String> sheets = pack.docTypes().get(docType);
            if (sheets == null) {
                return new Report(packId, version, docType, List.of(new Finding(
                        "SP-DOCTYPE", "fatal", "/", "This rule pack has no rules for a <" + docType + "> document.", "")), 0);
            }
            List<Finding> findings = new ArrayList<>();
            int fired = 0;
            for (String sheet : sheets) {
                Xslt30Transformer t = executable(root(pack).resolve(sheet)).load30();
                XdmDestination out = new XdmDestination();
                t.applyTemplates(doc, out);
                for (XdmNode n : out.getXdmNode().select(Steps.descendant().where(x -> x.getNodeKind() == XdmNodeKind.ELEMENT)).asList()) {
                    if (!SVRL.equals(n.getNodeName().getNamespace().toString())) continue;
                    String local = n.getNodeName().getLocalName();
                    if (local.equals("fired-rule")) fired++;
                    if (local.equals("failed-assert") || local.equals("successful-report")) {
                        String flag = attr(n, "flag");
                        findings.add(new Finding(attr(n, "id"), flag.isEmpty() ? "fatal" : flag,
                                attr(n, "location"), n.getStringValue().strip().replaceAll("\\s+", " "), attr(n, "test")));
                    }
                }
            }
            return new Report(packId, version, docType, findings, fired);
        } catch (SaxonApiException e) {
            return new Report(packId, version, "?", List.of(new Finding(
                    "SP-XML", "fatal", "/", "Not readable as XML: " + e.getMessage(), "")), 0);
        }
    }

    private XsltExecutable executable(Path sheet) {
        return compiled.computeIfAbsent(sheet, p -> {
            if (!Files.exists(p)) {
                throw new IllegalStateException("Rule file missing: " + p + ". Run scripts/fetch-rules.sh first.");
            }
            try {
                return processor.newXsltCompiler().compile(new StreamSource(p.toFile()));
            } catch (SaxonApiException e) {
                throw new IllegalStateException("Cannot compile " + p, e);
            }
        });
    }

    private static String rootName(XdmNode doc) {
        for (XdmNode child : doc.children()) {
            if (child.getNodeKind() == XdmNodeKind.ELEMENT) return child.getNodeName().getLocalName();
        }
        return "?";
    }

    private static String attr(XdmNode n, String name) {
        String v = n.getAttributeValue(new QName(name));
        return v == null ? "" : v;
    }
}
