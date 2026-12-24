package dev.secondpass.doc;

import org.w3c.dom.Attr;
import org.w3c.dom.Document;
import org.w3c.dom.Element;
import org.w3c.dom.NamedNodeMap;
import org.w3c.dom.Node;
import org.xml.sax.InputSource;

import javax.xml.XMLConstants;
import javax.xml.parsers.DocumentBuilderFactory;
import javax.xml.transform.OutputKeys;
import javax.xml.transform.Transformer;
import javax.xml.transform.TransformerFactory;
import javax.xml.transform.dom.DOMSource;
import javax.xml.transform.stream.StreamResult;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * A UBL document where every value has one stable address, for example
 * {@code /Invoice/cac:AccountingCustomerParty[1]/cac:Party[1]/cac:PartyTaxScheme[1]/cbc:CompanyID[1]}
 * or {@code .../cbc:EndpointID[1]/@schemeID}.
 * Addresses are parsed by this class, never handed to an XPath engine, so a value from a model
 * or from an email cannot turn into a query.
 */
public final class InvoiceDoc {
    public static final String CBC = "urn:oasis:names:specification:ubl:schema:xsd:CommonBasicComponents-2";
    public static final String CAC = "urn:oasis:names:specification:ubl:schema:xsd:CommonAggregateComponents-2";
    public static final String EXT = "urn:oasis:names:specification:ubl:schema:xsd:CommonExtensionComponents-2";

    private final Document dom;

    private InvoiceDoc(Document dom) {
        this.dom = dom;
    }

