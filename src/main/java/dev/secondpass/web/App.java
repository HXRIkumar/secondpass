package dev.secondpass.web;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import dev.secondpass.agent.Arm;
import dev.secondpass.desk.Desk;
import dev.secondpass.llm.Llm;
import dev.secondpass.rules.RulePack;
import dev.secondpass.rules.Validator;
import dev.secondpass.send.BuyerFeed;
import dev.secondpass.send.MockAccessPoint;
import dev.secondpass.send.Sender;
import dev.secondpass.sourcefix.Batch;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Semaphore;

/**
 * The running service: the desk, the background work on cases, and for every company a sender and a
 * listener for the buyer's answer.
 *
 * <p>Invoices are sent to a <b>test access point that runs inside this process</b>. It checks what it
 * receives with the official rules and answers the way a real network would, but nothing leaves this
 * machine. One access point is started per rule pack version, and a company sends through exactly one.
 */
public final class App implements AutoCloseable {
    private static final ObjectMapper JSON = new ObjectMapper();

    public record Settings(Path dataDir, Arm arm, double buyerRejectShare, Duration buyerDelay, int atOnce) {
        public static Settings defaults(Path dataDir, Arm arm) {
            return new Settings(dataDir, arm, 0, Duration.ofSeconds(3), 4);
        }
    }

    private final Settings settings;
    private final Validator validator;
    private final Llm llm;
    private final Desk desk;
    private final Map<String, MockAccessPoint> points = new ConcurrentHashMap<>();
    private final List<Thread> loops = new ArrayList<>();
    private final ExecutorService workers = Executors.newVirtualThreadPerTaskExecutor();
    private final Semaphore atOnce;
    private final Set<String> busy = ConcurrentHashMap.newKeySet();
    private final Map<String, String> lastError = new ConcurrentHashMap<>();
    private final com.fasterxml.jackson.databind.node.ArrayNode companies = JSON.createArrayNode();
    private final Map<String, String> labels = new ConcurrentHashMap<>();
    private volatile boolean stopping;

    /** @param llm null runs the desk without a model: only what the company's own data proves is changed */
    public App(Validator validator, Llm llm, Settings settings) {
        this.settings = settings;
        this.validator = validator;
        this.llm = llm;
        this.desk = new Desk(settings.dataDir(), validator, llm, settings.arm());
        this.atOnce = new Semaphore(settings.atOnce());
    }

    public Desk desk() {
        return desk;
    }

    /** Opens the companies this data folder already knows, so a restart carries on where it stopped. */
    public synchronized void restore() throws IOException {
        Path file = settings.dataDir().resolve("companies.json");
        if (!Files.exists(file)) return;
        for (JsonNode c : JSON.readTree(file.toFile())) {
            if (c.hasNonNull("label")) labels.put(c.path("id").asText(), c.path("label").asText());
            addCompany(c.path("id").asText(), Path.of(c.path("source").asText()),
                    new Desk.Network(c.path("rule_pack").asText(), c.path("rule_version").asText()));
        }
    }

    /** What a room is called on the sign-in page when its id alone would not say what it holds. */
    public String label(String id) {
        return labels.get(id);
    }

    /** Opens a company and starts sending for it. */
    public synchronized void addCompany(String id, Path sourceDir, Desk.Network network) throws IOException {
        if (desk.tenants().contains(id)) return;
        desk.register(id, sourceDir, network);
        companies.addObject().put("id", id).put("source", sourceDir.toAbsolutePath().toString())
                .put("rule_pack", network.pack()).put("rule_version", network.version()).put("label", labels.get(id));
        Files.createDirectories(settings.dataDir());
        JSON.writerWithDefaultPrettyPrinter().writeValue(settings.dataDir().resolve("companies.json").toFile(), companies);
        MockAccessPoint point = points.computeIfAbsent(network.pack() + "@" + network.version(), k -> {
            Path db = settings.dataDir().resolve("test-access-point").resolve(network.pack() + "-" + network.version() + ".db");
            try {
                Files.createDirectories(db.getParent());
            } catch (IOException e) {
                throw new IllegalStateException(e);
            }
            return MockAccessPoint.start(new MockAccessPoint.Options(0, db, validator, network.pack(), network.version(),
                    settings.buyerRejectShare(), settings.buyerDelay(), 1));
        });
        Sender sender = new Sender(desk.outbox(id), Sender.Options.defaults("desk-" + id, point.uri()));
        loops.add(Thread.ofVirtual().name("send-" + id).start(() -> {
            try {
                sender.run(1, Duration.ofMillis(400), () -> stopping);
            } catch (InterruptedException ignored) {
            }
        }));
        BuyerFeed feed = new BuyerFeed(desk.outbox(id), point.uri());
        loops.add(Thread.ofVirtual().name("buyer-" + id).start(() -> {
            while (!stopping) {
                try {
                    feed.pollOnce();
                    Thread.sleep(700);
                } catch (InterruptedException e) {
                    return;
                } catch (IOException | RuntimeException e) {
                    if (stopping) return;
                    System.err.println("buyer feed " + id + ": " + e);
                    try {
                        Thread.sleep(2000);
                    } catch (InterruptedException ie) {
                        return;
                    }
                }
            }
        }));
    }

