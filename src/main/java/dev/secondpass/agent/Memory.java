package dev.secondpass.agent;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import dev.secondpass.doc.InvoiceDoc;
import dev.secondpass.doc.Locations;
import dev.secondpass.proof.Op;
import dev.secondpass.proof.Proof;
import dev.secondpass.rules.Finding;
import dev.secondpass.rules.Report;
import dev.secondpass.tenant.Evidence;
import dev.secondpass.tenant.Tenant;
import dev.secondpass.tenant.Transforms;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * What one company's earlier cases taught, kept in that company's own folder and nowhere else.
 * <ul>
 * <li>Answers: a person said what a record's empty field should hold. Kept under record and field, so the same
 *     question about the same record is not asked twice.</li>
 * <li>Recipes: where in a kind of document a field's value was found (the label in front of it). A recipe can
 *     point at a value in a new document without asking the model to search for it.</li>
 * </ul>
 * Memory only proposes. Every remembered answer and every replayed recipe goes through the same checker
 * as any other change, so memory cannot lower the bar for what gets written.
 */
public final class Memory {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final int LABEL_MAX = 48;

    public record Answer(String ref, String field, String value, String by, String at, String caseId) {}

    public record Recipe(String path, String docType, String label, boolean wholeLine, String via, String caseId) {}

    /** A change a recipe points at, and the recipe it came from. */
    public record Replayed(Op op, Recipe recipe) {}

    private final Path answers, recipes;

