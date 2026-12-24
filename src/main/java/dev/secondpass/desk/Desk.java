package dev.secondpass.desk;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import dev.secondpass.agent.Arm;
import dev.secondpass.agent.CaseRunner;
import dev.secondpass.agent.Memory;
import dev.secondpass.doc.InvoiceDoc;
import dev.secondpass.llm.Llm;
import dev.secondpass.proof.Checker;
import dev.secondpass.rules.Report;
import dev.secondpass.rules.RulePack;
import dev.secondpass.rules.Validator;
import dev.secondpass.send.Outbox;
import dev.secondpass.sourcefix.Batch;
import dev.secondpass.sourcefix.BatchAnswer;
import dev.secondpass.sourcefix.SourceFix;
import dev.secondpass.store.Archive;
import dev.secondpass.store.Blobs;
import dev.secondpass.store.Canonical;
import dev.secondpass.store.CaseLog;
import dev.secondpass.store.CaseState;
import dev.secondpass.store.Event;
import dev.secondpass.store.Stores;
import dev.secondpass.store.TenantStore;
import dev.secondpass.store.Verification;
import dev.secondpass.tenant.Connector;
import dev.secondpass.tenant.Evidence;
import dev.secondpass.tenant.Tenant;

import java.io.IOException;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.NoSuchElementException;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Supplier;

/**
 * The life of a rejected invoice, from arrival to the buyer's answer, for many companies at once.
 *
 * <p>Everything that happens to a case is an event in that company's own append-only log: the
 * invoice as it arrived, what the official rules said, every step the agent took and what it cost,
 * each proposed version with the proof behind every change, each question and who answered it,
 * who approved, when it went out and what came back. The screens are read from those events, so
 * what a person sees today can be rebuilt as it was on any earlier day.
 *
 * <p>Three things are fixed here and nowhere else:
 * <ul>
 * <li>the agent never sends anything: only {@link #approve}, called for a named person, queues a version;</li>
 * <li>a version can be approved only when the official rules pass on it and no question is open;</li>
 * <li>a company is one {@link Room}: its own file, its own records, its own memory. No method reads two.</li>
 * </ul>
 *
 * <p>One process runs the desk. Work on one case is serialised by a lock in this process; sending is
 * safe across processes (see {@link Outbox}).
 */
public final class Desk implements AutoCloseable {
    private static final ObjectMapper JSON = Canonical.MAPPER;

    /** The network a company sends through: which rule pack is checked there, and which version is in force. */
    public record Network(String pack, String version) {}

    /** The answer to "may this go out?". */
    public record Decision(boolean ok, String reason, Outbox.Row row) {}

    /** The person approved a version that is no longer the latest one: they have not seen what would go out. */
    public static final class Stale extends RuntimeException {
        Stale() {
            super("This invoice changed after you opened it. Read it again before approving.");
        }
    }

    private record Room(String id, Network network, Tenant source, TenantStore store, CaseLog log, Outbox outbox,
                        Blobs blobs, Archive archive, Memory memory) {}

    private final Path dataDir;
    private final Validator validator;
    private final CaseRunner runner;
    private final Arm arm;
    private final Map<String, Room> rooms = new ConcurrentHashMap<>();
    private final Map<String, ReentrantLock> locks = new ConcurrentHashMap<>();
    private final Map<String, Causes> causes = new ConcurrentHashMap<>();

    /** The engine's last answer for a company, and what it was given: the rejected invoices by hash and the archive's size. */
    private record Causes(String input, BatchAnswer answer) {}

    /** @param llm may be null when the arm uses no model */
    public Desk(Path dataDir, Validator validator, Llm llm, Arm arm) {
        this.dataDir = dataDir;
        this.validator = validator;
        this.arm = arm;
        this.runner = new CaseRunner(validator, llm, arm);
    }

    /** Opens a company's room. {@code sourceDir} holds its connector, records and documents. */
    public void register(String tenantId, Path sourceDir, Network network) throws IOException {
        TenantStore store = Stores.open(dataDir, tenantId);
        Memory memory = arm.memory() ? new Memory(Stores.file(dataDir, tenantId).getParent().resolve("memory")) : null;
        Blobs blobs = new Blobs(store);
        Room room = new Room(tenantId, network, new Tenant(sourceDir), store, new CaseLog(store), new Outbox(store),
                blobs, new Archive(store, blobs), memory);
        Room old = rooms.put(tenantId, room);
        if (old != null) old.store().close();
    }

    public Set<String> tenants() {
        return new TreeSet<>(rooms.keySet());
    }

    public Network network(String tenantId) {
        return room(tenantId).network();
    }

    public Outbox outbox(String tenantId) {
        return room(tenantId).outbox();
    }

    public Arm arm() {
        return arm;
    }

    // ---- what happens to a case ----