    /**
     * Loads companies and their rejected invoices from folders laid out like the exam:
     * {@code tenants/<id>/…} and {@code cases/<case>/{case.json, invoice.xml}}. A company's network is the
     * rule pack version most of its cases were rejected under. Loading the same folders again adds nothing.
     *
     * @return how many cases were opened or already there
     */
    public int seed(Path tenantsDir, Path casesDir, int perCompany) throws IOException {
        record Seed(String id, String tenant, String pack, String version, String asOf, Path xml) {}
        Map<String, List<Seed>> byTenant = new LinkedHashMap<>();
        try (var dirs = Files.list(casesDir)) {
            for (Path dir : dirs.filter(d -> Files.exists(d.resolve("case.json"))).sorted().toList()) {
                JsonNode c = JSON.readTree(dir.resolve("case.json").toFile());
                byTenant.computeIfAbsent(c.path("tenant").asText(), k -> new ArrayList<>()).add(new Seed(c.path("case_id").asText(),
                        c.path("tenant").asText(), c.path("pack").asText(), c.path("version").asText(), c.path("as_of").asText(null),
                        dir.resolve("invoice.xml")));
            }
        }
        int n = 0;
        for (var e : byTenant.entrySet()) {
            Map<String, Integer> votes = new LinkedHashMap<>();
            e.getValue().forEach(s -> votes.merge(s.pack() + "@" + s.version(), 1, Integer::sum));
            String[] net = votes.entrySet().stream().max(Map.Entry.comparingByValue()).orElseThrow().getKey().split("@");
            addCompany(e.getKey(), tenantsDir.resolve(e.getKey()), new Desk.Network(net[0], net[1]));
            for (Seed s : e.getValue().stream().limit(perCompany).toList()) {
                desk.open(s.tenant(), s.id(), s.pack(), s.version(), Files.readAllBytes(s.xml()), s.asOf());
                n++;
            }
        }
        return n;
    }

    /**
     * Loads batches from folders laid out like {@code exam/batches}: {@code <batch>/batch.json},
     * {@code cases/<case>/{case.json, invoice.xml}} and {@code history/<id>.xml}. Each batch's company is
     * added on the batch's rule pack version, its cases are opened, and its history invoices (already sent,
     * passing) go into that company's own archive. Loading the same folders again adds nothing.
     *
     * @return how many cases were opened or already there
     */
    public int seedBatches(Path tenantsDir, Path batchesDir) throws IOException {
        int n = 0;
        try (var dirs = Files.list(batchesDir)) {
            for (Path dir : dirs.filter(d -> Files.exists(d.resolve("batch.json"))).sorted().toList()) {
                JsonNode b = JSON.readTree(dir.resolve("batch.json").toFile());
                String tenant = b.path("tenant").asText();
                addCompany(tenant, tenantsDir.resolve(tenant), new Desk.Network(b.path("pack").asText(), b.path("version").asText()));
                for (JsonNode id : b.path("case_ids")) {
                    Path caseDir = dir.resolve("cases").resolve(id.asText());
                    JsonNode c = JSON.readTree(caseDir.resolve("case.json").toFile());
                    desk.open(tenant, id.asText(), c.path("pack").asText(), c.path("version").asText(),
                            Files.readAllBytes(caseDir.resolve("invoice.xml")), c.path("as_of").asText(null));
                    n++;
                }
                for (JsonNode h : b.path("history")) {
                    Path xml = Batch.historyFile(dir, h.asText());
                    String name = xml.getFileName().toString();
                    desk.archive(tenant, name.substring(0, name.length() - 4), Files.readAllBytes(xml));
                }
            }
        }
        return n;
    }

