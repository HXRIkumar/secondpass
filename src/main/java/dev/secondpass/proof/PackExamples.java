package dev.secondpass.proof;

import dev.secondpass.doc.InvoiceDoc;
import dev.secondpass.rules.RulePack;
import dev.secondpass.rules.Validator;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.stream.Stream;

/**
 * The example invoices a publisher ships with one version of its rules, as address-to-value maps. Only examples
 * that pass that version's own rules count. They are read from the rule files on disk once per pack version.
 */
final class PackExamples {
    private static final Map<String, List<Map<String, String>>> CACHE = new ConcurrentHashMap<>();

    private PackExamples() {}

    static List<Map<String, String>> passing(Validator validator, String packId, String version) {
        return CACHE.computeIfAbsent(packId + "@" + version, k -> read(validator, packId, version));
    }

    private static List<Map<String, String>> read(Validator validator, String packId, String version) {
        RulePack pack = validator.pack(packId, version);
        List<Map<String, String>> out = new ArrayList<>();
        try {
            for (String dir : pack.examples().values()) {
                Path folder = validator.root(pack).resolve(dir);
                if (!Files.isDirectory(folder)) continue;
                try (Stream<Path> files = Files.list(folder)) {
                    for (Path f : files.filter(p -> p.toString().endsWith(".xml")).sorted().toList()) {
                        InvoiceDoc doc;
                        try {
                            doc = InvoiceDoc.parse(Files.readAllBytes(f));
                        } catch (RuntimeException e) {
                            continue;
                        }
                        if (validator.validate(packId, version, doc).passes()) out.add(doc.leaves());
                    }
                }
            }
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        return List.copyOf(out);
    }
}
