package dev.secondpass.experiments;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import dev.secondpass.doc.Edit;
import dev.secondpass.doc.InvoiceDoc;
import dev.secondpass.rules.Report;
import dev.secondpass.rules.Validator;
import dev.secondpass.send.Args;
import dev.secondpass.send.MockAccessPoint;
import dev.secondpass.send.Outbox;
import dev.secondpass.send.Sender;
import dev.secondpass.store.Canonical;
import dev.secondpass.store.CaseLog;
import dev.secondpass.store.Stores;
import dev.secondpass.store.TenantStore;

import java.math.BigDecimal;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.ResultSet;
import java.sql.Statement;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Load test. Builds 10,000 rejected invoices for several tenants by breaking the official passing
 * examples, then measures each stage on its own (validation, event appends, outbox drain) and the
 * whole pipeline with a stand-in model that has latency, a per-minute limit and a spend cap.
 * Writes {@code results/load-10k.json}.
 *
 * {@code LoadMain [--n 10000] [--tenants 5] [--data var/load] [--out results/load-10k.json]}
 */
public final class LoadMain {
    static final String PACK = ChaosMain.PACK, VERSION = ChaosMain.VERSION;

    /** One way to break an invoice: set the element to {@code value}, or remove it when value is null. */
    record Break(String name, String step, String value) {}

    static final List<Break> BREAKS = List.of(
            new Break("impossible-issue-date", "cbc:IssueDate[1]", "2025-02-30"),
            new Break("unknown-currency", "cbc:DocumentCurrencyCode[1]", "XXQ"),
            new Break("missing-issue-date", "cbc:IssueDate[1]", null),
            new Break("unknown-type-code", "cbc:InvoiceTypeCode[1]", "999"),
            new Break("wrong-customization-id", "cbc:CustomizationID[1]", "urn:example:not-a-profile"),
            new Break("missing-currency", "cbc:DocumentCurrencyCode[1]", null));

    /** A rejected invoice and what it takes to repair it. */
    record Broken(String tenant, String caseId, String invoiceId, int template, String breakName, Edit repair,
                  byte[] xml) {}

    public static void main(String[] args) throws Exception {
        Map<String, String> a = Args.parse(args);
        int n = Integer.parseInt(a.getOrDefault("n", "10000"));
        int tenants = Integer.parseInt(a.getOrDefault("tenants", "5"));
        Path data = Path.of(a.getOrDefault("data", "var/load")).toAbsolutePath();
        Path out = Path.of(a.getOrDefault("out", "results/load-10k.json"));
        int cpus = Runtime.getRuntime().availableProcessors();
        ChaosMain.deleteTree(data);
        Files.createDirectories(data);

        ObjectNode result = Canonical.MAPPER.createObjectNode();
        result.put("experiment", "load-10k");
        result.put("started_at", Instant.now().toString());
        ObjectNode machine = result.putObject("machine");
        machine.put("cpus", cpus);
        machine.put("os", System.getProperty("os.name") + " " + System.getProperty("os.version") + " " + System.getProperty("os.arch"));
        machine.put("java", System.getProperty("java.version"));
        machine.put("max_heap_mb", Runtime.getRuntime().maxMemory() / (1024 * 1024));

        Validator validator = new Validator(Validator.defaultHome());
        List<byte[]> templates = ChaosMain.templates(validator);
        long t = System.nanoTime();
        List<Broken> invoices = build(templates, n, tenants);
        ObjectNode built = result.putObject("invoices");
        built.put("count", invoices.size());
        built.put("tenants", tenants);
        built.put("templates", templates.size());
        built.put("build_seconds", seconds(System.nanoTime() - t));
        ObjectNode perBreak = built.putObject("per_break");
        invoices.stream().collect(java.util.stream.Collectors.groupingBy(Broken::breakName, TreeMap::new,
                java.util.stream.Collectors.counting())).forEach(perBreak::put);
        save(out, result);

        System.out.println("validation ...");
        result.set("validation", validation(validator, invoices, cpus));
        save(out, result);
        System.out.println("appends ...");
        result.set("appends", appends(data.resolve("appends"), validator, invoices));
        save(out, result);
        System.out.println("outbox ...");
        result.set("outbox", outbox(data.resolve("outbox"), validator, templates, invoices));
        save(out, result);

        ModelStub.Settings model = new ModelStub.Settings(Duration.ofMillis(400), Duration.ofMillis(1200), 600,
                new BigDecimal("0.0043"), new BigDecimal("5.00"), 0.02, 7);
        ArrayNode runs = result.putArray("pipeline");
        for (int concurrency : List.of(2, 16)) {
            System.out.println("pipeline, " + concurrency + " model calls at once ...");
            runs.add(pipeline(data.resolve("pipeline-m" + concurrency), validator, templates, invoices,
                    model, concurrency, Math.max(1, cpus - 2), 2, 4, Duration.ofSeconds(concurrency == 2 ? 90 : 360)));
            save(out, result);
        }
        result.put("finished_at", Instant.now().toString());
        save(out, result);
        System.out.println("wrote " + out);
    }