    /**
     * A rejected invoice arrives. Its bytes are stored as they are, the official rules are run, and both
     * are written in one transaction together with the fingerprint of the rule files that judged it.
     * Opening the same invoice under the same case id again changes nothing.
     */
    public void open(String tenantId, String caseId, String pack, String version, byte[] xml, String asOf) {
        Room room = room(tenantId);
        locked(tenantId, caseId, () -> {
            String sha = Canonical.sha256(xml);
            Event already = room.log().current(caseId).opened();
            if (already != null) {
                if (sha.equals(already.body().path("source_sha256").asText())) return null;
                throw new IllegalArgumentException("Case " + caseId + " already holds a different invoice.");
            }
            Report report = validator.check(pack, version, xml);
            String fingerprint = validator.fingerprint(pack, version);
            String invoiceId = invoiceId(room, xml, caseId);
            room.store().write(tx -> {
                Blobs.put(tx, xml);
                ObjectNode o = JSON.createObjectNode();
                o.put("invoice_id", invoiceId);
                o.put("source_sha256", sha);
                o.put("rejection_reason", report.passes() ? "" : "Fails " + String.join(", ", report.fatalRuleIds()));
                o.put("rule_pack", pack);
                o.put("rule_version", version);
                o.put("rule_fingerprint", fingerprint);
                if (asOf != null) o.put("as_of", asOf);
                tx.append(CaseLog.OPENED, caseId, o);
                ObjectNode f = CaseLog.report(report);
                f.put("rule_fingerprint", fingerprint);
                tx.append(CaseLog.FINDINGS, caseId, f);
                return null;
            });
            return null;
        });
    }

    /**
     * Makes sure the case has a proposed version that reflects every answer given so far. The agent's
     * steps, the version it built, the official verdict on that version and any questions it could not
     * answer from the company's own data are written together or not at all, so a crash in the middle
     * leaves the case exactly as it was and the work is simply done again.
     *
     * @return false when there was nothing to do
     */
    public boolean work(String tenantId, String caseId) {
        Room room = room(tenantId);
        return locked(tenantId, caseId, () -> {
            CaseState s = state(room, caseId);
            if (!needsWork(s)) return false;
            JsonNode o = s.opened().body();
            String pack = o.path("rule_pack").asText(), version = o.path("rule_version").asText();
            byte[] xml = room.blobs().get(o.path("source_sha256").asText());

            Map<String, String> answers = new LinkedHashMap<>();
            Map<String, String[]> who = new LinkedHashMap<>();
            s.answers().values().stream().sorted(Comparator.comparingLong(Event::seq)).forEach(a -> {
                String path = a.body().path("question_id").asText();
                answers.put(path, a.body().path("text").asText());
                who.put(path, new String[]{a.body().path("by").asText(), a.at()});
            });

            CaseRunner.Outcome out = runner.solve(pack, version, xml, room.source(), answers,
                    new CaseRunner.Session(room.memory(), caseId, who));
            byte[] payload = out.doc() == null ? xml : out.doc().toXml();
            Report report = out.report() != null ? out.report() : validator.check(pack, version, payload);
            InvoiceDoc original = readable(xml);
            int versionNo = latestVersion(s) + 1;
            long expectedHead = s.asOfSeq();

            return room.store().write(tx -> {
                if (lastSeq(tx.connection(), caseId) != expectedHead) return false; // someone else moved the case on
                String payloadSha = Blobs.put(tx, payload);
                for (ObjectNode step : out.trace().steps()) {
                    ObjectNode b = step.deepCopy();
                    b.put("version_no", versionNo);
                    boolean paid = b.has("cost_usd") && !b.path("replayed").asBoolean();
                    b.put("spent_usd", paid ? b.get("cost_usd").decimalValue() : BigDecimal.ZERO);
                    tx.append(CaseLog.STEP, caseId, b);
                }
                ObjectNode p = JSON.createObjectNode();
                p.put("version_no", versionNo);
                p.put("payload_sha256", payloadSha);
                p.put("arm", arm.name());
                ArrayNode changes = p.putArray("changes");
                for (Checker.Verdict v : out.verdicts()) {
                    ObjectNode c = changes.addObject();
                    c.put("op", v.op().op()).put("path", v.op().path()).put("value", v.op().value());
                    c.put("before", original == null ? null : original.get(v.op().path()));
                    c.put("accepted", v.accepted()).put("strength", v.strength()).put("reason", v.reason());
                    if (v.op().proof() != null) c.set("proof", JSON.valueToTree(v.op().proof()));
                }
                p.putObject("cause").put("kind", out.causeKind()).put("ref", out.causeRef());
                tx.append(CaseLog.PROPOSED, caseId, p);

                ObjectNode verdict = CaseLog.report(report);
                verdict.put("version_no", versionNo);
                verdict.put("rule_fingerprint", validator.fingerprint(pack, version));
                tx.append(CaseLog.VERDICT, caseId, verdict);

                for (String[] q : out.questions()) {
                    ObjectNode b = JSON.createObjectNode();
                    b.put("question_id", q[0]);
                    b.put("to", "finance");
                    b.put("text", q[1]);
                    b.put("version_no", versionNo);
                    tx.append(CaseLog.QUESTION, caseId, b);
                }
                return true;
            });
        });
    }

