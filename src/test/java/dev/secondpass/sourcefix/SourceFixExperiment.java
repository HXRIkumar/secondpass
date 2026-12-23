package dev.secondpass.sourcefix;

import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import dev.secondpass.cli.Main;
import dev.secondpass.sourcefix.Fixture.Fault;
import dev.secondpass.sourcefix.Fixture.Scenario;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.stream.Stream;

/**
 * Plants each fault type on a fresh synthetic tenant over many seeds and batch sizes, runs the engine and grades
 * the answer against what was planted. History harm is computed by applying the returned patches to the history
 * invoices, not read from the answer.
 *
 * Usage: SourceFixExperiment [out.json] [seeds at 50] [seeds at 500] [seeds at 5000]
 */
public final class SourceFixExperiment {

    record Run(Fault fault, int batchSize, long seed, int cases, int history, Grade grade, double seconds,
               int suspectFlagged, int suspectRight, int wrongHistory) {}

    public static void main(String[] args) throws IOException {
        if (!Fixture.available()) throw new IllegalStateException("official rule files not found under SECONDPASS_HOME");
        Path out = Paths.get(args.length > 0 ? args[0] : "results/sourcefix-planted.json");
        int[] sizes = {50, 500, 5000};
        int[] seeds = {
                args.length > 1 ? Integer.parseInt(args[1]) : 20,
                args.length > 2 ? Integer.parseInt(args[2]) : 3,
                args.length > 3 ? Integer.parseInt(args[3]) : 1};
        List<Run> runs = new ArrayList<>();
        for (Fault fault : Fault.values()) {
            for (int s = 0; s < sizes.length; s++) {
                for (int seed = 1; seed <= seeds[s]; seed++) {
                    runs.add(once(fault, sizes[s], 1000L * sizes[s] + seed));
                    Run r = runs.getLast();
                    System.out.printf("%-24s n=%-5d seed=%-7d cases=%-5d named=%s exact=%s wrong=%s refused=%d/%d harm=%d %.1fs%n",
                            fault, r.batchSize, r.seed, r.cases, r.grade.causeNamed(), r.grade.patchExact(), r.grade.wrongPatch(),
                            r.grade.refusedRight(), r.grade.refusalsDue(), r.grade.historyHarm(), r.seconds);
                }
            }
        }
        Files.createDirectories(out.toAbsolutePath().getParent());
        Main.JSON.writeValue(out.toFile(), report(runs, sizes, seeds));
        System.out.println("wrote " + out);
    }

    static Run once(Fault fault, int size, long seed) throws IOException {
        Path dir = Files.createTempDirectory("sourcefix-");
        try {
            Scenario s = Fixture.build(dir, fault, seed, size, historySize(size));
            Batch batch = Batch.load(s.batchDir());
            long t0 = System.nanoTime();
            BatchAnswer a = new SourceFix(Fixture.validator()).run(batch, Fixture.tenant(s.tenantDir()));
            double seconds = (System.nanoTime() - t0) / 1e9;
            Grade g = Grade.of(s, a);
            Set<String> flagged = new HashSet<>();
            a.explain().forEach(x -> { if (x.suspectHistory() != null) flagged.addAll(x.suspectHistory()); });
            int right = (int) flagged.stream().filter(s.wrongHistory()::contains).count();
            return new Run(fault, size, seed, batch.cases().size(), batch.history().size(), g, seconds,
                    flagged.size(), right, s.wrongHistory().size());
        } finally {
            try (Stream<Path> walk = Files.walk(dir)) {
                walk.sorted(Comparator.reverseOrder()).forEach(p -> p.toFile().delete());
            }
        }
    }

    /** History sent with each batch: as many invoices as the batch, at least 20 and at most 500. */
    static int historySize(int batchSize) {
        return Math.max(20, Math.min(batchSize, 500));
    }

