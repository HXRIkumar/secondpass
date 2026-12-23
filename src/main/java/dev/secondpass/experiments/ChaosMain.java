package dev.secondpass.experiments;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import dev.secondpass.doc.InvoiceDoc;
import dev.secondpass.rules.Validator;
import dev.secondpass.send.Args;
import dev.secondpass.send.BuyerFeed;
import dev.secondpass.send.MockAccessPoint.Faults;
import dev.secondpass.send.Outbox;
import dev.secondpass.store.Canonical;
import dev.secondpass.store.CaseLog;
import dev.secondpass.store.Event;
import dev.secondpass.store.Stores;
import dev.secondpass.store.TenantStore;
import dev.secondpass.store.Verification;

import java.io.IOException;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import java.util.TreeMap;
import java.util.stream.Stream;

/**
 * Crash test for the sending path. The access point runs as its own process, several sender
 * processes drain one tenant's outbox, and this program keeps killing them with {@code kill -9}
 * (sometimes the access point too), restarts them, and switches "stored but no answer" on and
 * off, until the outbox is empty. Then it counts what the access point actually received.
 *
 * It runs twice: with idempotency keys (the claim: every invoice delivered exactly once) and
 * without them (to show what the keys prevent). Writes {@code results/chaos-kill9.json}.
 *
 * {@code ChaosMain [--n 300] [--workers 4] [--threads 2] [--seed 42] [--timeout-s 600]
 * [--data var/chaos] [--out results/chaos-kill9.json] [--modes on,off]}
 */
