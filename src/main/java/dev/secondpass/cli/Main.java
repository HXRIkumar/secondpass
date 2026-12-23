package dev.secondpass.cli;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import dev.secondpass.doc.InvoiceDoc;
import dev.secondpass.experiments.SwapExperiment;
import dev.secondpass.rules.Validator;

import java.nio.file.Files;
import java.nio.file.Path;

public final class Main {
    public static final ObjectMapper JSON = new ObjectMapper().enable(SerializationFeature.INDENT_OUTPUT);

    public static void main(String[] args) throws Exception {
        if (args.length == 0) {
            System.err.println("""
                    usage:
                      validate <pack> <version> <file.xml>   run the official rules, print the report as JSON
                      validate-dir <pack> <version> <dir>    validate every .xml under a folder, one JSON line per file
                      leaves <file.xml>                      list every value with its address
                      radar <pack> <old> <new> <out.json> [pairs] compare two rule versions: source, behaviour, release notes
                      exp-swap <pack> <version> <out.json>   evidence A: does the validator notice a wrong value?
                    """);
            System.exit(2);
        }
        Validator validator = new Validator(Validator.defaultHome());
        switch (args[0]) {
            case "validate" -> System.out.println(JSON.writeValueAsString(
                    validator.check(args[1], args[2], Files.readAllBytes(Path.of(args[3])))));
            case "validate-dir" -> {
                try (var files = Files.walk(Path.of(args[3]))) {
                    for (Path f : files.filter(p -> p.toString().endsWith(".xml")).sorted().toList()) {
                        var r = validator.check(args[1], args[2], Files.readAllBytes(f));
                        var line = new java.util.LinkedHashMap<String, Object>();
                        line.put("file", Path.of(args[3]).relativize(f).toString());
                        line.put("passes", r.passes());
                        line.put("fatal", r.fatalRuleIds());
                        line.put("warning", r.warningRuleIds());
                        line.put("findings", r.findings());
                        System.out.println(new ObjectMapper().writeValueAsString(line));
                    }
                }
            }
            case "leaves" -> System.out.println(JSON.writeValueAsString(
                    InvoiceDoc.parse(Files.readAllBytes(Path.of(args[1]))).leaves()));
            case "radar" -> {
                var result = dev.secondpass.radar.Radar.run(validator, args[1], args[2], args[3],
                        new dev.secondpass.radar.Radar.Options(args.length > 5 ? Integer.parseInt(args[5]) : 300, 20261224L));
                Files.createDirectories(Path.of(args[4]).toAbsolutePath().getParent());
                JSON.writeValue(Path.of(args[4]).toFile(), result);
                System.out.println(JSON.writeValueAsString(result.get("arms")));
                System.out.println(JSON.writeValueAsString(result.get("summary")));
            }
            case "exp-swap" -> SwapExperiment.run(validator, args[1], args[2], Path.of(args[3]));
            default -> throw new IllegalArgumentException("Unknown command " + args[0]);
        }
    }
}