    // ---- invoices ----

    static List<Broken> build(List<byte[]> templates, int n, int tenants) {
        List<InvoiceDoc> docs = templates.stream().map(InvoiceDoc::parse).toList();
        List<Broken> out = new ArrayList<>(n);
        for (int i = 0; i < n; i++) {
            int ti = i % docs.size();
            InvoiceDoc doc = docs.get(ti).copy();
            String invoiceId = "LOAD-%05d".formatted(i);
            doc.set("/" + doc.docType() + "/cbc:ID[1]", invoiceId);
            // Cycle through the breaks; skip one the document has nothing to apply it to.
            for (int k = 0; k < BREAKS.size(); k++) {
                Break b = BREAKS.get((i / docs.size() + k) % BREAKS.size());
                String path = "/" + doc.docType() + "/" + b.step();
                if (!doc.exists(path)) continue;
                String original = doc.get(path);
                if (b.value() == null) doc.remove(path);
                else doc.set(path, b.value());
                out.add(new Broken("load-" + (char) ('a' + i % tenants), "case-%05d".formatted(i), invoiceId, ti,
                        b.name(), b.value() == null ? Edit.add(path, original) : Edit.set(path, original), doc.toXml()));
                break;
            }
        }
        return out;
    }

    static byte[] repaired(List<byte[]> templates, Broken b) {
        return ChaosMain.withId(templates.get(b.template()), b.invoiceId());
    }

    // ---- validation ----

    static ObjectNode validation(Validator v, List<Broken> invoices, int cpus) throws Exception {
        ObjectNode r = Canonical.MAPPER.createObjectNode();
        List<Broken> head = invoices.subList(0, Math.min(1000, invoices.size()));
        r.set("one_thread", validate(v, head, 1, null));
        Map<String, Integer> rules = new TreeMap<>();
        ObjectNode all = validate(v, invoices, cpus, rules);
        r.set(cpus + "_threads", all);
        List<Map.Entry<String, Integer>> top = rules.entrySet().stream()
                .sorted(Map.Entry.<String, Integer>comparingByValue().reversed()).limit(10).toList();
        ObjectNode t = r.putObject("top_fatal_rules");
        top.forEach(e -> t.put(e.getKey(), e.getValue()));
        return r;
    }

    static ObjectNode validate(Validator v, List<Broken> invoices, int threads, Map<String, Integer> rules) throws Exception {
        ConcurrentLinkedQueue<Long> lat = new ConcurrentLinkedQueue<>();
        AtomicInteger rejected = new AtomicInteger(), errors = new AtomicInteger();
        ConcurrentLinkedQueue<String> fatal = new ConcurrentLinkedQueue<>();
        long t0 = System.nanoTime();
        runAll(threads, invoices, b -> {
            long s = System.nanoTime();
            try {
                Report report = v.check(PACK, VERSION, b.xml());
                if (!report.passes()) rejected.incrementAndGet();
                if (rules != null) fatal.addAll(report.fatalRuleIds());
            } catch (RuntimeException e) {
                errors.incrementAndGet();
            }
            lat.add(System.nanoTime() - s);
        });
        long elapsed = System.nanoTime() - t0;
        if (rules != null) for (String id : fatal) rules.merge(id, 1, Integer::sum);
        ObjectNode r = Canonical.MAPPER.createObjectNode();
        r.put("threads", threads);
        r.put("invoices", invoices.size());
        r.put("rejected_by_rules", rejected.get());
        r.put("errors", errors.get());
        r.put("seconds", seconds(elapsed));
        r.put("per_second", rate(invoices.size(), elapsed));
        r.set("latency_ms", percentiles(lat));
        return r;
    }

