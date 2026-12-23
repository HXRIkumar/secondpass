package dev.secondpass.sourcefix;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.secondpass.doc.InvoiceDoc;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

/** A batch folder as the contract lays it out: batch.json, cases/<id>/invoice.xml and history/<id>.xml. */
public record Batch(String batchId, String tenant, String pack, String version, List<Item> cases, List<Item> history) {

    /** One invoice of the batch: a rejected case or a history invoice that currently passes. */
    public record Item(String id, InvoiceDoc doc) {}

    public static Batch load(Path dir) throws IOException {
        JsonNode b = new ObjectMapper().readTree(dir.resolve("batch.json").toFile());
        List<Item> cases = new ArrayList<>();
        for (JsonNode id : b.path("case_ids")) {
            Path xml = dir.resolve("cases").resolve(id.asText()).resolve("invoice.xml");
            cases.add(new Item(id.asText(), InvoiceDoc.parse(Files.readAllBytes(xml))));
        }
        List<Item> history = new ArrayList<>();
        for (JsonNode h : b.path("history")) {
            Path xml = historyFile(dir, h.asText());
            String name = xml.getFileName().toString();
            history.add(new Item(name.substring(0, name.length() - 4), InvoiceDoc.parse(Files.readAllBytes(xml))));
        }
        return new Batch(b.path("batch_id").asText(), b.path("tenant").asText(), b.path("pack").asText(),
                b.path("version").asText(), cases, history);
    }

    /** A history entry may be an id, a file name or a path relative to the batch folder. */
    private static Path historyFile(Path dir, String entry) {
        String file = entry.endsWith(".xml") ? entry : entry + ".xml";
        Path direct = dir.resolve(file);
        if (file.contains("/") && Files.exists(direct)) return direct;
        return dir.resolve("history").resolve(Path.of(file).getFileName().toString());
    }
}
