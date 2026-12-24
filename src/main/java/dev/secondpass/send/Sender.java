package dev.secondpass.send;

import com.fasterxml.jackson.databind.JsonNode;
import dev.secondpass.store.Canonical;
import dev.secondpass.store.CaseLog;
import dev.secondpass.store.Event;
import dev.secondpass.store.Stores;
import dev.secondpass.store.TenantStore;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ThreadLocalRandom;
import java.util.function.BooleanSupplier;

/**
 * Drains one tenant's outbox to the access point. Each row is claimed under a lease, so the rows of a
 * worker that died become claimable again once its lease runs out. Every request carries the row's
 * {@code Idempotency-Key}, so sending the same row twice (after a crash, a lost answer or a lost
 * lease) delivers it once. The receipt and the {@code sent} event are stored in one transaction.
 */
public final class Sender {
    /**
     * @param lease           how long a claimed row stays ours; must be longer than {@code requestTimeout}
     * @param maxAttempts     after this many attempts a row moves to dead
     * @param baseBackoff     first retry waits about this long, doubling each attempt up to {@code maxBackoff}
     * @param idempotencyKeys false only for the experiment that shows what happens without them
     */
    public record Options(String workerId, URI accessPoint, Duration lease, Duration requestTimeout, int maxAttempts,
                          Duration baseBackoff, Duration maxBackoff, boolean idempotencyKeys) {
        public static Options defaults(String workerId, URI accessPoint) {
            return new Options(workerId, accessPoint, Duration.ofSeconds(30), Duration.ofSeconds(10), 8,
                    Duration.ofMillis(500), Duration.ofMinutes(5), true);
        }
    }

    public enum Result { IDLE, SENT, RETRY, DEAD, LEASE_LOST }

    private final Outbox outbox;
    private final Options options;
    private final HttpClient http;

