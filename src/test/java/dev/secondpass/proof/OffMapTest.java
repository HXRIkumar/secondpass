package dev.secondpass.proof;

import dev.secondpass.Fixture;
import dev.secondpass.doc.InvoiceDoc;
import dev.secondpass.tenant.Evidence;
import dev.secondpass.tenant.Tenant;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.function.Predicate;

import static dev.secondpass.Fixture.TRN_PATH;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Reading a neighbouring field of the customer's record is only safe when the rules can tell values apart.
 * The record here has an empty tax number and one neighbour, the customer's name.
 */
class OffMapTest {
    @TempDir Path tmp;

    private OffMap.Found find(Predicate<String> works) throws IOException {
        return find("TL-0042", works);
    }

    private OffMap.Found find(String trn, Predicate<String> works) throws IOException {
        InvoiceDoc invoice = InvoiceDoc.parse(Fixture.brokenTrn().getBytes(StandardCharsets.UTF_8));
        Evidence ev = Evidence.link(new Tenant(Fixture.tenant(tmp.resolve("t"), trn)), invoice);
        Evidence.Mapped m = ev.mapped("Invoice").stream().filter(x -> x.path().equals(TRN_PATH)).findFirst().orElseThrow();
        return OffMap.unique(ev, m, works);
    }

    @Test
    void aRuleThatOnlyAsksForPresenceProvesNothing() throws IOException {
        // "must be present" is satisfied by the customer's name as well as by any tax number
        OffMap.Found found = find("", v -> !v.isBlank());
        assertNull(found.value(), "the customer's name must not become a tax number");
        assertTrue(found.why().contains("accept any value"), found.why());
    }

    @Test
    void aRuleThatLooksAtTheValueStillRefusesAFieldThatDoesNotFit() throws IOException {
        OffMap.Found found = find(v -> v.matches("\\d{15}"));
        assertNull(found.value());
    }

    @Test
    void anEmptyFieldIsAMissingFactNotAWrongMapping() throws IOException {
        // the neighbour fits the rule, but nothing says the mapping should have read it
        OffMap.Found found = find("", v -> v.equals("Noor Electronics"));
        assertNull(found.value());
        assertTrue(found.why().contains("is empty"), found.why());
    }

    @Test
    void theOneNeighbourThatFitsAStrictRuleIsUsed() throws IOException {
        OffMap.Found found = find(v -> v.equals("Noor Electronics"));
        assertEquals("Noor Electronics", found.value());
        assertEquals("legal_name", found.field());
    }
}
