package dev.secondpass.rules;

import dev.secondpass.doc.InvoiceDoc;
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
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.HexFormat;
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
    /** SchXslt2, fetched by scripts/fetch-rules.sh. Turns Schematron source into XSLT. */
    private static final String SCHEMATRON_COMPILER = "vendor/lib/schxslt2/schxslt2-1.11.4/transpile.xsl";
    private static final String COMPILED_DIR = "vendor/compiled";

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

    private final Map<String, String> fingerprints = new ConcurrentHashMap<>();

    /**
     * A hash of the rule files of one pack version. Recorded with every verdict, it names exactly
     * which published rules judged a document, even after newer versions have replaced them.
     */
    public String fingerprint(String packId, String version) {
        return fingerprints.computeIfAbsent(packId + "@" + version, k -> {
            RulePack pack = pack(packId, version);
            var sheets = new java.util.TreeSet<String>();
            pack.docTypes().values().forEach(sheets::addAll);
            byte[][] parts = new byte[sheets.size() * 2][];
            int i = 0;
            try {
                for (String sheet : sheets) {
                    parts[i++] = sheet.getBytes(java.nio.charset.StandardCharsets.UTF_8);
                    parts[i++] = Files.readAllBytes(root(pack).resolve(sheet));
                }
            } catch (IOException e) {
                throw new IllegalStateException("Rule file missing for " + k + ". Run scripts/fetch-rules.sh first.", e);
            }
            return sha256(parts);
        });
    }

    private final Map<String, UblSchema> schemas = new ConcurrentHashMap<>();

    /** The structure schema the pack is built on, or null when the pack names none. */
    public UblSchema schema(RulePack pack) {
        if (pack.xsd() == null) return null;
        return schemas.computeIfAbsent(pack.xsd(), dir -> new UblSchema(home.resolve(dir)));
    }

    /** Structure first, then the official business rules: the order a real access point uses. */
    public Report validate(String packId, String version, InvoiceDoc invoice) {
        UblSchema schema = schema(pack(packId, version));
        List<Finding> structure = new ArrayList<>();
        if (schema != null) {
            for (String error : schema.check(invoice)) structure.add(new Finding("SP-XSD", "fatal", "/", error, ""));
        }
        Report rules = validate(packId, version, invoice.toXml());
        if (structure.isEmpty()) return rules;
        structure.addAll(rules.findings());
        return new Report(packId, version, rules.docType(), structure, rules.firedRules());
    }

    /** The full check on raw bytes: readable, well-shaped, then the official rules. */
    public Report check(String packId, String version, byte[] xml) {
        InvoiceDoc invoice;
        try {
            invoice = InvoiceDoc.parse(xml);
        } catch (RuntimeException e) {
            return validate(packId, version, xml);
        }
        return validate(packId, version, invoice);
    }

    public Report validate(String packId, String version, byte[] xml) {
        XdmNode doc;
        try {
            doc = parse(xml);
        } catch (SaxonApiException e) {
            return new Report(packId, version, "?", List.of(new Finding(
                    "SP-XML", "fatal", "/", "Not readable as XML: " + e.getMessage(), "")), 0);
        }
        return validate(packId, version, doc);
    }

    public XdmNode parse(byte[] xml) throws SaxonApiException {
        return processor.newDocumentBuilder().build(new StreamSource(new ByteArrayInputStream(xml)));
    }

    /** Runs every official stylesheet of the pack over the document and collects what they report. */
    public Report validate(String packId, String version, XdmNode doc) {
        RulePack pack = pack(packId, version);
        String docType = rootName(doc);
        List<String> sheets = pack.docTypes().get(docType);
        if (sheets == null) {
            return new Report(packId, version, docType, List.of(new Finding(
                    "SP-DOCTYPE", "fatal", "/", "This rule pack has no rules for a <" + docType + "> document.", "")), 0);
        }
        List<Finding> findings = new ArrayList<>();
        int fired = 0;
        for (String sheet : sheets) {
            try {
                Xslt30Transformer t = executable(root(pack).resolve(sheet)).load30();
                t.setErrorReporter(error -> { });
                t.setGlobalContextItem(doc); // schema-level variables read the document, as with saxon -s:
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
            } catch (SaxonApiException e) {
                // The official rules themselves stopped with an error. The document cannot be called valid.
                findings.add(new Finding("SP-ENGINE", "fatal", "/",
                        "The official rules stopped with an error in " + Path.of(sheet).getFileName() + ": " + e.getMessage(), ""));
            }
        }
        return new Report(packId, version, docType, findings, fired);
    }

    private XsltExecutable executable(Path sheet) {
        return compiled.computeIfAbsent(sheet, p -> {
            if (!Files.exists(p)) {
                throw new IllegalStateException("Rule file missing: " + p + ". Run scripts/fetch-rules.sh first.");
            }
            try {
                Path xslt = p.toString().endsWith(".sch") ? fromSchematron(p) : p;
                var compiler = processor.newXsltCompiler();
                compiler.setErrorReporter(error -> { });
                return compiler.compile(new StreamSource(xslt.toFile()));
            } catch (SaxonApiException | IOException e) {
                throw new IllegalStateException("Cannot compile " + p, e);
            }
        });
    }

    /**
     * Some publishers ship their rules only as Schematron source. That source is turned into XSLT
     * once, unchanged, and the result is kept under vendor/compiled. The file name carries a hash of
     * the source and of the compiler, so an edited rule file is never run from a stale copy.
     */
    private Path fromSchematron(Path sch) throws IOException, SaxonApiException {
        Path transpiler = home.resolve(SCHEMATRON_COMPILER);
        if (!Files.exists(transpiler)) {
            throw new IllegalStateException("Schematron compiler missing: " + transpiler + ". Run scripts/fetch-rules.sh first.");
        }
        String hash = sha256(Files.readAllBytes(sch), Files.readAllBytes(transpiler)).substring(0, 16);
        Path out = home.resolve(COMPILED_DIR).resolve(sch.getFileName().toString().replaceFirst("\\.sch$", "") + "-" + hash + ".xslt");
        if (Files.exists(out)) return out;
        Files.createDirectories(out.getParent());
        Path tmp = Files.createTempFile(out.getParent(), ".compiling-", ".xslt");
        try {
            Xslt30Transformer t = processor.newXsltCompiler().compile(new StreamSource(transpiler.toFile())).load30();
            t.transform(new StreamSource(sch.toFile()), processor.newSerializer(tmp.toFile()));
            Files.move(tmp, out, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        } finally {
            Files.deleteIfExists(tmp);
        }
        return out;
    }

    private static String sha256(byte[]... parts) {
        try {
            MessageDigest d = MessageDigest.getInstance("SHA-256");
            for (byte[] p : parts) d.update(p);
            return HexFormat.of().formatHex(d.digest());
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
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
