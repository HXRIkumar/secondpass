package dev.secondpass.proof;

import org.junit.jupiter.api.Test;

import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** A sentence a person wrote is read for the value it states, and is never itself the value. */
class AnswersTest {
    private static final String REF = "/CreditNote/cac:BillingReference[1]/cac:InvoiceDocumentReference[1]";
    private static final String SENTENCE = "It corrects invoice FX229096 issued on 2026-06-10.";

    @Test
    void aSingleValueIsNotASentence() {
        assertFalse(Answers.statement("FX229096"));
        assertFalse(Answers.statement("Noor Electronics LLC"));
        assertTrue(Answers.statement(SENTENCE));
        assertEquals("Noor Electronics LLC", Answers.read(" Noor Electronics LLC ", REF + "/cbc:ID[1]"));
    }

    @Test
    void eachFieldGetsTheWordThatCanBeItsValue() {
        assertEquals("FX229096", Answers.read(SENTENCE, REF + "/cbc:ID[1]"));
        assertEquals("2026-06-10", Answers.read(SENTENCE, REF + "/cbc:IssueDate[1]"));
    }

    @Test
    void aSentenceThatDoesNotSingleOutAValueGivesNone() {
        assertNull(Answers.read("It is either FX229096 or FX229097, please check.", REF + "/cbc:ID[1]"));
        assertNull(Answers.read("I do not know that.", REF + "/cbc:ID[1]"));
    }

    @Test
    void theSentenceIsNeverTheValue() {
        assertFalse(Answers.says(SENTENCE, REF + "/cbc:ID[1]", SENTENCE));
        assertFalse(Answers.says(SENTENCE, REF + "/cbc:ID[1]", "2026-06-10"));
        assertTrue(Answers.says(SENTENCE, REF + "/cbc:ID[1]", "FX229096"));
    }

    @Test
    void aSentenceCoversTheBlockItWasAskedAbout() {
        Map<String, String> answers = Map.of(REF + "/cbc:ID[1]", SENTENCE);
        assertEquals(SENTENCE, Answers.covering(answers, REF + "/cbc:IssueDate[1]"));
        assertNull(Answers.covering(answers, "/CreditNote/cbc:IssueDate[1]"), "the credit note's own date is another matter");
        assertNull(Answers.covering(Map.of(REF + "/cbc:ID[1]", "FX229096"), REF + "/cbc:IssueDate[1]"), "a plain value answers its own field only");
        assertNull(Answers.covering(Map.of("/CreditNote/cbc:ID[1]", SENTENCE), "/CreditNote/cbc:IssueDate[1]"), "the whole invoice is not a block");
    }
}
