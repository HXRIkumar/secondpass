package dev.secondpass.experiments;

import dev.secondpass.rules.RulePack;
import dev.secondpass.rules.Validator;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.stream.Stream;

/** The official examples of a pack that pass its own rules, read from the rule files on disk. */
final class Examples {
    private Examples() {}

    static Map<String, byte[]> passing(Validator validator, String packId, String version) {
        RulePack pack = validator.pack(packId, version);
        Map<String, byte[]> out = new LinkedHashMap<>();
        try {
            for (String dir : pack.examples().values()) {
                try (Stream<Path> files = Files.list(validator.root(pack).resolve(dir))) {
                    for (Path f : files.filter(p -> p.toString().endsWith(".xml")).sorted().toList()) {
                        byte[] xml = Files.readAllBytes(f);
                        if (validator.check(packId, version, xml).passes()) out.put(f.getFileName().toString(), xml);
                    }
                }
            }
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        return out;
    }
}