    public static InvoiceDoc parse(byte[] xml) {
        try {
            DocumentBuilderFactory f = DocumentBuilderFactory.newInstance();
            f.setNamespaceAware(true);
            f.setFeature(XMLConstants.FEATURE_SECURE_PROCESSING, true);
            f.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true);
            Document d = f.newDocumentBuilder().parse(new InputSource(new ByteArrayInputStream(xml)));
            stripWhitespace(d.getDocumentElement());
            return new InvoiceDoc(d);
        } catch (Exception e) {
            throw new IllegalArgumentException("Not readable as XML: " + e.getMessage(), e);
        }
    }

    public InvoiceDoc copy() {
        return new InvoiceDoc((Document) dom.cloneNode(true));
    }

    /** The underlying tree, for schema checking. Callers must not change it. */
    public org.w3c.dom.Document dom() {
        return dom;
    }

    public String docType() {
        return dom.getDocumentElement().getLocalName();
    }

    /** Every value in document order: address to text. Attributes come right after their element. */
    public Map<String, String> leaves() {
        Map<String, String> out = new LinkedHashMap<>();
        collect(dom.getDocumentElement(), "/" + dom.getDocumentElement().getLocalName(), out);
        return out;
    }

    private static void collect(Element e, String path, Map<String, String> out) {
        List<Element> kids = children(e);
        if (kids.isEmpty()) out.put(path, e.getTextContent().strip());
        NamedNodeMap attrs = e.getAttributes();
        for (int i = 0; i < attrs.getLength(); i++) {
            Attr a = (Attr) attrs.item(i);
            if (isNamespaceDecl(a)) continue;
            out.put(path + "/@" + a.getName(), a.getValue());
        }
        Map<String, Integer> seen = new LinkedHashMap<>();
        for (Element k : children(e)) {
            String step = step(k);
            int n = seen.merge(step, 1, Integer::sum);
            collect(k, path + "/" + step + "[" + n + "]", out);
        }
    }

    /** The value at an address, or null when nothing is there. */
    public String get(String path) {
        Target t = resolve(path, false);
        if (t == null) return null;
        if (t.attribute != null) return t.element.hasAttribute(t.attribute) ? t.element.getAttribute(t.attribute) : null;
        return t.element.getTextContent().strip();
    }

    public boolean exists(String path) {
        return get(path) != null;
    }

    /** Changes a value that is already there. Refuses to create anything. */
    public void set(String path, String value) {
        Target t = resolve(path, false);
        if (t == null || (t.attribute != null && !t.element.hasAttribute(t.attribute))) {
            throw new IllegalArgumentException("Nothing at " + path + ". Use add for a new field.");
        }
        write(t, value);
    }

    /** Adds a value that is not there yet. Missing parents are created in the order the schema asks for. */
    public void add(String path, String value, ChildOrder order) {
        if (exists(path)) throw new IllegalArgumentException("Already present: " + path + ". Use set to change it.");
        Target t = resolve(path, true, order);
        write(t, value);
    }

    /** Removes an element with everything inside it, or one attribute. */
    public void remove(String path) {
        Target t = resolve(path, false);
        if (t == null) throw new IllegalArgumentException("Nothing at " + path);
        if (t.attribute != null) t.element.removeAttribute(t.attribute);
        else t.element.getParentNode().removeChild(t.element);
    }

    /** Removes a value together with every container the removal leaves empty, as an exporter that skips an empty column would. */
    public void removeWithEmptyParents(String path) {
        Target t = resolve(path, false);
        if (t == null) throw new IllegalArgumentException("Nothing at " + path);
        if (t.attribute != null) { t.element.removeAttribute(t.attribute); return; }
        org.w3c.dom.Node n = t.element;
        while (true) {
            org.w3c.dom.Node parent = n.getParentNode();
            parent.removeChild(n);
            if (!(parent instanceof Element e) || e == e.getOwnerDocument().getDocumentElement()
                    || !children(e).isEmpty() || !e.getTextContent().isBlank()) return;
            n = parent;
        }
    }

    private static final ThreadLocal<Transformer> WRITER = ThreadLocal.withInitial(() -> {
        try {
            Transformer tr = TransformerFactory.newInstance().newTransformer();
            tr.setOutputProperty(OutputKeys.INDENT, "yes");
            tr.setOutputProperty("{http://xml.apache.org/xslt}indent-amount", "2");
            tr.setOutputProperty(OutputKeys.ENCODING, "UTF-8");
            return tr;
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    });

    public byte[] toXml() {
        try {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            WRITER.get().transform(new DOMSource(dom), new StreamResult(out));
            return out.toByteArray();
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    /** Every element below the root, in document order. */
    public List<String> elements() {
        List<String> out = new ArrayList<>();
        walk(dom.getDocumentElement(), "/" + dom.getDocumentElement().getLocalName(), out);
        return out;
    }

    private static void walk(Element e, String path, List<String> out) {
        Map<String, Integer> seen = new LinkedHashMap<>();
        for (Element k : children(e)) {
            String step = step(k);
            String p = path + "/" + step + "[" + seen.merge(step, 1, Integer::sum) + "]";
            out.add(p);
            walk(k, p, out);
        }
    }

    /** Repeats an element (with everything inside it) right after itself. */
    public void duplicate(String path) {
        Target t = resolve(path, false);
        if (t == null || t.attribute != null) throw new IllegalArgumentException("No element at " + path);
        t.element.getParentNode().insertBefore(t.element.cloneNode(true), t.element.getNextSibling());
    }

    /** The same address with the position numbers removed: used to compare a field across documents. */
    public static String generic(String path) {
        return path.replaceAll("\\[\\d+]", "");
    }

    /** The address of the element that holds this value (drops a trailing attribute step). */
    public static String elementOf(String path) {
        int at = path.lastIndexOf("/@");
        return at < 0 ? path : path.substring(0, at);
    }

    // ---- address handling ----

    private record Target(Element element, String attribute) {}

    private Target resolve(String path, boolean create) {
        return resolve(path, create, null);
    }

    private Target resolve(String path, boolean create, ChildOrder order) {
        if (path == null || !path.startsWith("/")) throw new IllegalArgumentException("Bad address: " + path);
        String[] steps = path.substring(1).split("/");
        Element cur = dom.getDocumentElement();
        if (!steps[0].equals(cur.getLocalName())) return fail(create, "Document is a " + cur.getLocalName() + ", not " + steps[0]);
        for (int i = 1; i < steps.length; i++) {
            String s = steps[i];
            if (s.startsWith("@")) {
                if (i != steps.length - 1) throw new IllegalArgumentException("Bad address: " + path);
                String name = s.substring(1);
                if (!name.matches("[A-Za-z_][A-Za-z0-9_.-]*")) throw new IllegalArgumentException("Bad attribute: " + name);
                return new Target(cur, name);
            }
            int index = 1;
            String name = s;
            int br = s.indexOf('[');
            if (br >= 0) {
                if (!s.endsWith("]")) throw new IllegalArgumentException("Bad address: " + path);
                index = Integer.parseInt(s.substring(br + 1, s.length() - 1));
                name = s.substring(0, br);
            }
            if (!name.matches("(cbc|cac|ext):[A-Za-z][A-Za-z0-9]*")) throw new IllegalArgumentException("Bad step: " + s);
            List<Element> same = new ArrayList<>();
            for (Element k : children(cur)) if (step(k).equals(name)) same.add(k);
            if (index <= same.size()) {
                cur = same.get(index - 1);
            } else if (create && index == same.size() + 1) {
                Element made = dom.createElementNS(namespace(name), name);
                Node before = same.isEmpty()
                        ? (order == null ? null : order.insertBefore(cur, name, children(cur)))
                        : same.get(same.size() - 1).getNextSibling();
                cur.insertBefore(made, before);
                cur = made;
            } else {
                return fail(create, "No " + s + " under " + cur.getNodeName());
            }
        }
        return new Target(cur, null);
    }

    private static Target fail(boolean create, String message) {
        if (create) throw new IllegalArgumentException(message);
        return null;
    }

    private static void write(Target t, String value) {
        if (value == null) throw new IllegalArgumentException("Value is null");
        if (t.attribute != null) {
            t.element.setAttribute(t.attribute, value);
        } else {
            if (!children(t.element).isEmpty()) throw new IllegalArgumentException("Not a single value: " + t.element.getNodeName());
            t.element.setTextContent(value);
        }
    }

    private static String namespace(String step) {
        return switch (step.substring(0, 3)) {
            case "cbc" -> CBC;
            case "cac" -> CAC;
            default -> EXT;
        };
    }

    static String step(Element e) {
        String ns = e.getNamespaceURI();
        String prefix = CBC.equals(ns) ? "cbc" : CAC.equals(ns) ? "cac" : EXT.equals(ns) ? "ext" : "x";
        return prefix + ":" + e.getLocalName();
    }

    static List<Element> children(Element e) {
        List<Element> out = new ArrayList<>();
        for (Node n = e.getFirstChild(); n != null; n = n.getNextSibling()) {
            if (n instanceof Element k) out.add(k);
        }
        return out;
    }

    private static boolean isNamespaceDecl(Attr a) {
        return "xmlns".equals(a.getName()) || a.getName().startsWith("xmlns:") || a.getName().startsWith("xsi:");
    }

    private static void stripWhitespace(Element e) {
        List<Node> drop = new ArrayList<>();
        boolean hasElement = !children(e).isEmpty();
        for (Node n = e.getFirstChild(); n != null; n = n.getNextSibling()) {
            if (n.getNodeType() == Node.COMMENT_NODE) drop.add(n);
            if (hasElement && n.getNodeType() == Node.TEXT_NODE && n.getTextContent().isBlank()) drop.add(n);
            if (n instanceof Element k) stripWhitespace(k);
        }
        drop.forEach(e::removeChild);
    }

    /** Tells {@link #add} where a new child belongs among its siblings. */
    public interface ChildOrder {
        /** The existing child to insert before, or null to append. */
        Node insertBefore(Element parent, String newChildStep, List<Element> existing);
    }
}