    /** A person answers an open question. The answer is theirs: their name and the time go into the log with it. */
    public void answer(String tenantId, String caseId, String path, String value, String by) {
        Room room = room(tenantId);
        if (by == null || by.isBlank()) throw new IllegalArgumentException("An answer needs the name of the person giving it.");
        if (value == null || value.isBlank()) throw new IllegalArgumentException("An answer needs a value.");
        locked(tenantId, caseId, () -> {
            CaseState s = state(room, caseId);
            if (openQuestions(s).stream().noneMatch(q -> q.body().path("question_id").asText().equals(path))) {
                throw new IllegalArgumentException("No open question about " + path + " in case " + caseId + ".");
            }
            return room.log().answer(caseId, path, by, value.strip());
        });
    }

    /**
     * A named person approves the latest version for sending. Refused, with the reasons, unless the
     * official rules pass on that exact version and no question is open. On approval the version is
     * queued for sending in the same transaction that records who approved it.
     */
    public Decision approve(String tenantId, String caseId, String by) {
        return approve(tenantId, caseId, by, null);
    }

    /**
     * As {@link #approve(String, String, String)}, for a person who read version {@code seenVersion}.
     *
     * @throws Stale when a newer version was written after they read it (null skips the check)
     */
    public Decision approve(String tenantId, String caseId, String by, Integer seenVersion) {
        Room room = room(tenantId);
        return locked(tenantId, caseId, () -> {
            CaseState s = state(room, caseId);
            if (seenVersion != null && seenVersion != latestVersion(s)) throw new Stale();
            List<String> blockers = blockers(s);
            if (by == null || by.isBlank()) blockers.add("An approval needs the name of the person giving it.");
            if (!blockers.isEmpty()) return new Decision(false, String.join(" ", blockers), null);
            int versionNo = latestVersion(s);
            byte[] payload = room.blobs().get(s.proposals().get(versionNo).body().path("payload_sha256").asText());
            ObjectNode note = JSON.createObjectNode();
            note.put("rule_pack", s.opened().body().path("rule_pack").asText());
            note.put("rule_version", s.opened().body().path("rule_version").asText());
            return switch (room.outbox().approve(caseId, s.opened().body().path("invoice_id").asText(), versionNo, payload, by, note)) {
                case Outbox.Queued q -> new Decision(true, "Queued for sending.", q.row());
                case Outbox.AlreadyQueued q -> new Decision(true, "This version was already approved.", q.row());
                case Outbox.Refused r -> new Decision(false, "Refused: " + r.reason() + ".", r.live());
            };
        });
    }

    /**
     * Keeps an invoice the company already sent, and that passes, in its own archive. Proposed changes at
     * the source are replayed against these (see {@link #causes}). Adding the same invoice again changes nothing.
     *
     * @return true when it was not there before
     */
    public boolean archive(String tenantId, String id, byte[] xml) {
        return room(tenantId).archive().add(id, xml);
    }

    /** How many sent invoices the company's archive holds. */
    public int archived(String tenantId) {
        return room(tenantId).archive().size();
    }

    /** Cases that have no proposed version for their latest answers, for example after a restart. */
    public List<String> waiting(String tenantId) {
        Room room = room(tenantId);
        List<String> ids = new ArrayList<>();
        for (String id : room.store().caseIds()) {
            if (needsWork(room.log().current(id))) ids.add(id);
        }
        return ids;
    }

    // ---- reading ----

    /** One line per case, newest first. */
    public ArrayNode list(String tenantId) {
        Room room = room(tenantId);
        List<CaseState> states = new ArrayList<>();
        for (String id : room.store().caseIds()) states.add(room.log().current(id));
        states.sort(Comparator.comparingLong((CaseState s) -> s.opened() == null ? 0 : s.opened().seq()).reversed());
        ArrayNode out = JSON.createArrayNode();
        for (CaseState s : states) {
            if (s.opened() == null) continue;
            ObjectNode n = out.addObject();
            JsonNode o = s.opened().body();
            n.put("case_id", s.caseId());
            n.put("invoice_id", o.path("invoice_id").asText());
            n.put("stage", stage(s));
            n.put("opened_at", s.opened().at());
            n.put("rule_pack", o.path("rule_pack").asText());
            n.put("rule_version", o.path("rule_version").asText());
            n.set("failed_rules", s.latestFindings() == null ? JSON.createArrayNode() : s.latestFindings().body().path("fatal_rule_ids"));
            int v = latestVersion(s);
            n.put("version_no", v);
            n.put("changes", v == 0 ? 0 : (int) accepted(s.proposals().get(v)).count());
            n.put("open_questions", openQuestions(s).size());
            n.put("cause", v == 0 ? "" : s.proposals().get(v).body().path("cause").path("kind").asText());
            n.put("spent_usd", s.spentUsd());
        }
        return out;
    }

