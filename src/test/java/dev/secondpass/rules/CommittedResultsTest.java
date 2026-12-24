package dev.secondpass.rules;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The publishers do not allow their rule files to be passed on, so nothing committed here may carry rule
 * wording or rule logic: results name rules by id only. Needs no rule files on disk.
 */
class CommittedResultsTest {

    private static final ObjectMapper JSON = new ObjectMapper();

    @Test
    void everyRulePackIsMarkedAsNotToBeCopied() throws IOException {
        for (JsonNode pack : JSON.readTree(Path.of("rulepacks.json").toFile())) {
            assertTrue(pack.path("redistributable").isBoolean() && !pack.path("redistributable").asBoolean(),
                    pack.path("id").asText() + "@" + pack.path("version").asText() + " must say \"redistributable\": false");
        }
    }

    @Test
    void radarResultsNameRulesByIdOnly() throws IOException {
        List<Path> files;
        try (Stream<Path> s = Files.list(Path.of("results"))) {
            files = s.filter(p -> p.getFileName().toString().matches("radar-.*\\.json")).toList();
        }
        assertFalse(files.isEmpty());
        for (Path file : files) {
            for (JsonNode rule : JSON.readTree(file.toFile()).path("rules")) {
                for (String field : List.of("message", "logic_before", "logic_after")) {
                    assertFalse(rule.has(field), file + ": rule " + rule.path("id").asText() + " carries " + field);
                }
            }
        }
    }
}
