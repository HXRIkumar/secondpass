package dev.secondpass.agent;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import dev.secondpass.llm.Llm;

import java.io.IOException;
import java.math.BigDecimal;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.List;

/** The step-by-step record of one case: what was looked at, what was done and what it cost. */
public final class Trace {
    private static final ObjectMapper JSON = new ObjectMapper();
    private final List<ObjectNode> steps = new ArrayList<>();
    private final long started = System.currentTimeMillis();
    int modelCalls;
    long inputTokens, cachedTokens, outputTokens;
    BigDecimal cost = BigDecimal.ZERO;

    /** Adds a step and returns it so the caller can attach details. */
    public ObjectNode step(String kind, String did) {
        ObjectNode n = JSON.createObjectNode();
        n.put("step", steps.size() + 1).put("kind", kind).put("did", did).put("at_ms", System.currentTimeMillis() - started);
        steps.add(n);
        return n;
    }

    public void spent(ObjectNode step, Llm.Reply r) {
        modelCalls++;
        inputTokens += r.inputTokens();
        cachedTokens += r.cachedTokens();
        outputTokens += r.outputTokens();
        cost = cost.add(r.cost());
        step.put("input_tokens", r.inputTokens()).put("cached_tokens", r.cachedTokens()).put("output_tokens", r.outputTokens())
                .put("cost_usd", r.cost()).put("model_ms", r.millis()).put("replayed", r.replayed());
    }

    public double seconds() { return (System.currentTimeMillis() - started) / 1000.0; }

    public List<ObjectNode> steps() { return steps; }

    public void write(Path file) throws IOException {
        StringBuilder sb = new StringBuilder();
        for (ObjectNode n : steps) sb.append(n.toString()).append('\n');
        Files.writeString(file, sb.toString(), StandardOpenOption.CREATE, StandardOpenOption.TRUNCATE_EXISTING);
    }
}