public final class ChaosMain {
    static final String TENANT = "chaos";
    static final String PACK = "pint-ae", VERSION = "1.0.5";
    static final HttpClient HTTP = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(2)).build();

    record Settings(int n, int workers, int threads, long seed, Duration timeout, Path data,
                    long leaseMs, long timeoutMs, long slowMs, double slowShare, double dropShare) {}

    public static void main(String[] args) throws Exception {
        Map<String, String> a = Args.parse(args);
        Settings s = new Settings(
                Integer.parseInt(a.getOrDefault("n", "300")),
                Integer.parseInt(a.getOrDefault("workers", "4")),
                Integer.parseInt(a.getOrDefault("threads", "2")),
                Long.parseLong(a.getOrDefault("seed", "42")),
                Duration.ofSeconds(Long.parseLong(a.getOrDefault("timeout-s", "600"))),
                Path.of(a.getOrDefault("data", "var/chaos")),
                3000, 2000, 300, 0.3, 0.3);
        Path out = Path.of(a.getOrDefault("out", "results/chaos-kill9.json"));
        List<String> modes = List.of(a.getOrDefault("modes", "on,off").split(","));

        Validator validator = new Validator(Validator.defaultHome());
        List<byte[]> templates = templates(validator);
        System.out.println(templates.size() + " passing examples as templates");

        ObjectNode result = Canonical.MAPPER.createObjectNode();
        result.put("experiment", "chaos-kill9");
        result.put("started_at", Instant.now().toString());
        result.put("invoices", s.n());
        result.put("worker_processes", s.workers());
        result.put("threads_per_worker", s.threads());
        result.put("seed", s.seed());
        result.put("templates", templates.size());
        ObjectNode setup = result.putObject("setup");
        setup.put("lease_ms", s.leaseMs());
        setup.put("request_timeout_ms", s.timeoutMs());
        setup.put("ap_slow_ms", s.slowMs());
        setup.put("ap_slow_share", s.slowShare());
        setup.put("drop_after_store_share_when_on", s.dropShare());
        setup.put("rule_pack", PACK + " " + VERSION);
        setup.put("kill_signal", "SIGKILL via kill -9 <pid>");
        boolean ok = true;
        for (String mode : modes) {
            boolean keys = mode.equals("on");
            System.out.println("== idempotency keys " + mode);
            ObjectNode run = new Run(s, keys, templates).execute();
            result.set(keys ? "keys_on" : "keys_off", run);
            if (keys) ok &= run.get("passed").asBoolean();
        }
        result.put("finished_at", Instant.now().toString());
        Files.createDirectories(out.toAbsolutePath().getParent());
        Canonical.MAPPER.writerWithDefaultPrettyPrinter().writeValue(out.toFile(), result);
        System.out.println("wrote " + out);
        System.exit(ok ? 0 : 1);
    }

    /** Passing examples whose invoice number can be replaced without breaking them. */
    static List<byte[]> templates(Validator validator) {
        List<byte[]> out = new ArrayList<>();
        for (byte[] xml : Examples.passing(validator, PACK, VERSION).values()) {
            byte[] changed = withId(xml, "TEMPLATE-CHECK-1");
            if (validator.check(PACK, VERSION, changed).passes()) out.add(xml);
        }
        return out;
    }

    static byte[] withId(byte[] xml, String id) {
        InvoiceDoc doc = InvoiceDoc.parse(xml);
        doc.set("/" + doc.docType() + "/cbc:ID[1]", id);
        return doc.toXml();
    }

    /** One full run in one mode, in its own data folder. */
    static final class Run {
        final Settings s;
        final boolean keys;
        final List<byte[]> templates;
        final Path dir;
        final Random rnd;
        final int port;
        final URI ap;
        final String java = ProcessHandle.current().info().command().orElse("java");
        final String classpath = System.getProperty("java.class.path");
        Process apProcess;
        final Process[] workers;
        final String[] workerNames;
        int generation = 0;
        Faults faults;
        int inFlightAtWorkerKill = 0, inFlightAtApKill = 0;
        int workerKills = 0, apKills = 0, dropToggles = 0, bursts = 0, secondTried = 0, secondRefused = 0,
                secondQueued = 0, unexpectedExits = 0;

        Run(Settings s, boolean keys, List<byte[]> templates) throws IOException {
            this.s = s;
            this.keys = keys;
            this.templates = templates;
            this.dir = s.data().resolve(keys ? "keys-on" : "keys-off").toAbsolutePath();
            this.rnd = new Random(s.seed());
            this.port = freePort();
            this.ap = URI.create("http://127.0.0.1:" + port);
            this.workers = new Process[s.workers()];
            this.workerNames = new String[s.workers()];
            this.faults = new Faults(0, 0, s.slowMs(), s.slowShare(), 0, 0);
            deleteTree(dir);
            Files.createDirectories(dir.resolve("logs"));
        }

        ObjectNode execute() throws Exception {
            ObjectNode r = Canonical.MAPPER.createObjectNode();
            r.put("idempotency_keys", keys);
            try (TenantStore store = Stores.open(dir, TENANT)) {
                Outbox outbox = new Outbox(store);
                seed(outbox);
                startAp();
                for (int i = 0; i < workers.length; i++) startWorker(i);
                long t0 = System.nanoTime();
                ArrayNode timeline = r.putArray("timeline");
                long lastSample = -1;
                boolean timedOut = false;
                while (true) {
                    long elapsed = (System.nanoTime() - t0) / 1_000_000;
                    int live = outbox.live();
                    if (elapsed / 1000 != lastSample) {
                        lastSample = elapsed / 1000;
                        ObjectNode p = timeline.addObject();
                        p.put("t_s", lastSample);
                        p.put("live", live);
                        p.put("sent", outbox.counts().getOrDefault(Outbox.SENT, 0));
                    }
                    if (live == 0) break;
                    if (elapsed > s.timeout().toMillis()) {
                        timedOut = true;
                        break;
                    }
                    Thread.sleep(100 + rnd.nextInt(200));
                    chaos(outbox);
                }
                double drainSeconds = (System.nanoTime() - t0) / 1e9;
                for (Process w : workers) kill9(w);

                // The buyer side answers later; read its feed until nothing new arrives.
                applyFaults(faults = Faults.NONE);
                BuyerFeed feed = new BuyerFeed(outbox, ap);
                int feedRead = 0, feedRecorded = 0, feedUnmatched = 0, quiet = 0;
                while (quiet < 3) {
                    BuyerFeed.Polled p = feed.pollOnce();
                    feedRead += p.read();
                    feedRecorded += p.recorded();
                    feedUnmatched += p.unmatched();
                    quiet = p.read() == 0 ? quiet + 1 : 0;
                    Thread.sleep(300);
                }
                JsonNode deliveries = get("/deliveries");
                JsonNode stats = get("/stats");
                kill9(apProcess);

                r.put("timed_out", timedOut);
                r.put("drain_seconds", Math.round(drainSeconds * 10) / 10.0);
                ObjectNode chaos = r.putObject("chaos");
                chaos.put("worker_kills", workerKills);
                chaos.put("rows_in_flight_at_worker_kills", inFlightAtWorkerKill);
                chaos.put("ap_kills", apKills);
                chaos.put("rows_in_flight_at_ap_kills", inFlightAtApKill);
                chaos.put("drop_after_store_toggles", dropToggles);
                chaos.put("throttle_or_outage_bursts", bursts);
                chaos.put("workers_that_exited_unexpectedly", unexpectedExits);
                r.set("ap_stats", stats);
                check(r, store, outbox, deliveries);
                ObjectNode buyer = r.putObject("buyer_feed");
                buyer.put("events_read", feedRead);
                buyer.put("events_recorded_on_cases", feedRecorded);
                buyer.put("events_without_a_matching_row", feedUnmatched);
                buyer.put("cases_with_more_than_one_outcome", casesWithManyOutcomes(store));
            }
            return r;
        }

        void seed(Outbox outbox) {
            for (int i = 0; i < s.n(); i++) {
                String invoice = invoiceId(i);
                byte[] payload = withId(templates.get(i % templates.size()), invoice);
                if (!(outbox.approve(caseId(i), invoice, 1, payload, "chaos-seed", null) instanceof Outbox.Queued))
                    throw new IllegalStateException("seeding " + invoice + " failed");
                if (i % 10 == 0) secondVersion(outbox, i);
            }
        }

        /** Another, different correction of an invoice that already has a live one: must be refused. */
        void secondVersion(Outbox outbox, int i) {
            secondTried++;
            byte[] other = withId(templates.get((i + 1) % templates.size()), invoiceId(i));
            switch (outbox.approve(caseId(i), invoiceId(i), 2, other, "chaos-second", null)) {
                case Outbox.Refused x -> secondRefused++;
                case Outbox.Queued x -> secondQueued++;
                case Outbox.AlreadyQueued x -> secondQueued++;
            }
        }

        void chaos(Outbox outbox) throws Exception {
            for (int i = 0; i < workers.length; i++) {
                if (!workers[i].isAlive()) {
                    unexpectedExits++;
                    startWorker(i);
                }
            }
            double roll = rnd.nextDouble();
            if (roll < 0.55) {
                int i = rnd.nextInt(workers.length);
                inFlightAtWorkerKill += inFlight(outbox, workerNames[i] + "/");
                kill9(workers[i]);
                workerKills++;
                startWorker(i);
            } else if (roll < 0.62) {
                inFlightAtApKill += inFlight(outbox, "");
                kill9(apProcess);
                apKills++;
                startAp();
            } else if (roll < 0.85) {
                faults = new Faults(0, faults.dropAfterStore() > 0 ? 0 : s.dropShare(), s.slowMs(), s.slowShare(), 0, 0);
                applyFaults(faults);
                dropToggles++;
            } else if (roll < 0.92) {
                boolean throttle = rnd.nextBoolean();
                applyFaults(new Faults(0, faults.dropAfterStore(), s.slowMs(), s.slowShare(), throttle ? 5 : 0, throttle ? 0 : 5));
                bursts++;
            } else {
                secondVersion(outbox, rnd.nextInt(s.n()));
            }
        }

        /** Rows leased right now by workers whose id starts with the prefix. */
        static int inFlight(Outbox outbox, String ownerPrefix) {
            return (int) outbox.rows().stream().filter(r -> r.state().equals(Outbox.SENDING)
                    && r.leaseOwner() != null && r.leaseOwner().startsWith(ownerPrefix)).count();
        }

        void startWorker(int i) throws IOException {
            workerNames[i] = "w" + i + "-g" + (generation++);
            List<String> cmd = new ArrayList<>(List.of(java, "--enable-native-access=ALL-UNNAMED", "-cp", classpath,
                    "dev.secondpass.send.Sender", "--data", dir.toString(), "--tenant", TENANT,
                    "--ap", ap.toString(), "--worker", workerNames[i], "--threads", String.valueOf(s.threads()),
                    "--lease-ms", String.valueOf(s.leaseMs()), "--timeout-ms", String.valueOf(s.timeoutMs()),
                    "--max-attempts", "1000", "--base-backoff-ms", "50", "--max-backoff-ms", "1000"));
            if (!keys) cmd.add("--no-keys");
            workers[i] = new ProcessBuilder(cmd).redirectErrorStream(true)
                    .redirectOutput(ProcessBuilder.Redirect.appendTo(dir.resolve("logs/worker-" + i + ".log").toFile()))
                    .start();
        }

        void startAp() throws Exception {
            apProcess = new ProcessBuilder(java, "--enable-native-access=ALL-UNNAMED", "-cp", classpath,
                    "dev.secondpass.send.MockAccessPoint", "--port", String.valueOf(port),
                    "--db", dir.resolve("ap/ap.db").toString(), "--reject-share", "0.1", "--buyer-delay-ms", "200",
                    "--seed", String.valueOf(s.seed() + apKills))
                    .redirectErrorStream(true)
                    .redirectOutput(ProcessBuilder.Redirect.appendTo(dir.resolve("logs/ap.log").toFile()))
                    .start();
            long deadline = System.currentTimeMillis() + 120_000;
            while (true) {
                if (!apProcess.isAlive()) throw new IllegalStateException("access point exited, see " + dir.resolve("logs/ap.log"));
                try {
                    get("/stats");
                    break;
                } catch (IOException notYet) {
                    if (System.currentTimeMillis() > deadline) throw new IllegalStateException("access point did not start");
                    Thread.sleep(100);
                }
            }
            applyFaults(faults);
        }

        void applyFaults(Faults f) throws InterruptedException {
            try {
                HTTP.send(HttpRequest.newBuilder(ap.resolve("/faults")).timeout(Duration.ofSeconds(5))
                        .POST(HttpRequest.BodyPublishers.ofString(Canonical.MAPPER.writeValueAsString(f))).build(),
                        HttpResponse.BodyHandlers.discarding());
            } catch (IOException e) {
                System.out.println("could not set faults: " + e);
            }
        }

        JsonNode get(String path) throws IOException, InterruptedException {
            HttpResponse<String> resp = HTTP.send(HttpRequest.newBuilder(ap.resolve(path)).timeout(Duration.ofSeconds(30)).build(),
                    HttpResponse.BodyHandlers.ofString());
            if (resp.statusCode() != 200) throw new IOException(path + " answered " + resp.statusCode());
            return Canonical.parse(resp.body());
        }

        /** Compares the sender's records with what the access point holds. */
        void check(ObjectNode r, TenantStore store, Outbox outbox, JsonNode deliveries) {
            List<Outbox.Row> rows = outbox.rows();
            Map<String, List<JsonNode>> byInvoice = new TreeMap<>();
            Map<String, JsonNode> byKey = new HashMap<>();
            Set<String> known = new HashSet<>();
            for (int i = 0; i < s.n(); i++) known.add(invoiceId(i));
            int unknown = 0;
            for (JsonNode d : deliveries) {
                String inv = d.get("invoice_id").asText();
                if (!known.contains(inv)) unknown++;
                byInvoice.computeIfAbsent(inv, k -> new ArrayList<>()).add(d);
                if (!d.get("idem_key").isNull()) byKey.put(d.get("idem_key").asText(), d);
            }
            int maxPerInvoice = 0, delivered = 0, more = 0, extra = 0, twoVersionsDelivered = 0;
            Map<Integer, Integer> histogram = new TreeMap<>();
            for (String inv : known) {
                List<JsonNode> ds = byInvoice.getOrDefault(inv, List.of());
                histogram.merge(ds.size(), 1, Integer::sum);
                maxPerInvoice = Math.max(maxPerInvoice, ds.size());
                if (!ds.isEmpty()) delivered++;
                if (ds.size() > 1) {
                    more++;
                    extra += ds.size() - 1;
                }
                if (ds.stream().map(d -> d.get("payload_sha256").asText()).distinct().count() > 1) twoVersionsDelivered++;
            }
            Map<String, Integer> rowsPerInvoice = new HashMap<>();
            for (Outbox.Row row : rows) if (!row.state().equals(Outbox.DEAD)) rowsPerInvoice.merge(row.invoiceId(), 1, Integer::sum);
            long twoLiveRows = rowsPerInvoice.values().stream().filter(c -> c > 1).count();

            Set<String> seededWithRow = new HashSet<>();
            int receiptMismatch = 0, sentEventsWrong = 0, approvalEventsWrong = 0, maxAttempts = 0;
            long attempts = 0;
            for (Outbox.Row row : rows) {
                seededWithRow.add(row.invoiceId());
                attempts += row.attempts();
                maxAttempts = Math.max(maxAttempts, row.attempts());
                List<Event> events = store.read(row.caseId());
                long sentEvents = events.stream().filter(e -> e.kind().equals(CaseLog.SENT)).count();
                long approvals = events.stream().filter(e -> e.kind().equals(CaseLog.APPROVED)).count();
                if (approvals != 1) approvalEventsWrong++;
                if (row.state().equals(Outbox.SENT)) {
                    if (sentEvents != 1) sentEventsWrong++;
                    boolean match = keys
                            ? byKey.containsKey(row.idemKey()) && byKey.get(row.idemKey()).get("receipt").asText().equals(row.receipt())
                            : byInvoice.getOrDefault(row.invoiceId(), List.of()).stream()
                                    .anyMatch(d -> d.get("receipt").asText().equals(row.receipt()));
                    if (!match) receiptMismatch++;
                } else if (sentEvents != 0) {
                    sentEventsWrong++;
                }
            }
            int rowsLost = 0;
            for (String inv : known) if (!seededWithRow.contains(inv)) rowsLost++;
            Map<String, Integer> states = outbox.counts();
            Verification chain = store.verify();

            ObjectNode c = r.putObject("counts");
            c.put("invoices_seeded", s.n());
            c.put("outbox_rows", rows.size());
            c.set("outbox_states", Canonical.MAPPER.valueToTree(states));
            c.put("deliveries_at_ap", deliveries.size());
            c.put("invoices_delivered", delivered);
            c.put("invoices_never_delivered", s.n() - delivered);
            c.put("max_deliveries_per_invoice", maxPerInvoice);
            c.put("invoices_delivered_more_than_once", more);
            c.put("double_deliveries", extra);
            ObjectNode h = c.putObject("deliveries_per_invoice_histogram");
            histogram.forEach((k, v) -> h.put(String.valueOf(k), v));
            c.put("invoices_in_two_versions_delivered", twoVersionsDelivered);
            c.put("invoices_with_two_live_rows", twoLiveRows);
            c.put("deliveries_for_unknown_invoices", unknown);
            c.put("rows_lost", rowsLost);
            c.put("rows_with_wrong_sent_event_count", sentEventsWrong);
            c.put("rows_with_wrong_approval_event_count", approvalEventsWrong);
            c.put("receipt_mismatches", receiptMismatch);
            c.put("second_versions_tried", secondTried);
            c.put("second_versions_refused", secondRefused);
            c.put("second_versions_queued", secondQueued);
            c.put("send_attempts_total", attempts);
            c.put("send_attempts_max_per_row", maxAttempts);
            c.put("duplicates_suppressed_by_ap", r.get("ap_stats").path("duplicates_suppressed").asLong(0));
            c.put("dropped_after_store", r.get("ap_stats").path("dropped_after_store").asLong(0));
            ObjectNode ch = r.putObject("chain");
            ch.put("ok", chain.ok());
            ch.put("events_checked", chain.checked());
            if (!chain.ok()) ch.put("reason", chain.reason());

            if (keys) {
                List<String> failures = new ArrayList<>();
                if (r.get("timed_out").asBoolean()) failures.add("outbox did not drain before the timeout");
                if (maxPerInvoice != 1 || delivered != s.n()) failures.add("deliveries per invoice is not exactly 1");
                if (twoVersionsDelivered + twoLiveRows > 0) failures.add("an invoice exists in two versions");
                if (rowsLost > 0) failures.add("rows lost");
                if (states.getOrDefault(Outbox.SENT, 0) != s.n()) failures.add("not every row ended as sent");
                if (sentEventsWrong + approvalEventsWrong > 0) failures.add("event counts per case are wrong");
                if (receiptMismatch > 0) failures.add("receipts do not match the access point");
                if (unknown > 0) failures.add("deliveries for invoices nobody approved");
                if (secondQueued > 0) failures.add("a second version was queued");
                if (!chain.ok()) failures.add("hash chain broken");
                if (workerKills == 0) failures.add("no kills happened, the run proves nothing");
                r.put("passed", failures.isEmpty());
                r.set("failures", Canonical.MAPPER.valueToTree(failures));
            }
            System.out.println((keys ? "keys on" : "keys off") + ": " + c);
        }

        int casesWithManyOutcomes(TenantStore store) {
            int n = 0;
            for (int i = 0; i < s.n(); i++) {
                long outcomes = store.read(caseId(i)).stream()
                        .filter(e -> e.kind().equals(CaseLog.RECEIPT) || e.kind().equals(CaseLog.BUYER_REJECTED)).count();
                if (outcomes > 1) n++;
            }
            return n;
        }
    }

    static String invoiceId(int i) {
        return "CHAOS-%04d".formatted(i);
    }

    static String caseId(int i) {
        return "case-%04d".formatted(i);
    }

    static void kill9(Process p) throws IOException, InterruptedException {
        if (p == null || !p.isAlive()) return;
        new ProcessBuilder("kill", "-9", String.valueOf(p.pid())).start().waitFor();
        p.waitFor();
    }

    static int freePort() throws IOException {
        try (ServerSocket s = new ServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
            return s.getLocalPort();
        }
    }

    static void deleteTree(Path dir) throws IOException {
        if (!Files.exists(dir)) return;
        try (Stream<Path> paths = Files.walk(dir)) {
            for (Path p : paths.sorted(Comparator.reverseOrder()).toList()) Files.delete(p);
        }
    }
}
