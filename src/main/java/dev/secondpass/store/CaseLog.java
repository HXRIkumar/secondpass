package dev.secondpass.store;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import dev.secondpass.doc.Edit;
import dev.secondpass.rules.Report;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;
import java.util.function.Predicate;

/**
 * The things the product records about a case, written to the tenant's event log. Bodies stay
 * plain JSON. Approval, sending and what the network reports back are written by the sending side
 * ({@code dev.secondpass.send}) because they must commit together with the outbox.
 */
public final class CaseLog {
    public static final String OPENED = "case_opened";
    public static final String FINDINGS = "findings";
    public static final String STEP = "step";
    public static final String PROPOSED = "proposed";
    public static final String VERDICT = "verdict";
    public static final String QUESTION = "question";
    public static final String ANSWER = "answer";
    public static final String APPROVED = "approved";
    public static final String SENT = "sent";
    public static final String SEND_DEAD = "send_dead";
    public static final String RECEIPT = "receipt";
    public static final String BUYER_REJECTED = "buyer_rejected";

    private final TenantStore store;

    public CaseLog(TenantStore store) {
        this.store = store;
    }

    public TenantStore store() {
        return store;
    }

    /** A rejected invoice arrived. {@code extra} may carry anything else worth keeping (sender, channel). */
    public Event opened(String caseId, String invoiceId, String sourceSha256, String rejectionReason, JsonNode extra) {
        ObjectNode b = obj();
        b.put("invoice_id", invoiceId);
        b.put("source_sha256", sourceSha256);
        b.put("rejection_reason", rejectionReason);
        if (extra != null) b.set("extra", extra);
        return store.append(OPENED, caseId, b);
    }

    /** What the official rules said about the document as it arrived. */
    public Event findings(String caseId, Report report) {
        return store.append(FINDINGS, caseId, report(report));
    }

    /** One step of the agent: what it saw, what it asked, what it did, what it cost. */
    public Event step(String caseId, String saw, String asked, String did, BigDecimal spentUsd) {
        ObjectNode b = obj();
        b.put("saw", saw);
        b.put("asked", asked);
        b.put("did", did);
        b.put("spent_usd", spentUsd);
        return store.append(STEP, caseId, b);
    }

    /** A proposed corrected version. {@code evidence} maps each changed address to what backs the new value. */
    public Event proposed(String caseId, int versionNo, List<Edit> edits, JsonNode evidence, String payloadSha256) {
        ObjectNode b = obj();
        b.put("version_no", versionNo);
        b.set("edits", Canonical.MAPPER.valueToTree(edits));
        b.set("evidence", evidence == null ? obj() : evidence);
        b.put("payload_sha256", payloadSha256);
        return store.append(PROPOSED, caseId, b);
    }

    /** The checker's verdict on one proposed version: the official rules, run again on the corrected document. */
    public Event verdict(String caseId, int versionNo, Report report) {
        ObjectNode b = report(report);
        b.put("version_no", versionNo);
        return store.append(VERDICT, caseId, b);
    }

    public Event question(String caseId, String questionId, String to, String text) {
        ObjectNode b = obj();
        b.put("question_id", questionId);
        b.put("to", to);
        b.put("text", text);
        return store.append(QUESTION, caseId, b);
    }

    public Event answer(String caseId, String questionId, String by, String text) {
        ObjectNode b = obj();
        b.put("question_id", questionId);
        b.put("by", by);
        b.put("text", text);
        return store.append(ANSWER, caseId, b);
    }

    // ---- as it was then ----

    /** The case as it stood right after event {@code seq} (inclusive). */
    public CaseState stateAt(String caseId, long seq) {
        return replay(caseId, e -> e.seq() <= seq);
    }

    /** The case as it stood at {@code time} (events recorded at or before it). */
    public CaseState stateAt(String caseId, Instant time) {
        return replay(caseId, e -> !Instant.parse(e.at()).isAfter(time));
    }

    public CaseState current(String caseId) {
        return replay(caseId, e -> true);
    }

    private CaseState replay(String caseId, Predicate<Event> upTo) {
        CaseState.Builder b = new CaseState.Builder(caseId);
        for (Event e : store.read(caseId)) {
            if (!upTo.test(e)) break;
            b.apply(e);
        }
        return b.build();
    }

    /** A rule report as it is written to the log: which rules ran, and what they said. */
    public static ObjectNode report(Report r) {
        ObjectNode b = obj();
        b.put("rule_pack", r.pack());
        b.put("rule_version", r.version());
        b.put("doc_type", r.docType());
        b.put("passes", r.passes());
        b.set("fatal_rule_ids", Canonical.MAPPER.valueToTree(r.fatalRuleIds()));
        b.set("findings", Canonical.MAPPER.valueToTree(r.findings()));
        return b;
    }

    private static ObjectNode obj() {
        return Canonical.MAPPER.createObjectNode();
    }
}