    /**
     * Everything about one case as it stood right after event {@code atSeq}, or now when that is null.
     * The whole chain is walked each time, so a page built from an altered record says so.
     */
    public ObjectNode view(String tenantId, String caseId, Long atSeq) {
        Room room = room(tenantId);
        CaseState s = atSeq == null ? room.log().current(caseId) : room.log().stateAt(caseId, atSeq);
        if (s.opened() == null) throw new NoSuchElementException("No case " + caseId + (atSeq == null ? "" : " at event " + atSeq) + ".");
        JsonNode o = s.opened().body();
        ObjectNode n = JSON.createObjectNode();
        n.put("tenant", tenantId);
        n.put("case_id", caseId);
        n.put("invoice_id", o.path("invoice_id").asText());
        n.put("stage", stage(s));
        n.put("as_of_seq", s.asOfSeq());
        n.put("as_of_time", s.asOfTime());
        n.put("historic", atSeq != null);
        Verification check = room.store().verify();
        n.put("log_intact", check.ok());
        if (!check.ok()) n.put("log_broken_reason", "event " + check.firstBrokenSeq() + ": " + check.reason());
        n.put("opened_at", s.opened().at());
        n.put("rule_pack", o.path("rule_pack").asText());
        n.put("rule_version", o.path("rule_version").asText());
        n.put("rule_fingerprint", o.path("rule_fingerprint").asText());
        n.put("as_of", o.path("as_of").asText(null));
        n.put("spent_usd", s.spentUsd());
        if (s.latestFindings() != null) n.set("arrived", verdictJson(s.latestFindings()));
        n.put("original_xml", text(room, o.path("source_sha256").asText()));

        ArrayNode versions = n.putArray("versions");
        for (int v : new TreeMap<>(s.proposals()).keySet()) {
            Event p = s.proposals().get(v);
            ObjectNode vn = versions.addObject();
            vn.put("version_no", v);
            vn.put("at", p.at());
            vn.put("seq", p.seq());
            vn.put("payload_sha256", p.body().path("payload_sha256").asText());
            vn.put("arm", p.body().path("arm").asText());
            vn.set("changes", p.body().path("changes"));
            vn.set("cause", p.body().path("cause"));
            if (s.verdicts().containsKey(v)) vn.set("verdict", verdictJson(s.verdicts().get(v)));
            ArrayNode steps = vn.putArray("steps");
            for (Event e : s.steps()) {
                if (e.body().path("version_no").asInt() != v) continue;
                ObjectNode sn = e.body().deepCopy();
                sn.put("seq", e.seq());
                sn.put("at", e.at());
                steps.add(sn);
            }
        }
        int latest = latestVersion(s);
        if (latest > 0) n.put("current_xml", text(room, s.proposals().get(latest).body().path("payload_sha256").asText()));

        ArrayNode questions = n.putArray("questions");
        s.questions().values().stream().sorted(Comparator.comparingLong(Event::seq)).forEach(q -> {
            ObjectNode qn = questions.addObject();
            String id = q.body().path("question_id").asText();
            qn.put("path", id);
            qn.put("text", q.body().path("text").asText());
            qn.put("asked_at", q.at());
            Event a = s.answers().get(id);
            boolean open = a == null || a.seq() < q.seq();
            qn.put("open", open);
            if (a != null) {
                qn.put("answer", a.body().path("text").asText());
                qn.put("answered_by", a.body().path("by").asText());
                qn.put("answered_at", a.at());
            }
        });

        ArrayNode blockers = n.putArray("blockers");
        blockers(s).forEach(blockers::add);
        n.put("can_approve", blockers.isEmpty() && !afterApproval(s));
        if (s.approval() != null) {
            ObjectNode a = n.putObject("approval");
            a.put("by", s.approval().body().path("approved_by").asText());
            a.put("at", s.approval().at());
            a.put("version_no", s.approval().body().path("version_no").asInt());
            a.put("payload_sha256", s.approval().body().path("payload_sha256").asText());
        }
        if (s.sent() != null) {
            ObjectNode d = n.putObject("delivery");
            d.put("at", s.sent().at());
            d.put("receipt", s.sent().body().path("receipt").asText());
            d.put("attempts", s.sent().body().path("attempts").asInt());
        }
        if (s.buyerOutcome() != null) {
            ObjectNode b = n.putObject("buyer");
            b.put("at", s.buyerOutcome().at());
            b.put("accepted", s.buyerOutcome().kind().equals(CaseLog.RECEIPT));
            b.put("reason", s.buyerOutcome().body().path("reason").asText(null));
        }

        ArrayNode events = n.putArray("events");
        for (Event e : room.store().read(caseId)) {
            ObjectNode en = events.addObject();
            en.put("seq", e.seq());
            en.put("at", e.at());
            en.put("kind", e.kind());
            en.put("hash", e.hash());
            en.put("shown", e.seq() <= s.asOfSeq());
        }
        return n;
    }

    /** Walks the whole hash chain of one company's log. */
    public ObjectNode audit(String tenantId) {
        Room room = room(tenantId);
        Verification v = room.store().verify();
        ObjectNode n = JSON.createObjectNode();
        n.put("tenant", tenantId);
        n.put("ok", v.ok());
        n.put("events_checked", v.checked());
        n.put("first_broken_seq", v.firstBrokenSeq());
        n.put("reason", v.reason());
        n.put("head_seq", room.store().head().seq());
        n.put("head_hash", room.store().head().hash());
        n.put("cases", room.store().caseIds().size());
        return n;
    }

