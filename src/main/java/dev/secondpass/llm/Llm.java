package dev.secondpass.llm;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.io.IOException;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.time.Duration;
import java.util.HexFormat;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

/**
 * The one door to the language model. It asks for an answer in a fixed JSON shape, counts every token,
 * writes the cost to the ledger, retries short outages and stops calling for a while when the provider
 * keeps failing, so the rest of the system can carry on without it.
 */
public final class Llm {
    /** Thrown when the provider cannot be reached or keeps failing. The caller is expected to carry on without a model. */
    public static final class Unavailable extends RuntimeException {
        public Unavailable(String message) { super(message); }
    }

    public record Reply(JsonNode json, long inputTokens, long cachedTokens, long outputTokens, BigDecimal cost, long millis, boolean replayed) {}

    private static final ObjectMapper JSON = new ObjectMapper();
    private static final BigDecimal MILLION = new BigDecimal(1_000_000);
    // USD per million tokens for gpt-6-luna, from the provider's price page on 2026-12-23.
    private static final BigDecimal IN = new BigDecimal("0.10"), CACHED = new BigDecimal("0.01"), OUT = new BigDecimal("0.50");

    private final String model;
    private final String key;
    private final Ledger ledger;
    private final Path cacheDir;
    private final String endpoint;
    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).build();
    private final AtomicInteger failures = new AtomicInteger();
    private final AtomicLong openUntil = new AtomicLong();
    private final Fault fault;
    private volatile boolean replay = !"off".equals(System.getenv("SECONDPASS_LLM_CACHE"));

    public Llm(Path home, String model, BigDecimal cap) throws IOException {
        this(home, model, cap, System.getenv("SECONDPASS_LLM_ENDPOINT"), Fault.of(System.getenv("SECONDPASS_LLM_FAULT")));
    }

    /** @param fault a deliberate fault for drills, or {@link Fault#NONE} */
    public Llm(Path home, String model, BigDecimal cap, String override, Fault fault) throws IOException {
        this.fault = fault;
        this.model = model;
        this.key = readKey(home);
        this.ledger = new Ledger(home.resolve("var/spend"), cap);
        this.cacheDir = home.resolve("var/llm-cache");
        Files.createDirectories(cacheDir);
        this.endpoint = override == null || override.isBlank() ? "https://api.openai.com/v1/responses" : override;
    }

    public static Llm fromEnv(Path home) throws IOException {
        String model = env("SECONDPASS_MODEL", "gpt-6-luna");
        return new Llm(home, model, new BigDecimal(env("SECONDPASS_SPEND_CAP", "4.80")));
    }

    private static String env(String name, String fallback) {
        String v = System.getenv(name);
        return v == null || v.isBlank() ? fallback : v;
    }

    private static String readKey(Path home) throws IOException {
        String k = System.getenv("OPENAI_API_KEY");
        if (k != null && !k.isBlank()) return k.strip();
        Path env = home.resolve(".env");
        if (Files.exists(env)) {
            for (String line : Files.readAllLines(env)) {
                if (line.startsWith("OPENAI_API_KEY=")) return line.substring(15).strip().replaceAll("^[\"']|[\"']$", "");
            }
        }
        return null;
    }

    public String model() { return model; }

    public Ledger ledger() { return ledger; }

    public boolean available() {
        return !fault.down() && key != null && System.currentTimeMillis() >= openUntil.get();
    }

    public Fault fault() { return fault; }

    /** False makes every call go to the provider, even when the same question was answered before. */
    public void replay(boolean on) { this.replay = on; }

    /**
     * @param purpose   a short label for the ledger
     * @param system    fixed instructions (kept identical across calls so the provider can cache them)
     * @param user      the case material
     * @param schema    strict JSON schema of the answer
     * @param effort    reasoning effort
     * @param maxOutput ceiling on output tokens, also used to work out the worst-case cost before calling
     */
    public Reply ask(String purpose, String system, String user, JsonNode schema, String effort, int maxOutput) {
        if (fault.down()) throw new Unavailable("The model provider is switched off for this drill.");
        Reply r = answer(purpose, system, user, schema, effort, maxOutput);
        // The fault is applied to stored answers too, so a drill reuses what was already paid for.
        return fault == Fault.NONE ? r
                : new Reply(fault.spoil(r.json()), r.inputTokens(), r.cachedTokens(), r.outputTokens(), r.cost(), r.millis(), r.replayed());
    }

    private Reply answer(String purpose, String system, String user, JsonNode schema, String effort, int maxOutput) {
        ObjectNode body = JSON.createObjectNode();
        body.put("model", model);
        var input = body.putArray("input");
        input.addObject().put("role", "developer").put("content", system);
        input.addObject().put("role", "user").put("content", user);
        ObjectNode format = body.putObject("text").putObject("format");
        format.put("type", "json_schema").put("name", "answer").put("strict", true).set("schema", schema);
        body.putObject("reasoning").put("effort", effort);
        body.put("max_output_tokens", maxOutput);
        body.put("store", false);
        String payload = body.toString();

        Path cached = cacheDir.resolve(sha(payload) + ".json");
        if (replay && Files.exists(cached)) {
            try {
                JsonNode c = JSON.readTree(cached.toFile());
                return new Reply(c.get("json"), c.get("in").asLong(), c.get("cached").asLong(), c.get("out").asLong(),
                        new BigDecimal(c.get("cost").asText()), c.get("millis").asLong(), true);
            } catch (IOException ignored) {
                // fall through to a real call
            }
        }
        if (key == null) throw new Unavailable("No API key is configured.");
        if (System.currentTimeMillis() < openUntil.get()) throw new Unavailable("The model provider is failing; calls are paused.");
        BigDecimal worst = cost(user.length() / 2 + system.length() / 2, 0, maxOutput);
        ledger.reserve(worst);

        long started = System.currentTimeMillis();
        String last = null;
        for (int attempt = 0; attempt < 3; attempt++) {
            if (attempt > 0) sleep(1000L * attempt * attempt);
            try {
                HttpRequest req = HttpRequest.newBuilder(URI.create(endpoint))
                        .timeout(Duration.ofSeconds(90))
                        .header("Authorization", "Bearer " + key)
                        .header("Content-Type", "application/json")
                        .POST(HttpRequest.BodyPublishers.ofString(payload, StandardCharsets.UTF_8)).build();
                HttpResponse<String> res = http.send(req, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
                if (res.statusCode() == 429 || res.statusCode() >= 500) {
                    last = "HTTP " + res.statusCode();
                    continue;
                }
                JsonNode root = JSON.readTree(res.body());
                if (res.statusCode() != 200) {
                    throw new IllegalStateException("The model call was refused: HTTP " + res.statusCode() + " "
                            + root.path("error").path("message").asText(""));
                }
                JsonNode usage = root.path("usage");
                long in = usage.path("input_tokens").asLong(), cachedIn = usage.path("input_tokens_details").path("cached_tokens").asLong();
                long out = usage.path("output_tokens").asLong();
                BigDecimal cost = cost(in, cachedIn, out);
                ledger.record(purpose, model, in, cachedIn, out, cost);
                failures.set(0);
                String text = null;
                for (JsonNode item : root.path("output")) {
                    for (JsonNode part : item.path("content")) {
                        if (part.path("type").asText().equals("output_text")) text = part.path("text").asText();
                    }
                }
                if (text == null) throw new IllegalStateException("The model gave no answer (status " + root.path("status").asText() + ").");
                JsonNode json = JSON.readTree(text);
                long millis = System.currentTimeMillis() - started;
                ObjectNode keep = JSON.createObjectNode();
                keep.set("json", json);
                keep.put("in", in).put("cached", cachedIn).put("out", out).put("cost", cost.toPlainString()).put("millis", millis);
                Files.writeString(cached, keep.toString());
                return new Reply(json, in, cachedIn, out, cost, millis, false);
            } catch (IOException e) {
                last = e.getClass().getSimpleName();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new Unavailable("Interrupted.");
            }
        }
        if (failures.incrementAndGet() >= 3) openUntil.set(System.currentTimeMillis() + 60_000);
        throw new Unavailable("The model provider did not answer (" + last + ").");
    }

    private static BigDecimal cost(long in, long cachedIn, long out) {
        BigDecimal fresh = new BigDecimal(in - cachedIn).multiply(IN);
        BigDecimal reused = new BigDecimal(cachedIn).multiply(CACHED);
        return fresh.add(reused).add(new BigDecimal(out).multiply(OUT)).divide(MILLION, 8, RoundingMode.HALF_UP);
    }

    private static String sha(String s) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(s.getBytes(StandardCharsets.UTF_8)));
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    private static void sleep(long ms) {
        try {
            Thread.sleep(ms);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}
