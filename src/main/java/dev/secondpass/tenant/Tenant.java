package dev.secondpass.tenant;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/** One tenant's connector, records and documents, read from its folder. Nothing outside the folder is read. */
public final class Tenant {
    private static final ObjectMapper JSON = new ObjectMapper();
    // A record type names a file under records/, so it may not carry a path of its own.
    private static final Pattern TYPE_NAME = Pattern.compile("[A-Za-z0-9_-]+");

    /** An attached document. {@code about} links it to record keys by record type. */
    public record Doc(String id, String type, String date, Map<String, String> about, String from, String text) {}

    private final Connector connector;
    private final Map<String, List<JsonNode>> records = new LinkedHashMap<>();
    private final List<Doc> documents = new ArrayList<>();

    public Tenant(Path dir) throws IOException {
        connector = JSON.readValue(dir.resolve("connector.json").toFile(), Connector.class);
        for (String type : connector.recordTypes().keySet()) {
            if (!TYPE_NAME.matcher(type).matches()) {
                throw new IllegalArgumentException("record type \"" + type + "\" in " + dir.resolve("connector.json")
                        + " must be letters, digits, dash or underscore");
            }
            Path file = dir.resolve("records").resolve(type + ".jsonl");
            List<JsonNode> rows = new ArrayList<>();
            if (Files.exists(file)) {
                for (String line : Files.readAllLines(file)) {
                    if (!line.isBlank()) rows.add(JSON.readTree(line));
                }
            }
            records.put(type, rows);
        }
        Path docs = dir.resolve("documents");
        if (Files.isDirectory(docs)) {
            try (Stream<Path> files = Files.list(docs)) {
                for (Path p : files.filter(f -> f.toString().endsWith(".json")).sorted().toList()) {
                    JsonNode n = JSON.readTree(p.toFile());
                    Map<String, String> about = new LinkedHashMap<>();
                    if (n.has("about") && n.get("about").isObject()) {
                        n.get("about").properties().forEach(e -> about.put(e.getKey(), e.getValue().asText()));
                    }
                    documents.add(new Doc(n.path("doc_id").asText(), n.path("type").asText(), n.path("date").asText(null),
                            about, n.path("from").asText(null), n.path("text").asText("")));
                }
            }
        }
    }

    public Connector connector() { return connector; }

    public List<JsonNode> records(String type) { return records.getOrDefault(type, List.of()); }

    public Map<String, List<JsonNode>> allRecords() { return records; }

    public List<Doc> documents() { return documents; }
}