    /**
     * The question an auditor asks months later: is this really what was checked, and would the same
     * rules say the same thing today? Takes the stored bytes of the invoice as it arrived and of the
     * latest version, runs the rule version recorded at the time, and compares with what was logged then.
     */
    public ObjectNode recheck(String tenantId, String caseId) {
        Room room = room(tenantId);
        CaseState s = state(room, caseId);
        JsonNode o = s.opened().body();
        String pack = o.path("rule_pack").asText(), version = o.path("rule_version").asText();
        ObjectNode n = JSON.createObjectNode();
        n.put("case_id", caseId);
        n.put("rule_pack", pack);
        n.put("rule_version", version);
        n.put("rule_fingerprint_then", o.path("rule_fingerprint").asText());
        String now;
        try {
            now = validator.fingerprint(pack, version);
        } catch (RuntimeException e) {
            n.put("rule_files_unchanged", false);
            n.put("problem", "The rule files of " + pack + " " + version + " are not on this machine any more.");
            return n;
        }
        n.put("rule_fingerprint_now", now);
        n.put("rule_files_unchanged", now.equals(o.path("rule_fingerprint").asText()));
        ArrayNode docs = n.putArray("documents");
        recheckOne(room, docs, "as it arrived", o.path("source_sha256").asText(), s.latestFindings(), pack, version);
        int latest = latestVersion(s);
        if (latest > 0 && s.verdicts().containsKey(latest)) {
            recheckOne(room, docs, "version " + latest, s.proposals().get(latest).body().path("payload_sha256").asText(),
                    s.verdicts().get(latest), pack, version);
        }
        boolean same = true;
        for (JsonNode d : docs) same &= d.path("same_verdict").asBoolean();
        n.put("reproduced", same && n.path("rule_files_unchanged").asBoolean());
        return n;
    }

    private void recheckOne(Room room, ArrayNode docs, String what, String sha, Event then, String pack, String version) {
        ObjectNode d = docs.addObject();
        d.put("what", what);
        d.put("sha256", sha);
        byte[] bytes = room.blobs().get(sha); // throws when the stored bytes no longer match their hash
        Report now = validator.check(pack, version, bytes);
        ObjectNode t = d.putObject("then");
        t.put("seq", then.seq());
        t.put("at", then.at());
        t.put("passes", then.body().path("passes").asBoolean());
        t.set("fatal_rule_ids", then.body().path("fatal_rule_ids"));
        ObjectNode w = d.putObject("now");
        w.put("passes", now.passes());
        w.set("fatal_rule_ids", JSON.valueToTree(now.fatalRuleIds()));
        d.put("same_verdict", t.get("fatal_rule_ids").equals(w.get("fatal_rule_ids")) && t.get("passes").equals(w.get("passes")));
    }

    /** The other published versions of the rule pack this company's network uses. */
    public List<String> otherVersions(String tenantId) {
        Network net = room(tenantId).network();
        return validator.packs().stream().filter(p -> p.id().equals(net.pack()) && !p.version().equals(net.version()))
                .map(RulePack::version).toList();
    }

    /**
     * What a rule change would do to this company: every invoice that passes today is run under
     * {@code toVersion}, and the ones that would then be rejected are listed with the rules that reject them.
     * That covers the corrected invoices on the desk and the invoices the company already sent.
     * Nothing is changed and no model is used.
     */
    public ObjectNode forecast(String tenantId, String toVersion) {
        Room room = room(tenantId);
        String pack = room.network().pack();
        RulePack next = validator.pack(pack, toVersion);
        ObjectNode n = JSON.createObjectNode();
        n.put("tenant", tenantId);
        n.put("rule_pack", pack);
        n.put("to_version", toVersion);
        n.put("mandatory_from", next.mandatoryFrom());
        int checked = 0;
        ArrayNode failing = JSON.createArrayNode();
        Map<String, Integer> byRule = new TreeMap<>();
        for (String id : room.store().caseIds()) {
            CaseState s = room.log().current(id);
            if (s.opened() == null || !s.opened().body().path("rule_pack").asText().equals(pack)) continue;
            int v = latestVersion(s);
            Event verdict = v == 0 ? s.latestFindings() : s.verdicts().get(v);
            if (verdict == null || !verdict.body().path("passes").asBoolean()) continue;
            String sha = v == 0 ? s.opened().body().path("source_sha256").asText() : s.proposals().get(v).body().path("payload_sha256").asText();
            checked++;
            Report r = validator.check(pack, toVersion, room.blobs().get(sha));
            if (r.passes()) continue;
            ObjectNode f = failing.addObject();
            f.put("case_id", id);
            f.put("invoice_id", s.opened().body().path("invoice_id").asText());
            f.put("passes_under", s.opened().body().path("rule_version").asText());
            f.put("stage", stage(s));
            rejectedBy(f, r, byRule);
        }
        int sent = 0;
        for (Archive.Item item : room.archive().all()) {
            if (!validator.check(pack, room.network().version(), item.xml()).passes()) continue;
            sent++;
            Report r = validator.check(pack, toVersion, item.xml());
            if (r.passes()) continue;
            ObjectNode f = failing.addObject();
            f.put("invoice_id", item.id());
            f.put("passes_under", room.network().version());
            f.put("stage", "sent_before");
            rejectedBy(f, r, byRule);
        }
        n.put("passing_today", checked + sent);
        n.put("already_sent", sent);
        n.put("would_be_rejected", failing.size());
        ArrayNode rules = n.putArray("by_rule");
        byRule.entrySet().stream().sorted((a, b) -> b.getValue() - a.getValue())
                .forEach(e -> rules.addObject().put("rule", e.getKey()).put("invoices", e.getValue()));
        n.set("invoices", failing);
        return n;
    }