    /**
     * Opens a room that holds the example invoices a publisher ships with one version of its rules, as
     * invoices already sent. It has no company behind it and no cases: it is there so the page of rule
     * changes ahead can be tried on documents nobody here wrote. Only examples that pass their own version
     * are kept. The files are read from the downloaded rule pack and stay in the data folder.
     *
     * @return how many examples the room holds
     */
    public int seedExamples(String pack, String version) throws IOException {
        RulePack rules = validator.pack(pack, version);
        String id = ("examples-" + pack + "-" + version).replace('.', '-');
        Path source = settings.dataDir().resolve("examples").resolve(id);
        Files.createDirectories(source);
        ObjectNode connector = JSON.createObjectNode().put("tenant", id);
        connector.putObject("record_types");
        connector.putObject("document_types");
        connector.putArray("authority_order");
        connector.putObject("lookups");
        connector.putArray("field_map");
        JSON.writeValue(source.resolve("connector.json").toFile(), connector);
        labels.put(id, "The publisher's own example invoices");
        addCompany(id, source, new Desk.Network(pack, version));
        for (String dir : new java.util.TreeSet<>(rules.examples().values())) {
            Path folder = validator.root(rules).resolve(dir);
            if (!Files.isDirectory(folder)) continue;
            try (var files = Files.list(folder)) {
                for (Path xml : files.filter(f -> f.toString().endsWith(".xml")).sorted().toList()) {
                    byte[] bytes = Files.readAllBytes(xml);
                    String name = xml.getFileName().toString();
                    if (validator.check(pack, version, bytes).passes()) desk.archive(id, name.substring(0, name.length() - 4), bytes);
                }
            }
        }
        return desk.archived(id);
    }

    /** Hands a case to the agent in the background. Asking twice while it is being worked does nothing. */
    public void submit(String tenant, String caseId) {
        String key = tenant + "/" + caseId;
        if (!busy.add(key)) return;
        workers.submit(() -> {
            try {
                atOnce.acquire();
                try {
                    desk.work(tenant, caseId);
                    lastError.remove(key);
                } finally {
                    atOnce.release();
                }
            } catch (InterruptedException ignored) {
            } catch (RuntimeException e) {
                lastError.put(key, e.getClass().getSimpleName() + ": " + e.getMessage());
                System.err.println("work " + key + ": " + e);
                e.printStackTrace();
            } finally {
                busy.remove(key);
            }
        });
    }

    /** Picks up every case that has no version for its latest answers, for example after a restart. */
    public int resume() {
        int n = 0;
        for (String tenant : desk.tenants()) {
            for (String id : desk.waiting(tenant)) {
                submit(tenant, id);
                n++;
            }
        }
        return n;
    }

    public boolean working(String tenant, String caseId) {
        return busy.contains(tenant + "/" + caseId);
    }

    public String lastError(String tenant, String caseId) {
        return lastError.get(tenant + "/" + caseId);
    }

    /** What the screen shows about the service itself. Nothing here belongs to any one company. */
    public ObjectNode system() {
        ObjectNode n = JSON.createObjectNode();
        n.put("arm", settings.arm().name());
        n.put("uses_model", settings.arm().model());
        n.put("model", llm == null ? null : llm.model());
        n.put("model_reachable", llm != null && llm.available());
        if (llm != null) {
            n.put("spent_usd", llm.ledger().spent());
            n.put("spend_cap_usd", llm.ledger().cap());
        }
        n.put("sending_to", "a test access point inside this process");
        return n;
    }

    @Override
    public void close() {
        stopping = true;
        loops.forEach(Thread::interrupt);
        workers.shutdownNow();
        points.values().forEach(MockAccessPoint::close);
        desk.close();
    }
}
