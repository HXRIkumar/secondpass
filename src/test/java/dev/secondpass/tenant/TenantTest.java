package dev.secondpass.tenant;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** What a company's folder may make the loader read. */
class TenantTest {
    @TempDir Path tmp;

    private static void connector(Path dir, String type) throws IOException {
        Files.createDirectories(dir.resolve("records"));
        Files.writeString(dir.resolve("connector.json"), """
                {"tenant":"t-1",
                 "record_types":{"%s":{"key":"code","authority":"system_of_record","links":{}}},
                 "document_types":{},
                 "authority_order":["system_of_record"],
                 "invoice_key":{"path":"/Invoice/cbc:ID","record":"customer","field":"code"},
                 "lookups":{},
                 "field_map":[]}
                """.formatted(type));
    }

    @Test
    void aRecordTypeCannotReachIntoAnotherCompanysFolder() throws IOException {
        Path other = tmp.resolve("other/records");
        Files.createDirectories(other);
        Files.writeString(other.resolve("customer.jsonl"), "{\"code\":\"C-1\"}\n");
        Path mine = tmp.resolve("mine");
        connector(mine, "../../other/records/customer");
        var e = assertThrows(IllegalArgumentException.class, () -> new Tenant(mine));
        assertTrue(e.getMessage().contains("../../other/records/customer"), e.getMessage());
    }

    @Test
    void anOrdinaryRecordTypeStillLoads() throws IOException {
        connector(tmp, "customer_master-2");
        Files.writeString(tmp.resolve("records/customer_master-2.jsonl"), "{\"code\":\"C-1\"}\n");
        assertEquals(1, new Tenant(tmp).records("customer_master-2").size());
    }
}