    private static void rejectedBy(ObjectNode f, Report r, Map<String, Integer> byRule) {
        f.set("rules", JSON.valueToTree(r.fatalRuleIds()));
        ArrayNode findings = f.putArray("findings");
        r.findings().stream().filter(x -> x.fatal()).forEach(x -> findings.addObject()
                .put("rule", x.ruleId()).put("location", x.location()).put("text", x.text()));
        r.fatalRuleIds().forEach(rule -> byRule.merge(rule, 1, Integer::sum));
    }

    /**
     * One cause, many invoices: the company's rejected invoices that have not been sent yet are handed to
     * the source-fix engine together with its archive of sent invoices, and what comes back is shown as
     * groups, biggest first, each with the mistake at the source, the change the engine proposes and what
     * replaying that change showed. Nothing is changed and no model is used: the company's own team changes
     * its mapping or its records, this only shows the evidence.
     *
     * <p>A run takes seconds on a batch of forty, so its answer is kept until the rejected invoices or
     * the archive change. The stage of each invoice is read fresh every time.
     */
    public ObjectNode causes(String tenantId) {
        Room room = room(tenantId);
        Network net = room.network();
        Map<String, CaseState> rejected = new TreeMap<>();
        for (String id : room.store().caseIds()) {
            CaseState s = room.log().current(id);
            if (s.opened() == null || s.sent() != null) continue;
            JsonNode o = s.opened().body();
            if (!o.path("rule_pack").asText().equals(net.pack()) || !o.path("rule_version").asText().equals(net.version())) continue;
            if (s.latestFindings() == null || s.latestFindings().body().path("passes").asBoolean()) continue;
            rejected.put(id, s);
        }
        int archived = room.archive().size();
        ObjectNode n = JSON.createObjectNode();
        n.put("tenant", tenantId);
        n.put("rule_pack", net.pack());
        n.put("rule_version", net.version());
        n.put("rejected", rejected.size());
        n.put("archived", archived);
        ArrayNode groups = n.putArray("groups");
        ArrayNode questions = n.putArray("questions");
        if (rejected.size() < 2) {
            n.put("ran", false);
            return n;
        }

        StringBuilder input = new StringBuilder().append(archived);
        rejected.forEach((id, s) -> input.append(' ').append(id).append('=').append(s.opened().body().path("source_sha256").asText()));
        Causes known = causes.get(tenantId);
        boolean cached = known != null && known.input().equals(input.toString());
        if (!cached) {
            List<Batch.Item> cases = new ArrayList<>();
            rejected.forEach((id, s) -> {
                InvoiceDoc doc = readable(room.blobs().get(s.opened().body().path("source_sha256").asText()));
                if (doc != null) cases.add(new Batch.Item(id, doc));
            });
            List<Batch.Item> history = new ArrayList<>();
            for (Archive.Item h : room.archive().all()) {
                InvoiceDoc doc = readable(h.xml());
                if (doc != null) history.add(new Batch.Item(h.id(), doc));
            }
            BatchAnswer answer = new SourceFix(validator).run(new Batch(tenantId, tenantId, net.pack(), net.version(), cases, history), room.source());
            known = new Causes(input.toString(), answer);
            causes.put(tenantId, known);
        }
        BatchAnswer a = known.answer();
        n.put("ran", true);
        n.put("cached", cached);
        n.put("seconds", a.usage().seconds());

        List<BatchAnswer.Group> order = new ArrayList<>(a.groups());
        order.sort(Comparator.comparing((BatchAnswer.Group g) -> g.cause().kind().equals("unknown"))
                .thenComparing(g -> -g.caseIds().size()));
        for (BatchAnswer.Group g : order) {
            BatchAnswer.Cause c = g.cause();
            ObjectNode gn = groups.addObject();
            gn.put("kind", c.kind());
            gn.put("ref", c.ref());
            gn.put("size", g.caseIds().size());
            ArrayNode invoices = gn.putArray("invoices");
            for (String id : g.caseIds()) {
                CaseState s = rejected.get(id);
                ObjectNode in = invoices.addObject().put("case_id", id);
                in.put("invoice_id", s == null ? id : s.opened().body().path("invoice_id").asText());
                in.put("stage", s == null ? "" : stage(s));
            }
            List<BatchAnswer.GroupExplain> why = a.explain().stream().filter(x -> x.cause().equals(c)).toList();
            Map<String, Integer> found = new TreeMap<>();
            why.forEach(x -> { if (x.fingerprint() != null) x.fingerprint().forEach((k, v) -> found.merge(k, v, Integer::sum)); });
            ArrayNode findings = gn.putArray("findings");
            found.entrySet().stream().sorted((x, y) -> y.getValue() - x.getValue()).forEach(f -> {
                int at = f.getKey().indexOf('@');
                findings.addObject().put("rule", f.getKey().substring(0, at)).put("location", f.getKey().substring(at + 1)).put("invoices", f.getValue());
            });
            ArrayNode decisions = gn.putArray("decisions");
            for (BatchAnswer.GroupExplain x : why) {
                ObjectNode d = decisions.addObject();
                d.put("invoices", x.cases());
                d.put("decision", x.decision());
                d.set("notes", JSON.valueToTree(x.notes() == null ? List.of() : x.notes()));
            }

            if (c.kind().equals("mapping")) {
                ObjectNode m = gn.putObject("mapping");
                m.put("path", c.ref());
                room.source().connector().fieldMap().stream().filter(e -> e.path().equals(c.ref())).findFirst()
                        .ifPresent(e -> m.putObject("today").put("from", e.from()).put("via", e.via()));
                Connector.MapEntry patch = a.fieldMapPatch().stream().filter(e -> e.path().equals(c.ref())).findFirst().orElse(null);
                if (patch != null) {
                    m.putObject("proposed").put("from", patch.from()).put("via", patch.via());
                    why.stream().flatMap(x -> x.replayed() == null ? java.util.stream.Stream.empty() : x.replayed().stream())
                            .filter(t -> java.util.Objects.equals(t.from(), patch.from()) && java.util.Objects.equals(t.via(), patch.via()))
                            .findFirst().ifPresent(t -> gn.putObject("replay").put("fixed", t.fixed()).put("now_pass", t.nowPass())
                                    .put("history_replayed", t.historyCovered()).put("history_changed", t.historyChanged())
                                    .put("history_reproduced", t.historyWitnesses()).put("new_findings", t.newFindings())
                                    // Invoices too broken to be read rule by rule, which pass once the entry is changed.
                                    .put("also_pass", why.stream().mapToInt(BatchAnswer.GroupExplain::adopted).sum()));
                }
            } else if (c.kind().equals("source_record")) {
                int cut = c.ref().lastIndexOf(':');
                String record = c.ref().substring(0, cut), field = c.ref().substring(cut + 1);
                ObjectNode r = gn.putObject("record");
                r.put("record", record);
                r.put("field", field);
                r.put("today", recordValue(room.source(), record, field));
                a.recordPatches().stream().filter(p -> p.record().equals(record) && p.field().equals(field)).findFirst()
                        .ifPresent(p -> r.put("proposed", p.value()));
            }
        }
        for (BatchAnswer.Question q : a.questions()) {
            ObjectNode qn = questions.addObject();
            qn.put("kind", q.cause().kind());
            qn.put("ref", q.cause().ref());
            qn.put("question", q.question());
            qn.set("options", JSON.valueToTree(q.options() == null ? List.of() : q.options()));
        }
        return n;
    }

