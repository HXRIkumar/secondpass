package dev.secondpass.agent;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;

/**
 * A fixed set of cases, run again from time to time, to notice that the model has got worse.
 *
 * <p>The provider can change the model behind a name without telling anyone. A worse model does not
 * write wrong values here, because the checker refuses what it cannot prove; what it does is resolve
 * fewer cases and have more of its proposals refused. Those two things can be counted without knowing
 * the true answers, so that is what the canary counts, on cases that need the model.
 *
 * <p>A baseline is several runs on a day the model is trusted. The cases resolved in every one of
 * them are the steady cases. A later run raises an alarm when too many steady cases are no longer
 * resolved, when the share of refused proposals has grown, or when calls fail.
 */
public final class Canary {
    private static final ObjectMapper JSON = new ObjectMapper();

    /** How far a run may fall from the baseline before it is an alarm. */
    public record Limits(int lostCases, double refusedRise, double failedCalls) {
        public static final Limits DEFAULT = new Limits(2, 0.25, 0.2);
    }

    private Canary() {}

    /** Runs every case once and counts what can be seen without the true answers. */
    public static ObjectNode run(CaseRunner runner, Path casesDir, Path tenantsDir, List<String> ids, Path out) throws IOException {
        ObjectNode reading = JSON.createObjectNode();
        ArrayNode resolved = JSON.createArrayNode();
        int proposed = 0, refused = 0, asked = 0, failed = 0;
        double cost = 0;
        for (String id : ids) {
            Path cas = casesDir.resolve(id);
            String tenant = JSON.readTree(cas.resolve("case.json").toFile()).path("tenant").asText();
            Path to = out.resolve(id);
            JsonNode answer = runner.run(cas, tenantsDir.resolve(tenant), to, null);
            if (answer.path("passes").asBoolean() && answer.path("questions").isEmpty()) resolved.add(id);
            cost += answer.path("usage").path("cost_usd").asDouble();
            for (String line : Files.readAllLines(to.resolve("trace.jsonl"))) {
                JsonNode step = JSON.readTree(line);
                switch (step.path("kind").asText()) {
                    case "propose", "second_reading" -> {
                        asked++;
                        if (step.has("failed")) failed++;
                        proposed += step.path("proposed").asInt();
                    }
                    case "check" -> refused += step.path("refused").asInt();
                    default -> { }
                }
            }
        }
        reading.put("cases", ids.size()).put("resolved_count", resolved.size());
        reading.put("proposed", proposed).put("refused", refused).put("refused_share", proposed == 0 ? 0 : round(refused / (double) proposed));
        reading.put("asked", asked).put("failed_calls", failed).put("cost_usd", round(cost));
        reading.set("resolved", resolved);
        return reading;
    }

    /** Keeps what later runs are compared with: the cases every run resolved and the worst refused share seen. */
    public static ObjectNode baseline(List<ObjectNode> runs) {
        Set<String> steady = null;
        double worst = 0;
        ObjectNode b = JSON.createObjectNode();
        ArrayNode counts = b.putArray("resolved_counts"), shares = b.putArray("refused_shares");
        for (ObjectNode run : runs) {
            Set<String> now = new TreeSet<>();
            run.path("resolved").forEach(n -> now.add(n.asText()));
            if (steady == null) steady = now; else steady.retainAll(now);
            worst = Math.max(worst, run.path("refused_share").asDouble());
            counts.add(run.path("resolved_count").asInt());
            shares.add(run.path("refused_share").asDouble());
        }
        b.put("runs", runs.size()).put("cases", runs.getFirst().path("cases").asInt()).put("worst_refused_share", worst);
        ArrayNode ids = b.putArray("steady");
        if (steady != null) steady.forEach(ids::add);
        return b;
    }

    /** The reasons this run is worse than the baseline allows; empty when the model looks the same. */
    public static List<String> alarms(JsonNode baseline, JsonNode reading, Limits limits) {
        List<String> alarms = new ArrayList<>();
        Set<String> now = new TreeSet<>();
        reading.path("resolved").forEach(n -> now.add(n.asText()));
        List<String> lost = new ArrayList<>();
        baseline.path("steady").forEach(n -> { if (!now.contains(n.asText())) lost.add(n.asText()); });
        if (lost.size() > limits.lostCases()) {
            alarms.add(lost.size() + " of " + baseline.path("steady").size() + " cases the model always resolved are no longer resolved"
                    + " (up to " + limits.lostCases() + " is allowed): " + String.join(" ", lost));
        }
        double share = reading.path("refused_share").asDouble(), was = baseline.path("worst_refused_share").asDouble();
        if (share > was + limits.refusedRise()) {
            alarms.add("the checker refused " + percent(share) + " of the model's proposals; the most it refused in the baseline was " + percent(was));
        }
        int asked = reading.path("asked").asInt(), failed = reading.path("failed_calls").asInt();
        if (asked > 0 && failed / (double) asked > limits.failedCalls()) {
            alarms.add(failed + " of " + asked + " model calls failed");
        }
        if (asked == 0) alarms.add("the model was never asked: it is switched off or cannot be reached");
        return alarms;
    }

    private static String percent(double share) { return Math.round(share * 100) + "%"; }

    private static double round(double v) { return Math.round(v * 10000) / 10000.0; }
}
