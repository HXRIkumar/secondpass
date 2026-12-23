package dev.secondpass.store;

import dev.secondpass.doc.Edit;
import dev.secondpass.rules.Finding;
import dev.secondpass.rules.Report;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.math.BigDecimal;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class CaseLogTest {
    @TempDir
    Path dir;

    /** A clock the test moves by hand, so "eight months ago" is a real point in the log. */
    static final class HandClock extends Clock {
        Instant now;

        HandClock(Instant start) {
            now = start;
        }

        void advance(Duration d) {
            now = now.plus(d);
        }

        @Override public ZoneId getZone() { return ZoneOffset.UTC; }
        @Override public Clock withZone(ZoneId zone) { return this; }
        @Override public Instant instant() { return now; }
    }

    @Test
    void rebuildsACaseAsItWasAtAnEarlierPoint() {
        HandClock clock = new HandClock(Instant.parse("2026-04-20T09:00:00Z"));
        try (TenantStore store = Stores.open(dir, "acme", clock)) {
            CaseLog log = new CaseLog(store);
            String c = "case-INV-7";
            log.opened(c, "INV-7", "aa11", "BR-AE-10 failed at the network", null);
            clock.advance(Duration.ofMinutes(1));
            Report rejected = new Report("pint-ae", "1.0.4", "Invoice",
                    List.of(new Finding("BR-AE-10", "fatal", "/Invoice/cbc:ID[1]", "text", "test")), 40);
            log.findings(c, rejected);
            log.step(c, "buyer TRN missing", "contract register", "found TRN in contract C-12", new BigDecimal("0.0031"));
            log.step(c, "nothing else", "", "proposed one edit", new BigDecimal("0.0012"));
            var evidence = Canonical.MAPPER.createObjectNode().put("/Invoice/cbc:BuyerReference[1]", "contract C-12 page 2");
            log.proposed(c, 1, List.of(Edit.set("/Invoice/cbc:BuyerReference[1]", "PO-9")), evidence, "bb22");
            Event verdict = log.verdict(c, 1, new Report("pint-ae", "1.0.4", "Invoice", List.of(), 40));
            Instant checkedAt = clock.instant();
            clock.advance(Duration.ofHours(2));
            log.question(c, "q1", "ap-clerk", "Is PO-9 right?");
            log.answer(c, "q1", "dana@acme", "Yes");
            store.append(CaseLog.APPROVED, c, Canonical.MAPPER.createObjectNode().put("approved_by", "dana@acme").put("version_no", 1));
            clock.advance(Duration.ofDays(240)); // eight months later, the case moved on
            log.step(c, "re-check under new rules", "", "nothing", BigDecimal.ZERO);
            log.verdict(c, 1, new Report("pint-ae", "1.0.5", "Invoice", List.of(), 41));

            CaseState then = log.stateAt(c, checkedAt);
            assertEquals(verdict.seq(), then.asOfSeq());
            assertEquals("verified", then.status());
            assertEquals("1.0.4", then.verdicts().get(1).body().get("rule_version").asText());
            assertEquals("contract C-12 page 2",
                    then.proposals().get(1).body().get("evidence").get("/Invoice/cbc:BuyerReference[1]").asText());
            assertNull(then.approval(), "not yet approved at that time");
            assertEquals(new BigDecimal("0.0043"), then.spentUsd());

            CaseState approved = log.stateAt(c, Instant.parse("2026-04-21T00:00:00Z"));
            assertEquals("approved", approved.status());
            assertEquals("dana@acme", approved.approval().body().get("approved_by").asText());
            assertEquals("Yes", approved.answers().get("q1").body().get("text").asText());

            CaseState bySeq = log.stateAt(c, verdict.seq() - 1);
            assertEquals("proposed", bySeq.status());
            assertTrue(bySeq.verdicts().isEmpty());

            CaseState now = log.current(c);
            assertEquals("1.0.5", now.verdicts().get(1).body().get("rule_version").asText());
            assertEquals(store.read(c).size(), now.eventCount());
            assertTrue(store.verify().ok());
        }
    }
}