    /** The value a company's record holds today, read from its own files; null when the record or field is not there. */
    private static String recordValue(Tenant source, String record, String field) {
        int cut = record.indexOf(':');
        if (cut < 0) return null;
        String type = record.substring(0, cut), key = record.substring(cut + 1);
        Connector.RecordType t = source.connector().recordTypes().get(type);
        if (t == null) return null;
        for (JsonNode row : source.records(type)) {
            if (key.equals(Evidence.read(row, t.key()))) return Evidence.read(row, field);
        }
        return null;
    }

    // ---- rules of the desk ----

    /** Why the latest version may not go out yet. Empty means it may. */
    static List<String> blockers(CaseState s) {
        List<String> b = new ArrayList<>();
        int v = latestVersion(s);
        if (v == 0) {
            b.add("The case has not been worked yet.");
            return b;
        }
        if (needsWork(s)) b.add("An answer has not been applied yet.");
        List<Event> open = openQuestions(s);
        if (!open.isEmpty()) {
            b.add(open.size() == 1 ? "One question is still open." : open.size() + " questions are still open.");
        }
        Event verdict = s.verdicts().get(v);
        if (verdict == null || !verdict.body().path("passes").asBoolean()) {
            List<String> ids = new ArrayList<>();
            if (verdict != null) verdict.body().path("fatal_rule_ids").forEach(x -> ids.add(x.asText()));
            b.add("The official rules still reject this version" + (ids.isEmpty() ? "." : " (" + String.join(", ", ids) + ")."));
        }
        return b;
    }

