package dev.secondpass.store;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * A case rebuilt from its events up to one point. Every part is the event that set it, so each
 * value can be traced to its seq, its time and its hash: which rule version checked it, which
 * evidence backed each change, who approved it.
 *
 * @param asOfSeq     the last event replayed (0 when none)
 * @param status      the stage the case had reached: opened, checked, proposed, verified, asked,
 *                    answered, approved, sent, send_dead, accepted_by_buyer, rejected_by_buyer
 * @param proposals   by version number
 * @param verdicts    by version number
 * @param questions   by question id; answers likewise
 */
public record CaseState(String caseId, long asOfSeq, String asOfTime, String status, int eventCount,
                        Event opened, Event latestFindings, List<Event> steps, BigDecimal spentUsd,
                        Map<Integer, Event> proposals, Map<Integer, Event> verdicts,
                        Map<String, Event> questions, Map<String, Event> answers,
                        Event approval, Event sent, Event buyerOutcome) {

    static final class Builder {
        private final String caseId;
        private long seq;
        private String at;
        private String status = "none";
        private int count;
        private Event opened, findings, approval, sent, buyerOutcome;
        private final List<Event> steps = new ArrayList<>();
        private BigDecimal spent = BigDecimal.ZERO;
        private final Map<Integer, Event> proposals = new LinkedHashMap<>(), verdicts = new LinkedHashMap<>();
        private final Map<String, Event> questions = new LinkedHashMap<>(), answers = new LinkedHashMap<>();

        Builder(String caseId) {
            this.caseId = caseId;
        }

        void apply(Event e) {
            seq = e.seq();
            at = e.at();
            count++;
            var body = e.body();
            switch (e.kind()) {
                case CaseLog.OPENED -> { opened = e; status = "opened"; }
                case CaseLog.FINDINGS -> { findings = e; status = "checked"; }
                case CaseLog.STEP -> {
                    steps.add(e);
                    if (body.hasNonNull("spent_usd")) spent = spent.add(body.get("spent_usd").decimalValue());
                }
                case CaseLog.PROPOSED -> { proposals.put(body.path("version_no").asInt(), e); status = "proposed"; }
                case CaseLog.VERDICT -> { verdicts.put(body.path("version_no").asInt(), e); status = "verified"; }
                case CaseLog.QUESTION -> { questions.put(body.path("question_id").asText(), e); status = "asked"; }
                case CaseLog.ANSWER -> { answers.put(body.path("question_id").asText(), e); status = "answered"; }
                case CaseLog.APPROVED -> { approval = e; status = "approved"; }
                case CaseLog.SENT -> { sent = e; status = "sent"; }
                case CaseLog.SEND_DEAD -> status = "send_dead";
                case CaseLog.RECEIPT -> { buyerOutcome = e; status = "accepted_by_buyer"; }
                case CaseLog.BUYER_REJECTED -> { buyerOutcome = e; status = "rejected_by_buyer"; }
                default -> { }
            }
        }

        CaseState build() {
            return new CaseState(caseId, seq, at, status, count, opened, findings, List.copyOf(steps), spent,
                    Map.copyOf(proposals), Map.copyOf(verdicts), Map.copyOf(questions), Map.copyOf(answers),
                    approval, sent, buyerOutcome);
        }
    }
}