    public Sender(Outbox outbox, Options options) {
        if (options.lease().compareTo(options.requestTimeout()) <= 0) {
            throw new IllegalArgumentException("The lease must outlast a request");
        }
        this.outbox = outbox;
        this.options = options;
        this.http = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1)
                .connectTimeout(Duration.ofSeconds(2)).build();
    }

    /** Claims and sends one row, as {@code workerId}. */
    public Result sendOne() throws InterruptedException {
        return sendOne(options.workerId());
    }

    Result sendOne(String worker) throws InterruptedException {
        Optional<Outbox.Row> claimed = outbox.claim(worker, options.lease());
        if (claimed.isEmpty()) return Result.IDLE;
        Outbox.Row row = claimed.get();
        if (!asApproved(row)) {
            // An earlier attempt of this row (before the bytes changed) may have been delivered.
            return outbox.markDead(row, worker, "the queued content is not what was approved", row.attempts() > 1)
                    ? Result.DEAD : Result.LEASE_LOST;
        }
        HttpRequest.Builder req = HttpRequest.newBuilder(options.accessPoint().resolve("/invoices"))
                .timeout(options.requestTimeout())
                .header("Content-Type", "application/xml")
                .header("X-Tenant", outbox.store().tenantId())
                .header("X-Invoice-Id", row.invoiceId())
                .POST(HttpRequest.BodyPublishers.ofByteArray(row.payload()));
        if (options.idempotencyKeys()) req.header("Idempotency-Key", row.idemKey());
        HttpResponse<String> resp;
        try {
            resp = http.send(req.build(), HttpResponse.BodyHandlers.ofString());
        } catch (IOException e) {
            return retryOrDie(row, worker, "no answer: " + e);
        }
        int status = resp.statusCode();
        if (status == 200 || status == 201) {
            JsonNode answer;
            try {
                answer = Canonical.parse(resp.body());
            } catch (IllegalArgumentException e) {
                return retryOrDie(row, worker, "unreadable answer: " + resp.body());
            }
            String receipt = answer.path("receipt").asText("");
            if (receipt.isEmpty()) return retryOrDie(row, worker, "answer without receipt: " + resp.body());
            return outbox.markSent(row, worker, receipt, answer) ? Result.SENT : Result.LEASE_LOST;
        }
        if (status == 408 || status == 429 || status >= 500) {
            return retryOrDie(row, worker, "status " + status + ": " + resp.body());
        }
        // 409 (key reused for other content), 422 (fails the network's rules) and other 4xx will not
        // get better by trying again.
        return outbox.markDead(row, worker, "status " + status + ": " + resp.body(), false) ? Result.DEAD : Result.LEASE_LOST;
    }

    /**
     * The payload sits in the outbox table, which is not part of the hash chain, so it is checked here,
     * at the last moment: its bytes must hash to the row's own hash, and that hash and key must be the
     * ones written in the chained {@code approved} event the row points at.
     */
    private boolean asApproved(Outbox.Row row) {
        String sha = Canonical.sha256(row.payload());
        if (!sha.equals(row.payloadSha256())) return false;
        List<Event> at = outbox.store().readFrom(row.approvalSeq() - 1, 1);
        if (at.isEmpty()) return false;
        Event approval = at.getFirst();
        return approval.seq() == row.approvalSeq() && approval.kind().equals(CaseLog.APPROVED)
                && approval.caseId().equals(row.caseId())
                && sha.equals(approval.body().path("payload_sha256").asText())
                && row.idemKey().equals(approval.body().path("idem_key").asText());
    }

    private Result retryOrDie(Outbox.Row row, String worker, String error) {
        if (row.attempts() >= options.maxAttempts()) {
            // Every failure that ends up here was ambiguous: the network may have stored the invoice.
            return outbox.markDead(row, worker, "gave up after " + row.attempts() + " attempts; last: " + error, true)
                    ? Result.DEAD : Result.LEASE_LOST;
        }
        return outbox.retryLater(row, worker, error, outbox.store().now().plus(backoff(row.attempts())))
                ? Result.RETRY : Result.LEASE_LOST;
    }

    /** Exponential backoff with jitter: half the step is fixed, half is random, so retries spread out. */
    Duration backoff(int attempts) {
        long step = options.baseBackoff().toMillis() << Math.min(attempts - 1, 20);
        long cap = Math.min(options.maxBackoff().toMillis(), step);
        return Duration.ofMillis(cap / 2 + ThreadLocalRandom.current().nextLong(cap / 2 + 1));
    }

    /**
     * Runs {@code threads} virtual threads, each claiming and sending rows, until {@code stop} says so.
     * A thread with nothing to do waits {@code idlePoll} before asking again.
     */
    public void run(int threads, Duration idlePoll, BooleanSupplier stop) throws InterruptedException {
        List<Thread> ts = new ArrayList<>();
        for (int i = 0; i < threads; i++) {
            String worker = options.workerId() + "/" + i;
            ts.add(Thread.ofVirtual().name(worker).start(() -> {
                while (!stop.getAsBoolean()) {
                    try {
                        if (sendOne(worker) == Result.IDLE) Thread.sleep(idlePoll);
                    } catch (InterruptedException e) {
                        return;
                    } catch (RuntimeException e) {
                        System.err.println(worker + ": " + e);
                        try {
                            Thread.sleep(idlePoll);
                        } catch (InterruptedException ie) {
                            return;
                        }
                    }
                }
            }));
        }
        for (Thread t : ts) t.join();
    }

    /**
     * A worker process: {@code Sender --data DIR --tenant ID --ap URL [--worker NAME] [--threads 4]
     * [--lease-ms 30000] [--timeout-ms 10000] [--max-attempts 8] [--base-backoff-ms 500]
     * [--max-backoff-ms 300000] [--no-keys] [--exit-when-empty]}.
     */
    public static void main(String[] args) throws Exception {
        Map<String, String> a = Args.parse(args);
        String worker = a.getOrDefault("worker", "w-" + ProcessHandle.current().pid());
        Options o = new Options(worker, URI.create(a.get("ap")),
                Duration.ofMillis(Long.parseLong(a.getOrDefault("lease-ms", "30000"))),
                Duration.ofMillis(Long.parseLong(a.getOrDefault("timeout-ms", "10000"))),
                Integer.parseInt(a.getOrDefault("max-attempts", "8")),
                Duration.ofMillis(Long.parseLong(a.getOrDefault("base-backoff-ms", "500"))),
                Duration.ofMillis(Long.parseLong(a.getOrDefault("max-backoff-ms", "300000"))),
                !a.containsKey("no-keys"));
        boolean exitWhenEmpty = a.containsKey("exit-when-empty");
        try (TenantStore store = Stores.open(Path.of(a.get("data")), a.get("tenant"))) {
            Outbox outbox = new Outbox(store);
            Sender sender = new Sender(outbox, o);
            long[] lastCheck = {0};
            boolean[] empty = {false};
            sender.run(Integer.parseInt(a.getOrDefault("threads", "4")), Duration.ofMillis(50), () -> {
                if (!exitWhenEmpty) return false;
                synchronized (empty) {
                    long now = System.currentTimeMillis();
                    if (now - lastCheck[0] > 250) {
                        lastCheck[0] = now;
                        empty[0] = outbox.live() == 0;
                    }
                    return empty[0];
                }
            });
        }
    }
}