    public Memory(Path tenantMemoryDir) {
        try {
            Files.createDirectories(tenantMemoryDir);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        this.answers = tenantMemoryDir.resolve("answers.jsonl");
        this.recipes = tenantMemoryDir.resolve("recipes.jsonl");
    }

    // ---------------------------------------------------------------- answers

    /** Invoice address to the remembered answer, for mapped fields whose record still holds nothing. */
    public Map<String, Answer> recall(Evidence ev, InvoiceDoc doc) {
        Map<String, Answer> known = new LinkedHashMap<>();
        for (JsonNode n : read(answers)) {
            Answer a = JSON.convertValue(n, Answer.class);
            known.put(a.ref() + "|" + a.field(), a);
        }
        Map<String, Answer> out = new LinkedHashMap<>();
        if (known.isEmpty()) return out;
        for (Evidence.Mapped m : ev.mapped(doc.docType())) {
            if (m.ref() == null || m.value() != null && !m.value().isBlank()) continue;
            Answer a = known.get(m.ref() + "|" + m.field());
            if (a != null) out.put(m.path(), a);
        }
        return out;
    }

    /** Keeps a person's answer under the record field that feeds the address. Answers for unmapped addresses are not kept. */
    public boolean remember(Evidence ev, String docType, String path, String value, String by, String at, String caseId) {
        for (Evidence.Mapped m : ev.mapped(docType)) {
            if (!m.path().equals(path) || m.ref() == null) continue;
            for (JsonNode n : read(answers)) {
                if (n.path("ref").asText().equals(m.ref()) && n.path("field").asText().equals(m.field()) && n.path("value").asText().equals(value)) return false;
            }
            append(answers, JSON.valueToTree(new Answer(m.ref(), m.field(), value, by, at, caseId)));
            return true;
        }
        return false;
    }

    // ---------------------------------------------------------------- recipes

    /** Learns where the value sat in the document: the label in front of it on the same line. */
    public boolean learn(Op op, Tenant.Doc doc, String caseId) {
        Proof p = op.proof();
        if (p == null || p.span() == null || doc == null) return false;
        String text = doc.text(), span = p.span().strip();
        int at = text.indexOf(span);
        if (span.isEmpty() || at < 0 || text.indexOf(span, at + 1) >= 0) return false;
        int lineStart = text.lastIndexOf('\n', at - 1) + 1;
        String before = text.substring(lineStart, at);
        int cut = Math.max(Math.max(before.lastIndexOf(". "), before.lastIndexOf("; ")), before.length() - LABEL_MAX - 1);
        String label = before.substring(Math.max(0, cut + 1)).strip();
        if (label.length() < 3 || label.chars().anyMatch(Character::isDigit)) return false;
        int lineEnd = text.indexOf('\n', at);
        String rest = text.substring(at, lineEnd < 0 ? text.length() : lineEnd).strip();
        Recipe r = new Recipe(op.path().replaceAll("\\[\\d+]", ""), doc.type(), label, span.contains(" ") && rest.equals(span),
                p.via() == null ? "identity" : p.via(), caseId);
        if (span.contains(" ") && !r.wholeLine()) return false;
        for (JsonNode n : read(recipes)) {
            if (n.path("path").asText().equals(r.path()) && n.path("docType").asText().equals(r.docType()) && n.path("label").asText().equals(r.label())) return false;
        }
        append(recipes, JSON.valueToTree(r));
        return true;
    }

    /** Changes the recipes point at for fields the remaining failures are about. Two documents that disagree give nothing. */
    public List<Replayed> replay(Evidence ev, InvoiceDoc doc, Report report, List<Op> taken) {
        List<Replayed> out = new ArrayList<>();
        List<Recipe> all = new ArrayList<>();
        for (JsonNode n : read(recipes)) all.add(JSON.convertValue(n, Recipe.class));
        if (all.isEmpty()) return out;
        for (Evidence.Mapped m : ev.mapped(doc.docType())) {
            if (m.ref() == null || taken.stream().anyMatch(o -> o.path().equals(m.path())) || !failing(report, m.path())) continue;
            String shape = m.path().replaceAll("\\[\\d+]", "");
            Map<String, Replayed> found = new LinkedHashMap<>();
            for (Recipe r : all) {
                if (!r.path().equals(shape)) continue;
                for (Tenant.Doc d : ev.documents().values()) {
                    if (!d.type().equals(r.docType())) continue;
                    String[] hit = extract(d.text(), r);
                    if (hit == null) continue;
                    String value;
                    try {
                        value = Transforms.apply(r.via(), hit[0], null);
                    } catch (RuntimeException e) {
                        continue;
                    }
                    if (value == null || value.isBlank()) continue;
                    Proof proof = Proof.document(d.id(), hit[1], hit[0], r.via());
                    found.putIfAbsent(value, new Replayed(doc.exists(m.path()) ? Op.set(m.path(), value, proof) : Op.add(m.path(), value, proof), r));
                }
            }
            if (found.size() == 1) out.add(found.values().iterator().next());
        }
        return out;
    }

    /** The value after the label and the line it stands on, or null unless the label occurs exactly once. */
    static String[] extract(String text, Recipe r) {
        int at = text.indexOf(r.label());
        if (at < 0 || text.indexOf(r.label(), at + 1) >= 0) return null;
        int from = at + r.label().length();
        int lineEnd = text.indexOf('\n', from);
        if (lineEnd < 0) lineEnd = text.length();
        String rest = text.substring(from, lineEnd).strip();
        if (rest.isEmpty()) return null;
        String value = r.wholeLine() ? rest : rest.split("\\s+")[0].replaceAll("[.,;]+$", "");
        if (value.isEmpty()) return null;
        int lineStart = text.lastIndexOf('\n', at) + 1;
        return new String[]{value, text.substring(lineStart, lineEnd).strip()};
    }

    private static boolean failing(Report report, String path) {
        for (Finding f : report.findings()) {
            if (!f.fatal()) continue;
            String address = Locations.address(f.location());
            if (address != null && Kernel.concerns(path, address, f.test())) return true;
        }
        return false;
    }

    public int answerCount() { return read(answers).size(); }

    public int recipeCount() { return read(recipes).size(); }

    // ---------------------------------------------------------------- files

    private static List<JsonNode> read(Path file) {
        List<JsonNode> out = new ArrayList<>();
        if (!Files.exists(file)) return out;
        try {
            for (String line : Files.readAllLines(file, StandardCharsets.UTF_8)) {
                if (!line.isBlank()) out.add(JSON.readTree(line));
            }
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        return out;
    }

    private static void append(Path file, ObjectNode row) {
        try (FileChannel ch = FileChannel.open(file, StandardOpenOption.CREATE, StandardOpenOption.WRITE, StandardOpenOption.APPEND);
             FileLock ignored = ch.lock()) {
            ch.write(StandardCharsets.UTF_8.encode(row.toString() + "\n"));
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }
}
