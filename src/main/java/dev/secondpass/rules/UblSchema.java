package dev.secondpass.rules;

import dev.secondpass.doc.InvoiceDoc;
import org.w3c.dom.Document;
import org.w3c.dom.Element;
import org.w3c.dom.Node;
import org.w3c.dom.NodeList;
import org.xml.sax.ErrorHandler;
import org.xml.sax.SAXParseException;

import javax.xml.XMLConstants;
import javax.xml.parsers.DocumentBuilderFactory;
import javax.xml.transform.dom.DOMSource;
import javax.xml.validation.Schema;
import javax.xml.validation.SchemaFactory;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * The official UBL 2.1 structure (OASIS XSD files). It answers two questions the business rules
 * do not: is this document shaped like an invoice at all, and where does a new element belong
 * among its brothers.
 */
public final class UblSchema implements InvoiceDoc.ChildOrder {
    private static final String XS = "http://www.w3.org/2001/XMLSchema";
    private final Map<String, Schema> schemas = new HashMap<>();
    private final Map<String, String> typeOfElement = new HashMap<>();          // "cac:Party" -> "PartyType"
    private final Map<String, List<String>> childrenOfType = new HashMap<>();   // "PartyType" -> ["cbc:MarkCareIndicator", ...]

    public UblSchema(Path xsdDir) {
        try {
            SchemaFactory f = SchemaFactory.newInstance(XMLConstants.W3C_XML_SCHEMA_NS_URI);
            for (String docType : List.of("Invoice", "CreditNote")) {
                Path main = xsdDir.resolve("maindoc/UBL-" + docType + "-2.1.xsd");
                schemas.put(docType, f.newSchema(main.toFile()));
                index(main, null);
            }
            index(xsdDir.resolve("common/UBL-CommonAggregateComponents-2.1.xsd"), "cac");
        } catch (Exception e) {
            throw new IllegalStateException("Cannot load the UBL 2.1 schema from " + xsdDir + ". Run scripts/fetch-rules.sh first.", e);
        }
    }

    /** Structure errors, in the schema processor's own words. Empty when the document is well-shaped. */
    public List<String> check(InvoiceDoc doc) {
        Schema schema = schemas.get(doc.docType());
        if (schema == null) return List.of("Not an Invoice or CreditNote document.");
        List<String> errors = new ArrayList<>();
        try {
            javax.xml.validation.Validator v = schema.newValidator();
            v.setErrorHandler(new ErrorHandler() {
                public void warning(SAXParseException e) { }
                public void error(SAXParseException e) { errors.add(e.getMessage()); }
                public void fatalError(SAXParseException e) { errors.add(e.getMessage()); }
            });
            v.validate(new DOMSource(doc.dom()));
        } catch (Exception e) {
            if (errors.isEmpty()) errors.add(String.valueOf(e.getMessage()));
        }
        return errors;
    }

    @Override
    public Node insertBefore(Element parent, String newChildStep, List<Element> existing) {
        String parentStep = parent.getParentNode() instanceof Document ? parent.getLocalName() : step(parent);
        List<String> order = childrenOfType.get(typeOfElement.getOrDefault(parentStep, ""));
        if (order == null) return null;
        int mine = order.indexOf(newChildStep);
        if (mine < 0) return null;
        for (Element e : existing) {
            if (order.indexOf(step(e)) > mine) return e;
        }
        return null;
    }

    /** True when the schema allows this child under this parent at all. */
    public boolean allows(String parentStep, String childStep) {
        List<String> order = childrenOfType.get(typeOfElement.getOrDefault(parentStep, ""));
        return order != null && order.contains(childStep);
    }

    private static String step(Element e) {
        String ns = e.getNamespaceURI();
        String prefix = InvoiceDoc.CBC.equals(ns) ? "cbc" : InvoiceDoc.CAC.equals(ns) ? "cac" : InvoiceDoc.EXT.equals(ns) ? "ext" : "";
        return prefix + ":" + e.getLocalName();
    }

    private void index(Path xsd, String prefix) throws Exception {
        DocumentBuilderFactory f = DocumentBuilderFactory.newInstance();
        f.setNamespaceAware(true);
        Element root = f.newDocumentBuilder().parse(xsd.toFile()).getDocumentElement();
        for (Node n = root.getFirstChild(); n != null; n = n.getNextSibling()) {
            if (!(n instanceof Element e) || !XS.equals(e.getNamespaceURI())) continue;
            if (e.getLocalName().equals("element")) {
                String name = e.getAttribute("name");
                typeOfElement.put(prefix == null ? name : prefix + ":" + name, e.getAttribute("type"));
            } else if (e.getLocalName().equals("complexType")) {
                List<String> children = new ArrayList<>();
                NodeList refs = e.getElementsByTagNameNS(XS, "element");
                for (int i = 0; i < refs.getLength(); i++) {
                    String ref = ((Element) refs.item(i)).getAttribute("ref");
                    if (!ref.isEmpty()) children.add(ref);
                }
                childrenOfType.put(e.getAttribute("name"), children);
            }
        }
    }
}
