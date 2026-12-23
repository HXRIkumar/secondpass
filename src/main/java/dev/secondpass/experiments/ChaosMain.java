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
 * off, until the outbox is empty. The buyer side then rejects some delivered versions; each gets a
 * corrected version, which is sent under the same chaos. Then it counts what the access point
 * actually received, version by version.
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
                secondQueued = 0, unexpectedExits = 0, phase = 1;
        int feedRead = 0, feedRecorded = 0, feedUnmatched = 0, resendTried = 0, resendRefused = 0, correctionsQueued = 0;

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
                boolean timedOut = drain(outbox, r.putArray("timeline"));
                double drainSeconds = (System.nanoTime() - t0) / 1e9;
                readFeed(outbox);
                int firstRoundRejections = outbox.counts().getOrDefault(Outbox.REJECTED, 0);

                // Second round: every version the buyer turned down gets a corrected one, sent under the same chaos.
                phase = 2;
                correctRejected(outbox);
                // The round is short, so it starts with answers being dropped after store: every correction meets it.
                applyFaults(faults = new Faults(0, s.dropShare(), s.slowMs(), s.slowShare(), 0, 0));
                long t1 = System.nanoTime();
                timedOut |= drain(outbox, r.putArray("timeline_corrections"));
                double correctionSeconds = (System.nanoTime() - t1) / 1e9;
                for (Process w : workers) kill9(w);
                readFeed(outbox);
                JsonNode deliveries = get("/deliveries");
                JsonNode stats = get("/stats");
                kill9(apProcess);

                r.put("timed_out", timedOut);
                r.put("drain_seconds", Math.round(drainSeconds * 10) / 10.0);
                r.put("corrections_drain_seconds", Math.round(correctionSeconds * 10) / 10.0);
                ObjectNode chaos = r.putObject("chaos");
                chaos.put("worker_kills", workerKills);
                chaos.put("rows_in_flight_at_worker_kills", inFlightAtWorkerKill);
                chaos.put("ap_kills", apKills);
                chaos.put("rows_in_flight_at_ap_kills", inFlightAtApKill);
                chaos.put("drop_after_store_toggles", dropToggles);
                chaos.put("throttle_or_outage_bursts", bursts);
                chaos.put("workers_that_exited_unexpectedly", unexpectedExits);
                chaos.put("note", "totals over both rounds: the first drain and the corrections after buyer rejections");
                r.set("ap_stats", stats);
                ObjectNode buyer = r.putObject("buyer_feed");
                buyer.put("events_read", feedRead);
                buyer.put("events_recorded_on_cases", feedRecorded);
                buyer.put("events_without_a_matching_row", feedUnmatched);
                buyer.put("receipts_with_more_than_one_outcome", receiptsWithManyOutcomes(store));
                buyer.put("rejections_in_first_round", firstRoundRejections);
                buyer.put("rejected_content_reapprovals_tried", resendTried);
                buyer.put("rejected_content_reapprovals_refused", resendRefused);
                buyer.put("corrected_versions_queued", correctionsQueued);
                check(r, store, outbox, deliveries);
            }
            return r;
        }

        /** Runs the chaos loop until nothing is live in the outbox. True when it gave up at the timeout. */
        boolean drain(Outbox outbox, ArrayNode timeline) throws Exception {
            long t0 = System.nanoTime(), lastSample = -1;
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
                if (live == 0) return false;
                if (elapsed > s.timeout().toMillis()) return true;
                Thread.sleep(100 + rnd.nextInt(200));
                chaos(outbox);
            }
        }

        /** The buyer side answers later; reads its feed, with faults off, until nothing new arrives. */
        void readFeed(Outbox outbox) throws Exception {
            applyFaults(faults = Faults.NONE);
            BuyerFeed feed = new BuyerFeed(outbox, ap);
            int quiet = 0;
            while (quiet < 3) {
                BuyerFeed.Polled p = feed.pollOnce();
                feedRead += p.read();
                feedRecorded += p.recorded();
                feedUnmatched += p.unmatched();
                quiet = p.read() == 0 ? quiet + 1 : 0;
                Thread.sleep(300);
            }
        }

        /** For each rejected version: sending the same content again must be refused; a corrected one must be queued. */
        void correctRejected(Outbox outbox) {
            for (Outbox.Row row : outbox.rows()) {
                if (!row.state().equals(Outbox.REJECTED)) continue;
                int i = Integer.parseInt(row.invoiceId().substring("CHAOS-".length()));
                byte[] same = withId(templates.get(i % templates.size()), row.invoiceId()); // what seed() approved
                resendTried++;
                if (outbox.approve(row.caseId(), row.invoiceId(), row.versionNo() + 1, same, "chaos-resend", null)
                        instanceof Outbox.Refused) resendRefused++;
                byte[] corrected = withId(templates.get((i + 1) % templates.size()), row.invoiceId());
                if (outbox.approve(row.caseId(), row.invoiceId(), row.versionNo() + 1, corrected, "chaos-correction", null)
                        instanceof Outbox.Queued) correctionsQueued++;
            }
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

        /**
         * Another, different correction of an invoice that already has a live one: must be refused. It differs
         * from both the seeded content and the content a buyer rejection is corrected with.
         */
        void secondVersion(Outbox outbox, int i) {
            secondTried++;
            byte[] other = withId(templates.get((i + 2) % templates.size()), invoiceId(i));
            switch (outbox.approve(caseId(i), invoiceId(i), 1 + phase, other, "chaos-second", null)) {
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

        /** Compares the sender's records with what the access point holds, one version (outbox row) at a time. */
        void check(ObjectNode r, TenantStore store, Outbox outbox, JsonNode deliveries) {
            List<Outbox.Row> rows = outbox.rows();
            Map<String, List<JsonNode>> byVersion = new HashMap<>(), byInvoice = new TreeMap<>();
            Map<String, JsonNode> byKey = new HashMap<>();
            for (JsonNode d : deliveries) {
                String inv = d.get("invoice_id").asText();
                byVersion.computeIfAbsent(inv + "\n" + d.get("payload_sha256").asText(), k -> new ArrayList<>()).add(d);
                byInvoice.computeIfAbsent(inv, k -> new ArrayList<>()).add(d);
                if (!d.get("idem_key").isNull()) byKey.put(d.get("idem_key").asText(), d);
            }
            Set<String> known = new HashSet<>();
            for (int i = 0; i < s.n(); i++) known.add(invoiceId(i));

            // Per version: how often the access point received it.
            int maxPerVersion = 0, minPerVersion = Integer.MAX_VALUE, more = 0, extra = 0, receiptMismatch = 0;
            Map<Integer, Integer> histogram = new TreeMap<>();
            Set<String> rowVersions = new HashSet<>();
            Map<String, List<Outbox.Row>> rowsByCase = new TreeMap<>();
            long attempts = 0;
            int maxAttempts = 0;
            for (Outbox.Row row : rows) {
                rowsByCase.computeIfAbsent(row.caseId(), k -> new ArrayList<>()).add(row);
                attempts += row.attempts();
                maxAttempts = Math.max(maxAttempts, row.attempts());
                String version = row.invoiceId() + "\n" + row.payloadSha256();
                rowVersions.add(version);
                int got = byVersion.getOrDefault(version, List.of()).size();
                histogram.merge(got, 1, Integer::sum);
                maxPerVersion = Math.max(maxPerVersion, got);
                minPerVersion = Math.min(minPerVersion, got);
                if (got > 1) {
                    more++;
                    extra += got - 1;
                }
                boolean delivered = row.state().equals(Outbox.SENT) || row.state().equals(Outbox.REJECTED);
                if (delivered) {
                    boolean match = keys
                            ? byKey.containsKey(row.idemKey()) && byKey.get(row.idemKey()).get("receipt").asText().equals(row.receipt())
                            : byVersion.getOrDefault(version, List.of()).stream()
                                    .anyMatch(d -> d.get("receipt").asText().equals(row.receipt()));
                    if (!match) receiptMismatch++;
                }
            }
            int unknown = 0;
            for (String version : byVersion.keySet()) if (!rowVersions.contains(version)) unknown += byVersion.get(version).size();

            // Per invoice: at most one live version, and a second version only after the buyer rejected the first.
            int delivered = 0, twoLiveRows = 0, unearnedVersions = 0, rowsLost = 0;
            Map<String, List<Outbox.Row>> rowsByInvoice = new HashMap<>();
            for (Outbox.Row row : rows) rowsByInvoice.computeIfAbsent(row.invoiceId(), k -> new ArrayList<>()).add(row);
            for (String inv : known) {
                List<Outbox.Row> rs = rowsByInvoice.getOrDefault(inv, List.of());
                if (rs.isEmpty()) rowsLost++;
                List<JsonNode> ds = byInvoice.getOrDefault(inv, List.of());
                if (!ds.isEmpty()) delivered++;
                long live = rs.stream().filter(x -> Set.of(Outbox.PENDING, Outbox.SENDING, Outbox.SENT).contains(x.state())).count();
                long rejected = rs.stream().filter(x -> x.state().equals(Outbox.REJECTED)).count();
                long versions = ds.stream().map(d -> d.get("payload_sha256").asText()).distinct().count();
                if (live > 1) twoLiveRows++;
                if (versions > 1 + rejected) unearnedVersions++;
            }

            // Per case: one approval event per row, one sent event per delivered row, one rejection per rejected row.
            int sentEventsWrong = 0, approvalEventsWrong = 0, rejectionEventsWrong = 0;
            for (var e : rowsByCase.entrySet()) {
                List<Event> events = store.read(e.getKey());
                List<Outbox.Row> rs = e.getValue();
                long deliveredRows = rs.stream().filter(x -> x.state().equals(Outbox.SENT) || x.state().equals(Outbox.REJECTED)).count();
                long rejectedRows = rs.stream().filter(x -> x.state().equals(Outbox.REJECTED)).count();
                if (count(events, CaseLog.APPROVED) != rs.size()) approvalEventsWrong++;
                if (count(events, CaseLog.SENT) != deliveredRows) sentEventsWrong++;
                if (count(events, CaseLog.BUYER_REJECTED) != rejectedRows) rejectionEventsWrong++;
            }
            Map<String, Integer> states = outbox.counts();
            int finished = states.getOrDefault(Outbox.SENT, 0) + states.getOrDefault(Outbox.REJECTED, 0);
            Verification chain = store.verify();

            ObjectNode c = r.putObject("counts");
            c.put("invoices_seeded", s.n());
            c.put("outbox_rows", rows.size());
            c.set("outbox_states", Canonical.MAPPER.valueToTree(states));
            c.put("deliveries_at_ap", deliveries.size());
            c.put("invoices_delivered", delivered);
            c.put("invoices_never_delivered", s.n() - delivered);
            c.put("max_deliveries_per_version", maxPerVersion);
            c.put("versions_delivered_more_than_once", more);
            c.put("double_deliveries", extra);
            ObjectNode h = c.putObject("deliveries_per_version_histogram");
            histogram.forEach((k, v) -> h.put(String.valueOf(k), v));
            c.put("invoices_with_a_second_version_not_after_a_rejection", unearnedVersions);
            c.put("invoices_with_two_live_rows", twoLiveRows);
            c.put("deliveries_of_content_nobody_approved", unknown);
            c.put("rows_lost", rowsLost);
            c.put("cases_with_wrong_sent_event_count", sentEventsWrong);
            c.put("cases_with_wrong_approval_event_count", approvalEventsWrong);
            c.put("cases_with_wrong_rejection_event_count", rejectionEventsWrong);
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
                if (maxPerVersion != 1 || minPerVersion != 1) failures.add("deliveries per version is not exactly 1");
                if (delivered != s.n()) failures.add("not every invoice was delivered");
                if (unearnedVersions + twoLiveRows > 0) failures.add("an invoice exists in two versions without a rejection");
                if (rowsLost > 0) failures.add("rows lost");
                if (finished != rows.size()) failures.add("not every row ended as sent or rejected");
                if (sentEventsWrong + approvalEventsWrong + rejectionEventsWrong > 0) failures.add("event counts per case are wrong");
                if (receiptMismatch > 0) failures.add("receipts do not match the access point");
                if (unknown > 0) failures.add("deliveries of content nobody approved");
                if (secondQueued > 0) failures.add("a second version was queued while one was live");
                if (resendRefused != resendTried) failures.add("rejected content was approved again");
                if (correctionsQueued != resendTried) failures.add("a corrected version after a rejection was not queued");
                if (correctionsQueued == 0) failures.add("no buyer rejection happened, the correction path is untested");
                if (receiptsWithManyOutcomes(store) > 0) failures.add("a receipt has more than one buyer outcome");
                if (!chain.ok()) failures.add("hash chain broken");
                if (workerKills == 0) failures.add("no kills happened, the run proves nothing");
                r.put("passed", failures.isEmpty());
                r.set("failures", Canonical.MAPPER.valueToTree(failures));
            }
            System.out.println((keys ? "keys on" : "keys off") + ": " + c);
        }

        static long count(List<Event> events, String kind) {
            return events.stream().filter(e -> e.kind().equals(kind)).count();
        }

        int receiptsWithManyOutcomes(TenantStore store) {
            Map<String, Integer> outcomes = new HashMap<>();
            for (String caseId : store.caseIds()) {
                for (Event e : store.read(caseId)) {
                    if (e.kind().equals(CaseLog.RECEIPT) || e.kind().equals(CaseLog.BUYER_REJECTED))
                        outcomes.merge(e.body().path("receipt").asText(), 1, Integer::sum);
                }
            }
            return (int) outcomes.values().stream().filter(n -> n > 1).count();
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