    // ---- appends ----

    static ObjectNode appends(Path dir, Validator v, List<Broken> invoices) throws Exception {
        Report report = v.check(PACK, VERSION, invoices.getFirst().xml());
        JsonNode body;
        try (TenantStore s = Stores.open(dir.resolve("sample"), "sample")) {
            body = new CaseLog(s).findings("case-0", report).body();
        }
        ObjectNode r = Canonical.MAPPER.createObjectNode();
        r.put("body_bytes", Canonical.json(body).length());
        r.put("synchronous", "FULL");
        r.put("fullfsync", TenantStore.fullFsync() ? "ON" : "OFF");
        r.put("journal_mode", "WAL");

        try (TenantStore s = Stores.open(dir.resolve("single"), "t-single")) {
            r.set("one_writer_one_event_per_commit", appendLoop(s, body, 2000));
        }
        try (TenantStore s = Stores.open(dir.resolve("fullfsync"), "t-fsync")) {
            s.query(c -> {
                try (Statement st = c.createStatement()) {
                    return st.execute("PRAGMA fullfsync=OFF");
                }
            });
            ObjectNode f = appendLoop(s, body, 1000);
            f.put("note", "PRAGMA fullfsync=OFF: on macOS a commit then stops at the drive's cache; not what the store does by default");
            r.set("one_writer_one_event_per_commit_without_fullfsync", f);
        }
        try (TenantStore s = Stores.open(dir.resolve("batched"), "t-batch")) {
            int batches = 100, per = 100;
            ConcurrentLinkedQueue<Long> lat = new ConcurrentLinkedQueue<>();
            long t0 = System.nanoTime();
            for (int b = 0; b < batches; b++) {
                long st = System.nanoTime();
                int base = b * per;
                s.write(tx -> {
                    for (int i = 0; i < per; i++) tx.append(CaseLog.FINDINGS, "case-" + (base + i), body);
                    return null;
                });
                lat.add(System.nanoTime() - st);
            }
            long el = System.nanoTime() - t0;
            ObjectNode o = r.putObject("one_writer_100_events_per_commit");
            o.put("events", batches * per);
            o.put("seconds", seconds(el));
            o.put("events_per_second", rate(batches * per, el));
            o.set("commit_latency_ms", percentiles(lat));
        }
        for (int writers : List.of(4, 8)) {
            r.set(writers + "_writers_one_tenant", writersOn(dir.resolve("shared-" + writers), body, writers, 2000 / writers, false));
        }
        r.set("5_writers_5_tenants", writersOn(dir.resolve("spread"), body, 5, 1000, true));
        return r;
    }

    static ObjectNode appendLoop(TenantStore s, JsonNode body, int count) {
        ConcurrentLinkedQueue<Long> lat = new ConcurrentLinkedQueue<>();
        long t0 = System.nanoTime();
        for (int i = 0; i < count; i++) {
            long st = System.nanoTime();
            s.append(CaseLog.FINDINGS, "case-" + i, body);
            lat.add(System.nanoTime() - st);
        }
        long el = System.nanoTime() - t0;
        ObjectNode o = Canonical.MAPPER.createObjectNode();
        o.put("events", count);
        o.put("seconds", seconds(el));
        o.put("events_per_second", rate(count, el));
        o.set("latency_ms", percentiles(lat));
        o.put("chain_ok", s.verify().ok());
        return o;
    }