    static ObjectNode report(List<Run> runs, int[] sizes, int[] seeds) {
        ObjectNode root = Fixture.JSON.createObjectNode();
        root.put("pack", Fixture.PACK);
        root.put("version", Fixture.VERSION);
        root.put("history_size", "max(20, min(batch size, 500)) invoices that pass the official rules");
        ObjectNode plan = root.putObject("seeds_per_batch_size");
        for (int i = 0; i < sizes.length; i++) plan.put(String.valueOf(sizes[i]), seeds[i]);
        root.put("cpus", Runtime.getRuntime().availableProcessors());
        ObjectNode byFault = root.putObject("by_fault");
        for (Fault f : Fault.values()) {
            List<Run> rs = runs.stream().filter(r -> r.fault == f).toList();
            ObjectNode o = byFault.putObject(f.name().toLowerCase());
            o.put("runs", rs.size());
            o.put("cause_named_rate", rate(rs.stream().filter(r -> r.grade.causeNamed()).count(), rs.size()));
            o.put("patch_exactly_right_rate", rate(rs.stream().filter(r -> r.grade.patchExact()).count(), rs.size()));
            o.put("wrong_patch_rate", rate(rs.stream().filter(r -> r.grade.wrongPatch()).count(), rs.size()));
            int due = rs.stream().mapToInt(r -> r.grade.refusalsDue()).sum();
            int right = rs.stream().mapToInt(r -> r.grade.refusedRight()).sum();
            if (due > 0) o.put("correctly_refused_rate", rate(right, due));
            else o.putNull("correctly_refused_rate");
            o.put("refusals_due", due);
            o.put("history_invoices_changed_by_patches", rs.stream().mapToInt(r -> r.grade.historyHarm()).sum());
            o.put("runs_with_history_harm", rs.stream().filter(r -> r.grade.historyHarm() > 0).count());
            int wrong = rs.stream().mapToInt(r -> r.wrongHistory).sum();
            if (wrong > 0) {
                int flagged = rs.stream().mapToInt(r -> r.suspectFlagged).sum();
                int hit = rs.stream().mapToInt(r -> r.suspectRight).sum();
                ObjectNode sh = o.putObject("passing_history_that_is_wrong");
                sh.put("wrong_in_history", wrong);
                sh.put("flagged", flagged);
                sh.put("flagged_and_wrong", hit);
                sh.put("precision", rate(hit, flagged));
                sh.put("recall", rate(hit, wrong));
            }
            ObjectNode secs = o.putObject("seconds_by_batch_size");
            for (int size : sizes) {
                List<Double> t = rs.stream().filter(r -> r.batchSize == size).map(r -> r.seconds).sorted().toList();
                if (t.isEmpty()) continue;
                ObjectNode ts = secs.putObject(String.valueOf(size));
                ts.put("runs", t.size());
                ts.put("median", round(t.get(t.size() / 2)));
                ts.put("max", round(t.getLast()));
                ts.put("median_cases", rs.stream().filter(r -> r.batchSize == size).map(r -> r.cases).sorted().toList().get(t.size() / 2));
            }
        }
        ArrayNode all = root.putArray("runs");
        for (Run r : runs) {
            ObjectNode o = all.addObject();
            o.put("fault", r.fault.name().toLowerCase());
            o.put("batch_size", r.batchSize);
            o.put("seed", r.seed);
            o.put("cases", r.cases);
            o.put("history", r.history);
            o.put("cause_named", r.grade.causeNamed());
            o.put("patch_exact", r.grade.patchExact());
            o.put("wrong_patch", r.grade.wrongPatch());
            o.put("refused_right", r.grade.refusedRight());
            o.put("refusals_due", r.grade.refusalsDue());
            o.put("history_harm", r.grade.historyHarm());
            o.put("seconds", round(r.seconds));
        }
        return root;
    }

    private static double rate(long n, long of) {
        return of == 0 ? 0 : Math.round(1000.0 * n / of) / 1000.0;
    }

    private static double round(double s) {
        return Math.round(s * 100) / 100.0;
    }
}