    static List<Event> openQuestions(CaseState s) {
        List<Event> open = new ArrayList<>();
        for (Event q : s.questions().values()) {
            Event a = s.answers().get(q.body().path("question_id").asText());
            if (a == null || a.seq() < q.seq()) open.add(q);
        }
        open.sort(Comparator.comparingLong(Event::seq));
        return open;
    }

    static int latestVersion(CaseState s) {
        return s.proposals().keySet().stream().mapToInt(Integer::intValue).max().orElse(0);
    }

    /** True when there is no version yet, or an answer arrived after the latest one. */
    static boolean needsWork(CaseState s) {
        if (s.opened() == null) return false;
        int v = latestVersion(s);
        if (v == 0) return true;
        long proposedAt = s.proposals().get(v).seq();
        return s.answers().values().stream().anyMatch(a -> a.seq() > proposedAt);
    }

    private static boolean afterApproval(CaseState s) {
        int v = latestVersion(s);
        boolean current = s.approval() != null && v > 0 && s.approval().body().path("version_no").asInt() == v;
        boolean buyerSaidNo = s.buyerOutcome() != null && s.buyerOutcome().kind().equals(CaseLog.BUYER_REJECTED);
        return current && !buyerSaidNo;
    }

    /**
     * Where a case stands, in the words of the screen: waiting (for the agent), needs_answer, ready
     * (to approve), stuck (the rules still fail and nothing more can be proved), approved, sent,
     * accepted, rejected_by_buyer, send_failed.
     */
    static String stage(CaseState s) {
        if (needsWork(s)) return "waiting";
        if (afterApproval(s) || (s.approval() != null && s.buyerOutcome() != null)) {
            if (s.buyerOutcome() != null && s.buyerOutcome().seq() > s.approval().seq()) {
                return s.buyerOutcome().kind().equals(CaseLog.RECEIPT) ? "accepted" : "rejected_by_buyer";
            }
            if (s.sent() != null && s.sent().seq() > s.approval().seq()) return "sent";
            if (s.status().equals("send_dead")) return "send_failed";
            return "approved";
        }
        if (!openQuestions(s).isEmpty()) return "needs_answer";
        return blockers(s).isEmpty() ? "ready" : "stuck";
    }

    // ---- small helpers ----

    private static java.util.stream.Stream<JsonNode> accepted(Event proposal) {
        List<JsonNode> list = new ArrayList<>();
        proposal.body().path("changes").forEach(c -> {
            if (c.path("accepted").asBoolean()) list.add(c);
        });
        return list.stream();
    }

    private static ObjectNode verdictJson(Event e) {
        ObjectNode n = JSON.createObjectNode();
        n.put("seq", e.seq());
        n.put("at", e.at());
        n.put("passes", e.body().path("passes").asBoolean());
        n.set("fatal_rule_ids", e.body().path("fatal_rule_ids"));
        ArrayNode findings = n.putArray("findings");
        for (JsonNode f : e.body().path("findings")) {
            findings.addObject().put("rule", f.path("ruleId").asText()).put("flag", f.path("flag").asText())
                    .put("location", f.path("location").asText()).put("text", f.path("text").asText());
        }
        return n;
    }

    private static String text(Room room, String sha) {
        byte[] bytes = room.blobs().get(sha);
        return bytes == null ? null : new String(bytes, StandardCharsets.UTF_8);
    }

    private static InvoiceDoc readable(byte[] xml) {
        try {
            return InvoiceDoc.parse(xml);
        } catch (RuntimeException e) {
            return null;
        }
    }

    /** The invoice's own number, read from where this company's connector says it is. */
    private static String invoiceId(Room room, byte[] xml, String fallback) {
        InvoiceDoc doc = readable(xml);
        if (doc == null) return fallback;
        var key = room.source().connector().invoiceKey();
        String id = key == null ? null : doc.get(key.path());
        return id == null || id.isBlank() ? fallback : id;
    }

    private static long lastSeq(java.sql.Connection c, String caseId) throws java.sql.SQLException {
        try (PreparedStatement p = c.prepareStatement("SELECT COALESCE(MAX(seq), 0) FROM events WHERE case_id = ?")) {
            p.setString(1, caseId);
            try (ResultSet r = p.executeQuery()) {
                r.next();
                return r.getLong(1);
            }
        }
    }

    private CaseState state(Room room, String caseId) {
        CaseState s = room.log().current(caseId);
        if (s.opened() == null) throw new NoSuchElementException("No case " + caseId + ".");
        return s;
    }

    private Room room(String tenantId) {
        Room room = tenantId == null ? null : rooms.get(tenantId);
        if (room == null) throw new NoSuchElementException("No such company.");
        return room;
    }

    private <T> T locked(String tenantId, String caseId, Supplier<T> work) {
        ReentrantLock lock = locks.computeIfAbsent(tenantId + "/" + caseId, k -> new ReentrantLock());
        lock.lock();
        try {
            return work.get();
        } finally {
            lock.unlock();
        }
    }

    @Override
    public void close() {
        rooms.values().forEach(r -> r.store().close());
        rooms.clear();
    }
}