    /** Each writer has its own connection, as separate processes would; same tenant or one tenant each. */
    static ObjectNode writersOn(Path dir, JsonNode body, int writers, int each, boolean ownTenant) throws Exception {
        ConcurrentLinkedQueue<Long> lat = new ConcurrentLinkedQueue<>();
        AtomicInteger errors = new AtomicInteger();
        CountDownLatch start = new CountDownLatch(1);
        List<Thread> ts = new ArrayList<>();
        for (int w = 0; w < writers; w++) {
            String tenant = ownTenant ? "t-" + w : "t-shared";
            int id = w;
            ts.add(Thread.ofPlatform().start(() -> {
                try (TenantStore s = Stores.open(dir, tenant)) {
                    start.await();
                    for (int i = 0; i < each; i++) {
                        long st = System.nanoTime();
                        try {
                            s.append(CaseLog.FINDINGS, "case-" + id + "-" + i, body);
                        } catch (RuntimeException e) {
                            errors.incrementAndGet();
                        }
                        lat.add(System.nanoTime() - st);
                    }
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }));
        }
        Thread.sleep(200); // let every writer open its file first
        long t0 = System.nanoTime();
        start.countDown();
        for (Thread th : ts) th.join();
        long el = System.nanoTime() - t0;
        boolean chainOk = true;
        for (int w = 0; w < (ownTenant ? writers : 1); w++) {
            try (TenantStore s = Stores.open(dir, ownTenant ? "t-" + w : "t-shared")) {
                chainOk &= s.verify().ok() && s.head().seq() == (long) each * (ownTenant ? 1 : writers);
            }
        }
        ObjectNode o = Canonical.MAPPER.createObjectNode();
        o.put("writers", writers);
        o.put("tenants", ownTenant ? writers : 1);
        o.put("events", writers * each);
        o.put("errors", errors.get());
        o.put("seconds", seconds(el));
        o.put("events_per_second", rate(writers * each, el));
        o.set("latency_ms", percentiles(lat));
        o.put("chains_ok_and_complete", chainOk);
        return o;
    }

    // ---- outbox ----

    static ObjectNode outbox(Path dir, Validator v, List<byte[]> templates, List<Broken> invoices) throws Exception {
        ObjectNode r = Canonical.MAPPER.createObjectNode();
        Map<String, TenantStore> stores = new LinkedHashMap<>();
        Map<String, Outbox> boxes = new LinkedHashMap<>();
        for (Broken b : invoices) stores.computeIfAbsent(b.tenant(), tn -> Stores.open(dir, tn));
        stores.forEach((tn, s) -> boxes.put(tn, new Outbox(s)));
        List<byte[]> fixed = invoices.stream().map(b -> repaired(templates, b)).toList();

        long t0 = System.nanoTime();
        for (int i = 0; i < invoices.size(); i++) {
            Broken b = invoices.get(i);
            boxes.get(b.tenant()).approve(b.caseId(), b.invoiceId(), 1, fixed.get(i), "load-approver", null);
        }
        long el = System.nanoTime() - t0;
        ObjectNode ap = r.putObject("approve");
        ap.put("approvals", invoices.size());
        ap.put("seconds", seconds(el));
        ap.put("per_second", rate(invoices.size(), el));
        ap.put("note", "one thread; each approval is one transaction holding the approval event and the outbox row");

        try (MockAccessPoint mock = MockAccessPoint.start(new MockAccessPoint.Options(0, dir.resolve("ap/ap.db"), null,
                PACK, VERSION, 0, Duration.ZERO, 1))) {
            r.set("drain_ap_without_rules", drain(boxes, mock, 4));
        }

        // Same again with the access point checking every invoice against the official rules.
        int sample = Math.min(1000, invoices.size());
        Map<String, Outbox> one = new LinkedHashMap<>();
        try (TenantStore s = Stores.open(dir.resolve("with-rules"), "load-rules")) {
            Outbox box = new Outbox(s);
            one.put("load-rules", box);
            for (int i = 0; i < sample; i++) {
                Broken b = invoices.get(i);
                box.approve(b.caseId(), b.invoiceId(), 1, fixed.get(i), "load-approver", null);
            }
            try (MockAccessPoint mock = MockAccessPoint.start(new MockAccessPoint.Options(0, dir.resolve("ap-rules/ap.db"), v,
                    PACK, VERSION, 0, Duration.ZERO, 1))) {
                r.set("drain_ap_with_rules", drain(one, mock, 8));
            }
        }
        stores.values().forEach(TenantStore::close);
        return r;
    }

    static ObjectNode drain(Map<String, Outbox> boxes, MockAccessPoint mock, int threadsPerTenant) throws Exception {
        int total = boxes.values().stream().mapToInt(Outbox::live).sum();
        AtomicBoolean stop = new AtomicBoolean();
        List<Thread> senders = new ArrayList<>();
        long t0 = System.nanoTime();
        for (var e : boxes.entrySet()) {
            Sender s = new Sender(e.getValue(), new Sender.Options("load-" + e.getKey(), mock.uri(), Duration.ofSeconds(30),
                    Duration.ofSeconds(10), 8, Duration.ofMillis(100), Duration.ofSeconds(5), true));
            senders.add(Thread.ofPlatform().start(() -> {
                try {
                    s.run(threadsPerTenant, Duration.ofMillis(20), stop::get);
                } catch (InterruptedException ignored) {
                    // stopping
                }
            }));
        }
        ArrayNode depth = Canonical.MAPPER.createArrayNode();
        while (true) {
            int live = boxes.values().stream().mapToInt(Outbox::live).sum();
            ObjectNode p = depth.addObject();
            p.put("t_s", seconds(System.nanoTime() - t0));
            p.put("outbox_live", live);
            if (live == 0) break;
            Thread.sleep(500);
        }
        long el = System.nanoTime() - t0;
        stop.set(true);
        for (Thread s : senders) s.join();
        int dead = boxes.values().stream().mapToInt(b -> b.counts().getOrDefault(Outbox.DEAD, 0)).sum();
        ObjectNode o = Canonical.MAPPER.createObjectNode();
        o.put("rows", total);
        o.put("tenants", boxes.size());
        o.put("sender_threads_per_tenant", threadsPerTenant);
        o.put("dead", dead);
        o.put("seconds", seconds(el));
        o.put("rows_per_second", rate(total, el));
        o.set("queue_depth", thin(depth, 40));
        return o;
    }

    // ---- the whole pipeline ----

    static ObjectNode pipeline(Path dir, Validator v, List<byte[]> templates, List<Broken> invoices,
                               ModelStub.Settings modelSettings, int modelConcurrency, int intakeThreads,
                               int verifyThreads, int senderThreads, Duration limit) throws Exception {
        Map<String, TenantStore> stores = new LinkedHashMap<>();
        Map<String, CaseLog> logs = new LinkedHashMap<>();
        Map<String, Outbox> boxes = new LinkedHashMap<>();
        for (Broken b : invoices) stores.computeIfAbsent(b.tenant(), tn -> Stores.open(dir, tn));
        stores.forEach((tn, s) -> {
            logs.put(tn, new CaseLog(s));
            boxes.put(tn, new Outbox(s));
        });
        ModelStub model = new ModelStub(modelSettings);
        ThreadPoolExecutor intake = pool(intakeThreads), verify = pool(verifyThreads), thinking = pool(modelConcurrency);
        ConcurrentLinkedQueue<Long> intakeLat = new ConcurrentLinkedQueue<>(), modelLat = new ConcurrentLinkedQueue<>(),
                verifyLat = new ConcurrentLinkedQueue<>();
        AtomicLong intakeBusy = new AtomicLong();
        AtomicInteger notRejected = new AtomicInteger(), parked = new AtomicInteger(), gaveUp = new AtomicInteger(),
                verifyFailed = new AtomicInteger(), approved = new AtomicInteger(), errors = new AtomicInteger(),
                throttleWaits = new AtomicInteger(), modelRetries = new AtomicInteger();
        ConcurrentLinkedQueue<String> errorSamples = new ConcurrentLinkedQueue<>();
        Instant start = Instant.now();
        long t0 = System.nanoTime();

        MockAccessPoint mock = MockAccessPoint.start(new MockAccessPoint.Options(0, dir.resolve("ap/ap.db"), null,
                PACK, VERSION, 0, Duration.ZERO, 1));
        AtomicBoolean stopSenders = new AtomicBoolean();
        List<Thread> senders = new ArrayList<>();
        for (var e : boxes.entrySet()) {
            Sender s = new Sender(e.getValue(), new Sender.Options("pipe-" + e.getKey(), mock.uri(), Duration.ofSeconds(30),
                    Duration.ofSeconds(10), 8, Duration.ofMillis(100), Duration.ofSeconds(5), true));
            senders.add(Thread.ofPlatform().start(() -> {
                try {
                    s.run(senderThreads, Duration.ofMillis(20), stopSenders::get);
                } catch (InterruptedException ignored) {
                    // stopping
                }
            }));
        }

        for (Broken b : invoices) {
            intake.execute(guard(errors, errorSamples, () -> {
                long st = System.nanoTime();
                CaseLog log = logs.get(b.tenant());
                log.opened(b.caseId(), b.invoiceId(), Canonical.sha256(b.xml()), "rejected by the network (load test)", null);
                Report report = v.check(PACK, VERSION, b.xml());
                log.findings(b.caseId(), report);
                long took = System.nanoTime() - st;
                intakeLat.add(took);
                intakeBusy.addAndGet(took);
                if (report.passes()) {
                    notRejected.incrementAndGet();
                    return;
                }
                thinking.execute(guard(errors, errorSamples, () -> {
                    long ms = System.nanoTime();
                    int failures = 0;
                    while (true) {
                        ModelStub.Reply reply = model.call();
                        switch (reply) {
                            case ModelStub.Ok ok -> {
                                modelLat.add(System.nanoTime() - ms);
                                log.step(b.caseId(), "findings " + report.fatalRuleIds(), "propose a repair",
                                        "proposed a repair", ok.cost());
                                verify.execute(guard(errors, errorSamples, () -> {
                                    long vs = System.nanoTime();
                                    byte[] fixed = repaired(templates, b);
                                    Report after = v.check(PACK, VERSION, fixed);
                                    String sha = Canonical.sha256(fixed);
                                    log.proposed(b.caseId(), 1, List.of(b.repair()), null, sha);
                                    log.verdict(b.caseId(), 1, after);
                                    verifyLat.add(System.nanoTime() - vs);
                                    if (!after.passes()) {
                                        verifyFailed.incrementAndGet();
                                        return;
                                    }
                                    boxes.get(b.tenant()).approve(b.caseId(), b.invoiceId(), 1, fixed, "load-auto-approver", null);
                                    approved.incrementAndGet();
                                }));
                                return;
                            }
                            case ModelStub.Throttled th -> {
                                throttleWaits.incrementAndGet();
                                Thread.sleep(Math.min(th.retryAfterMs(), 1000));
                            }
                            case ModelStub.Failed f -> {
                                modelRetries.incrementAndGet();
                                if (++failures == 3) {
                                    gaveUp.incrementAndGet();
                                    log.step(b.caseId(), f.error(), null, "parked: model failed three times", BigDecimal.ZERO);
                                    return;
                                }
                                Thread.sleep(200L * failures);
                            }
                            case ModelStub.CapReached c -> {
                                parked.incrementAndGet();
                                log.step(b.caseId(), "spend cap reached at $" + c.spent(), null,
                                        "parked: waiting for a person to raise the cap", BigDecimal.ZERO);
                                return;
                            }
                        }
                    }
                }));
            }));
        }

        ArrayNode timeline = Canonical.MAPPER.createArrayNode();
        int maxIntakeQ = 0, maxModelQ = 0, maxVerifyQ = 0, maxOutbox = 0;
        long firstSentNs = -1;
        boolean timedOut = false;
        int sent = 0, dead = 0;
        while (true) {
            Thread.sleep(1000);
            sent = 0;
            dead = 0;
            int live = 0;
            for (Outbox o : boxes.values()) {
                Map<String, Integer> c = o.counts();
                sent += c.getOrDefault(Outbox.SENT, 0);
                dead += c.getOrDefault(Outbox.DEAD, 0);
                live += c.getOrDefault(Outbox.PENDING, 0) + c.getOrDefault(Outbox.SENDING, 0);
            }
            if (sent > 0 && firstSentNs < 0) firstSentNs = System.nanoTime() - t0;
            int iq = intake.getQueue().size() + intake.getActiveCount();
            int mq = thinking.getQueue().size() + thinking.getActiveCount();
            int vq = verify.getQueue().size() + verify.getActiveCount();
            maxIntakeQ = Math.max(maxIntakeQ, iq);
            maxModelQ = Math.max(maxModelQ, mq);
            maxVerifyQ = Math.max(maxVerifyQ, vq);
            maxOutbox = Math.max(maxOutbox, live);
            ObjectNode p = timeline.addObject();
            p.put("t_s", Math.round(seconds(System.nanoTime() - t0)));
            p.put("intake_queue", iq);
            p.put("model_queue", mq);
            p.put("verify_queue", vq);
            p.put("outbox_live", live);
            p.put("sent", sent);
            p.put("parked_spend_cap", parked.get());
            p.put("spent_usd", model.spent());
            int settled = notRejected.get() + parked.get() + gaveUp.get() + verifyFailed.get() + sent + dead + errors.get();
            if (settled >= invoices.size()) break;
            if (System.nanoTime() - t0 > limit.toNanos()) {
                timedOut = true;
                break;
            }
        }
        long elapsed = System.nanoTime() - t0;
        intake.shutdownNow();
        thinking.shutdownNow();
        verify.shutdownNow();
        intake.awaitTermination(30, TimeUnit.SECONDS);
        thinking.awaitTermination(30, TimeUnit.SECONDS);
        verify.awaitTermination(30, TimeUnit.SECONDS);
        stopSenders.set(true);
        for (Thread s : senders) s.join();
        mock.close();

        // End-to-end: from the moment the batch arrived to the moment the network gave a receipt.
        ConcurrentLinkedQueue<Long> e2e = new ConcurrentLinkedQueue<>();
        boolean chainsOk = true;
        long events = 0;
        for (TenantStore s : stores.values()) {
            s.query(c -> {
                try (Statement st = c.createStatement();
                     ResultSet rs = st.executeQuery("SELECT at FROM events WHERE kind = 'sent'")) {
                    while (rs.next()) e2e.add(Duration.between(start, Instant.parse(rs.getString(1))).toNanos());
                }
                return null;
            });
            var ver = s.verify();
            chainsOk &= ver.ok();
            events += ver.checked();
            s.close();
        }

        double minutes = elapsed / 60e9;
        ObjectNode r = Canonical.MAPPER.createObjectNode();
        r.put("model_calls_at_once", modelConcurrency);
        r.put("intake_threads", intakeThreads);
        r.put("verify_threads", verifyThreads);
        r.put("sender_threads_per_tenant", senderThreads);
        ObjectNode ms = r.putObject("model_stub");
        ms.put("latency_ms", modelSettings.minLatency().toMillis() + "-" + modelSettings.maxLatency().toMillis() + " uniform");
        ms.put("rpm_limit", modelSettings.rpm());
        ms.put("cost_per_call_usd", modelSettings.costPerCall());
        ms.put("spend_cap_usd", modelSettings.spendCap());
        ms.put("error_share", modelSettings.errorShare());
        r.put("invoices", invoices.size());
        r.put("timed_out", timedOut);
        r.put("seconds", seconds(elapsed));
        ObjectNode o = r.putObject("outcome");
        o.put("sent", sent);
        o.put("send_dead", dead);
        o.put("parked_spend_cap", parked.get());
        o.put("parked_model_failed", gaveUp.get());
        o.put("repair_failed_rules", verifyFailed.get());
        o.put("arrived_not_rejected", notRejected.get());
        o.put("approved", approved.get());
        o.put("unsettled_at_end", invoices.size() - (notRejected.get() + parked.get() + gaveUp.get() + verifyFailed.get() + sent + dead + errors.get()));
        o.put("pipeline_errors", errors.get());
        ArrayNode samples = o.putArray("error_samples");
        errorSamples.stream().limit(5).forEach(samples::add);
        ObjectNode m = r.putObject("model");
        m.put("calls", model.calls());
        m.put("calls_per_minute", Math.round(model.calls() / minutes));
        m.put("throttled_answers", model.throttled());
        m.put("throttle_waits", throttleWaits.get());
        m.put("failed_calls", model.failed());
        m.put("refused_at_cap", model.refused());
        m.put("spent_usd", model.spent());
        ObjectNode lat = r.putObject("latency_ms");
        lat.set("intake_open_validate_log", percentiles(intakeLat));
        lat.set("model_until_answer_incl_waits", percentiles(modelLat));
        lat.set("verify_and_approve", percentiles(verifyLat));
        lat.set("end_to_end_arrival_to_receipt", percentiles(e2e));
        lat.put("first_receipt_after_s", firstSentNs < 0 ? -1 : seconds(firstSentNs));
        ObjectNode q = r.putObject("max_queue_depth");
        q.put("intake", maxIntakeQ);
        q.put("model", maxModelQ);
        q.put("verify", maxVerifyQ);
        q.put("outbox", maxOutbox);
        ObjectNode u = r.putObject("utilisation");
        u.put("intake_threads_busy_share", round3(intakeBusy.get() / (double) (intakeThreads * elapsed)));
        u.put("model_rpm_used_share", round3(model.calls() / minutes / modelSettings.rpm()));
        u.put("spend_cap_used_share", round3(model.spent().doubleValue() / modelSettings.spendCap().doubleValue()));
        r.put("receipts_per_second", rate(sent, elapsed));
        r.put("events_in_logs", events);
        r.put("chains_ok", chainsOk);
        r.set("timeline", thin(timeline, 60));
        return r;
    }

    interface Job {
        void run() throws Exception;
    }

    static Runnable guard(AtomicInteger errors, Collection<String> samples, Job job) {
        return () -> {
            try {
                job.run();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            } catch (Exception e) {
                errors.incrementAndGet();
                if (samples.size() < 20) samples.add(e.toString());
            }
        };
    }

    static ThreadPoolExecutor pool(int threads) {
        return new ThreadPoolExecutor(threads, threads, 0, TimeUnit.MILLISECONDS, new LinkedBlockingQueue<>());
    }

    // ---- helpers ----

    interface Each<T> {
        void accept(T t) throws Exception;
    }

    static <T> void runAll(int threads, List<T> items, Each<T> each) throws Exception {
        ThreadPoolExecutor p = pool(threads);
        for (T item : items) {
            p.execute(() -> {
                try {
                    each.accept(item);
                } catch (Exception e) {
                    throw new IllegalStateException(e);
                }
            });
        }
        p.shutdown();
        p.awaitTermination(1, TimeUnit.HOURS);
    }

    static ObjectNode percentiles(Collection<Long> nanos) {
        long[] v = nanos.stream().mapToLong(Long::longValue).sorted().toArray();
        ObjectNode o = Canonical.MAPPER.createObjectNode();
        o.put("count", v.length);
        if (v.length == 0) return o;
        o.put("p50", ms(v[(int) Math.floor(0.50 * (v.length - 1))]));
        o.put("p95", ms(v[(int) Math.floor(0.95 * (v.length - 1))]));
        o.put("p99", ms(v[(int) Math.floor(0.99 * (v.length - 1))]));
        o.put("max", ms(v[v.length - 1]));
        return o;
    }

    /** Keeps at most {@code max} evenly spaced samples of a long timeline, always with the last one. */
    static ArrayNode thin(ArrayNode all, int max) {
        if (all.size() <= max) return all;
        ArrayNode out = Canonical.MAPPER.createArrayNode();
        double step = (all.size() - 1) / (double) (max - 1);
        for (int i = 0; i < max; i++) out.add(all.get((int) Math.round(i * step)));
        return out;
    }

    static double ms(long nanos) {
        return Math.round(nanos / 1e5) / 10.0;
    }

    static double seconds(long nanos) {
        return Math.round(nanos / 1e8) / 10.0;
    }

    static double rate(long count, long nanos) {
        return Math.round(count / (nanos / 1e9) * 10) / 10.0;
    }

    static double round3(double d) {
        return Math.round(d * 1000) / 1000.0;
    }

    static void save(Path out, ObjectNode result) throws java.io.IOException {
        Files.createDirectories(out.toAbsolutePath().getParent());
        Canonical.MAPPER.writerWithDefaultPrettyPrinter().writeValue(out.toFile(), result);
    }
}
