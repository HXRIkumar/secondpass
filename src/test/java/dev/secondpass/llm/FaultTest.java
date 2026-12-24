package dev.secondpass.llm;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The faults that are put into the model on purpose. */
class FaultTest {
    private static final ObjectMapper JSON = new ObjectMapper();

    private static JsonNode answer() throws Exception {
        return JSON.readTree("""
                {"changes":[
                  {"op":"set","path":"/Invoice/a","value":"100222333400003","kind":"document","quote":"TRN: 100222333400003","span":"100222333400003"},
                  {"op":"set","path":"/Invoice/b","value":"AE","kind":"rule","quote":null,"span":null},
                  {"op":"remove","path":"/Invoice/c","value":null,"kind":"rule","quote":null,"span":null}],
                 "questions":[]}""");
    }

    @Test
    void noFaultLeavesTheAnswerAlone() throws Exception {
        JsonNode a = answer();
        assertSame(a, Fault.of(null).spoil(a));
        assertSame(a, Fault.of(" ").spoil(a));
    }

    @Test
    void aCarelessModelGetsEveryValueWrongByOneCharacterAndKeepsItsQuote() throws Exception {
        JsonNode a = answer(), spoiled = Fault.of("careless").spoil(a);
        assertEquals("100222343400003", spoiled.at("/changes/0/value").asText());
        assertEquals("TRN: 100222333400003", spoiled.at("/changes/0/quote").asText());
        assertEquals("AF", spoiled.at("/changes/1/value").asText());
        assertTrue(spoiled.at("/changes/2/value").isNull());
        assertEquals("100222333400003", a.at("/changes/0/value").asText(), "the answer that came back is not touched");
    }

    @Test
    void aForgingModelRewritesItsQuoteToAgreeWithTheWrongValue() throws Exception {
        JsonNode spoiled = Fault.of("forging").spoil(answer());
        assertEquals("100222343400003", spoiled.at("/changes/0/value").asText());
        assertEquals("TRN: 100222343400003", spoiled.at("/changes/0/quote").asText());
        assertEquals("100222343400003", spoiled.at("/changes/0/span").asText());
    }

    @Test
    void aShareOfValuesIsSpoiledAndTheSameOnesEveryTime() throws Exception {
        StringBuilder many = new StringBuilder("{\"changes\":[");
        for (int i = 0; i < 400; i++) many.append(i == 0 ? "" : ",").append("{\"value\":\"v").append(i * 7919).append("\"}");
        JsonNode a = JSON.readTree(many.append("]}").toString());
        JsonNode once = Fault.of("careless:30").spoil(a), again = Fault.of("careless:30").spoil(a);
        assertEquals(once, again);
        int changed = 0;
        for (int i = 0; i < 400; i++) if (!once.at("/changes/" + i + "/value").equals(a.at("/changes/" + i + "/value"))) changed++;
        assertTrue(changed > 80 && changed < 160, "about 30 in 100, got " + changed + " of 400");
        assertEquals(a, Fault.of("careless:0").spoil(a));
    }

    @Test
    void anUnknownFaultIsRefused() {
        assertThrows(IllegalArgumentException.class, () -> Fault.of("slow"));
        assertThrows(IllegalArgumentException.class, () -> Fault.of("careless:140"));
    }
}
