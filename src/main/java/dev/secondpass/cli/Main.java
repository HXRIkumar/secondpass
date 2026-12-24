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
                      case --case <dir> --tenant <dir> --out <dir> [--answers <file>] [--arm <name>]
                                                             correct one rejected invoice (arm from --arm or SECONDPASS_ARM, default full)
                      unit-tests <pack> <version> <dir> <out.json> run the publisher's unit tests under a folder
                      batch --batch <dir> --tenant <dir> --out <dir>
                                                             find the one cause behind a batch of rejections, prove the fix by replay
                      canary --cases <dir> --tenants <dir> --ids <file> --out <dir> (--write <file> [--runs 3] | --baseline <file>)
                             [--replay yes]                  run a fixed set of cases fresh to notice a model that got worse; --write
                                                             records a baseline, --baseline compares with one and exits 2 on an alarm
                      serve --data <dir> [--port 8080] [--arm <name>] [--tenants <dir> --cases <dir>] [--per-company 40] [--batches <dir>]
                            [--examples <pack>@<version>]    run the case desk and its screens on this machine; --examples adds a room
                                                             holding the publisher's own example invoices for that version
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
            case "case" -> {
                var opt = options(args);
                String armName = opt.getOrDefault("arm", System.getenv().getOrDefault("SECONDPASS_ARM", "full"));
                var arm = dev.secondpass.agent.Arm.of(armName);
                var llm = arm.model() ? dev.secondpass.llm.Llm.fromEnv(Validator.defaultHome()) : null;
                String memory = opt.getOrDefault("memory", System.getenv("SECONDPASS_MEMORY"));
                var answer = new dev.secondpass.agent.CaseRunner(validator, llm, arm, memory == null || memory.isBlank() ? null : Path.of(memory)).run(Path.of(opt.get("case")), Path.of(opt.get("tenant")),
                        Path.of(opt.get("out")), opt.containsKey("answers") ? Path.of(opt.get("answers")) : null);
                System.err.println(answer.path("case_id").asText() + " arm=" + armName + " passes=" + answer.path("passes").asBoolean()
                        + " questions=" + answer.path("questions").size() + " calls=" + answer.path("usage").path("model_calls").asInt());
            }
            case "canary" -> {
                var opt = options(args);
                var arm = dev.secondpass.agent.Arm.of("full");
                var llm = dev.secondpass.llm.Llm.fromEnv(Validator.defaultHome());
                // Stored answers would hide a change at the provider. --replay yes keeps them, for drills with a planted fault.
                llm.replay("yes".equals(opt.get("replay")));
                var runner = new dev.secondpass.agent.CaseRunner(validator, llm, arm);
                var ids = Files.readAllLines(Path.of(opt.get("ids"))).stream().map(String::strip).filter(l -> !l.isEmpty() && !l.startsWith("#")).toList();
                Path cases = Path.of(opt.get("cases")), tenants = Path.of(opt.get("tenants")), out = Path.of(opt.get("out"));
                if (opt.containsKey("write")) {
                    var runs = new java.util.ArrayList<com.fasterxml.jackson.databind.node.ObjectNode>();
                    int n = Integer.parseInt(opt.getOrDefault("runs", "3"));
                    for (int i = 1; i <= n; i++) {
                        runs.add(dev.secondpass.agent.Canary.run(runner, cases, tenants, ids, out.resolve("run-" + i)));
                        System.err.println("run " + i + ": resolved " + runs.getLast().path("resolved_count").asInt() + " of " + ids.size()
                                + ", refused " + runs.getLast().path("refused").asInt() + " of " + runs.getLast().path("proposed").asInt() + " proposals");
                    }
                    var baseline = dev.secondpass.agent.Canary.baseline(runs);
                    baseline.put("model", llm.model()).put("arm", arm.name()).put("made", java.time.LocalDate.now().toString());
                    JSON.writeValue(Path.of(opt.get("write")).toFile(), baseline);
                    System.out.println(baseline.path("steady").size() + " of " + ids.size() + " cases were resolved in all " + n + " runs.");
                } else {
                    var baseline = JSON.readTree(Path.of(opt.get("baseline")).toFile());
                    var reading = dev.secondpass.agent.Canary.run(runner, cases, tenants, ids, out);
                    var alarms = dev.secondpass.agent.Canary.alarms(baseline, reading, dev.secondpass.agent.Canary.Limits.DEFAULT);
                    reading.put("model", llm.model()).put("fault", llm.fault().kind());
                    reading.set("alarms", JSON.valueToTree(alarms));
                    Files.createDirectories(out);
                    JSON.writeValue(out.resolve("reading.json").toFile(), reading);
                    System.out.println("resolved " + reading.path("resolved_count").asInt() + " of " + ids.size() + "; the checker refused "
                            + reading.path("refused").asInt() + " of " + reading.path("proposed").asInt() + " proposals; "
                            + reading.path("failed_calls").asInt() + " of " + reading.path("asked").asInt() + " calls failed; $" + reading.path("cost_usd").asDouble());
                    if (alarms.isEmpty()) {
                        System.out.println("The model looks the same as in the baseline.");
                    } else {
                        alarms.forEach(a -> System.out.println("ALARM: " + a));
                        System.exit(2);
                    }
                }
            }
            case "batch" -> dev.secondpass.sourcefix.BatchMain.main(java.util.Arrays.copyOfRange(args, 1, args.length));
            case "exp-swap" -> SwapExperiment.run(validator, args[1], args[2], Path.of(args[3]));
            case "unit-tests" -> {
                var result = dev.secondpass.rules.UnitTests.run(validator, args[1], args[2], Path.of(args[3]));
                JSON.writeValue(Path.of(args[4]).toFile(), result);
                result.remove("problems");
                System.out.println(JSON.writeValueAsString(result));
            }
            case "serve" -> {
                var opt = options(args);
                var home = Validator.defaultHome();
                String armName = opt.getOrDefault("arm", System.getenv().getOrDefault("SECONDPASS_ARM", "full"));
                var arm = dev.secondpass.agent.Arm.of(armName);
                var llm = arm.model() ? dev.secondpass.llm.Llm.fromEnv(home) : null;
                var settings = dev.secondpass.web.App.Settings.defaults(Path.of(opt.getOrDefault("data", "var/desk")).toAbsolutePath(), arm);
                var app = new dev.secondpass.web.App(validator, llm, settings);
                app.restore();
                if (opt.containsKey("cases")) {
                    int n = app.seed(Path.of(opt.get("tenants")), Path.of(opt.get("cases")), Integer.parseInt(opt.getOrDefault("per-company", "40")));
                    System.err.println("Loaded " + n + " rejected invoices for " + app.desk().tenants().size() + " companies.");
                }
                if (opt.containsKey("batches")) {
                    int n = app.seedBatches(Path.of(opt.get("tenants")), Path.of(opt.get("batches")));
                    System.err.println("Loaded " + n + " rejected invoices from batches for " + app.desk().tenants().size() + " companies.");
                }
                if (opt.containsKey("examples")) {
                    String[] pv = opt.get("examples").split("@", 2);
                    int n = app.seedExamples(pv[0], pv[1]);
                    System.err.println("Loaded " + n + " of the publisher's example invoices for " + opt.get("examples") + ".");
                }
                app.resume();
                dev.secondpass.web.Http http;
                try {
                    http = new dev.secondpass.web.Http(app, Integer.parseInt(opt.getOrDefault("port", "8080")));
                } catch (java.net.BindException e) {
                    System.err.println("Port " + opt.getOrDefault("port", "8080") + " is taken. Choose another with --port.");
                    System.exit(1);
                    return;
                }
                System.err.println("SecondPass is running at http://127.0.0.1:" + http.port() + "  (arm " + armName
                        + (llm == null ? ", no model" : ", model " + llm.model() + (llm.available() ? "" : " not reachable")) + ")");
                Thread.currentThread().join();
            }
            default -> throw new IllegalArgumentException("Unknown command " + args[0]);
        }
    }

    private static java.util.Map<String, String> options(String[] args) {
        var out = new java.util.LinkedHashMap<String, String>();
        for (int i = 1; i + 1 < args.length; i += 2) {
            if (!args[i].startsWith("--")) throw new IllegalArgumentException("Expected an option, got " + args[i]);
            out.put(args[i].substring(2), args[i + 1]);
        }
        return out;
    }
}
