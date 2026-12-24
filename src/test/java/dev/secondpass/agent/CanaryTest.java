package dev.secondpass.agent;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** When a later run counts as worse than the baseline. */
class CanaryTest {
    private static final ObjectMapper JSON = new ObjectMapper();

    private static ObjectNode reading(int proposed, int refused, int asked, int failed, String... resolved) {
        ObjectNode r = JSON.createObjectNode();
        r.put("cases", 6).put("resolved_count", resolved.length).put("proposed", proposed).put("refused", refused)
                .put("refused_share", proposed == 0 ? 0 : refused / (double) proposed).put("asked", asked).put("failed_calls", failed);
        var ids = r.putArray("resolved");
        for (String id : resolved) ids.add(id);
        return r;
    }

    private static final ObjectNode BASELINE = Canary.baseline(List.of(
            reading(10, 1, 8, 0, "a", "b", "c", "d", "e"),
            reading(10, 2, 8, 0, "a", "b", "c", "d", "f"),
            reading(10, 1, 8, 0, "a", "b", "c", "d", "e", "f")));

    @Test
    void theSteadyCasesAreTheOnesEveryBaselineRunResolved() {
        assertEquals("[\"a\",\"b\",\"c\",\"d\"]", BASELINE.path("steady").toString());
        assertEquals(0.2, BASELINE.path("worst_refused_share").asDouble(), 1e-9);
    }

    @Test
    void aRunLikeTheBaselineRaisesNothing() {
        assertTrue(Canary.alarms(BASELINE, reading(10, 3, 8, 0, "a", "b", "c", "e"), Canary.Limits.DEFAULT).isEmpty());
    }

    @Test
    void losingMoreSteadyCasesThanAllowedIsAnAlarm() {
        List<String> alarms = Canary.alarms(BASELINE, reading(10, 2, 8, 0, "a", "e", "f"), Canary.Limits.DEFAULT);
        assertEquals(1, alarms.size());
        assertTrue(alarms.getFirst().startsWith("3 of 4 cases"), alarms.getFirst());
    }

    @Test
    void aJumpInRefusedProposalsIsAnAlarmEvenWhenCasesStillResolve() {
        List<String> alarms = Canary.alarms(BASELINE, reading(10, 6, 8, 0, "a", "b", "c", "d"), Canary.Limits.DEFAULT);
        assertEquals(1, alarms.size());
        assertTrue(alarms.getFirst().contains("60%"), alarms.getFirst());
    }

    @Test
    void failingCallsAndAModelThatIsNeverAskedAreAlarms() {
        assertEquals(1, Canary.alarms(BASELINE, reading(4, 0, 8, 3, "a", "b", "c", "d"), Canary.Limits.DEFAULT).size());
        List<String> off = Canary.alarms(BASELINE, reading(0, 0, 0, 0, "a", "b"), Canary.Limits.DEFAULT);
        assertTrue(off.stream().anyMatch(a -> a.contains("never asked")), off.toString());
    }
}
