package dev.secondpass.tenant;

import org.junit.jupiter.api.Test;

import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/** A transform is the only way a source value may be reshaped, so each one must read what people really write. */
class TransformsTest {

    @Test
    void aDateWrittenWithItsMonthInWordsIsRead() {
        assertEquals("2025-12-11", Transforms.apply("date:dd MMMM yyyy", "11 December 2025", Map.of()));
        assertEquals("2026-03-04", Transforms.apply("date:d MMM yyyy", "4 Mar 2026", Map.of()));
        assertEquals("2026-03-04", Transforms.apply("date:dd/MM/yyyy", "04/03/2026", Map.of()));
    }

    @Test
    void aDateThatDoesNotExistIsRefused() {
        assertThrows(Transforms.Failed.class, () -> Transforms.apply("date:dd MMMM yyyy", "31 February 2026", Map.of()));
        assertThrows(Transforms.Failed.class, () -> Transforms.apply("date:dd MMMM yyyy", "11 Dezember 2025", Map.of()));
    }
}
