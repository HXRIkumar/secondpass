package dev.secondpass.store;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.ResultSet;
import java.sql.Statement;

import static org.junit.jupiter.api.Assertions.*;

/** Tries to reach one tenant's data through another tenant's handle, and must fail every time. */
class TenantIsolationTest {
    @TempDir
    Path dir;

    @ParameterizedTest
    @ValueSource(strings = {"../acme", "acme/../beta", "..", ".", "a", "ACME", "acme ", " acme", "acme\u0000",
            "acme/x", "acme\\x", "-acme", "acme;drop", "acme%2f..", "tenants/acme", "/etc", "~acme",
            "abcdefghijklmnopqrstuvwxyz0123456789abcdefg"})
    void idsThatCouldPointElsewhereAreRefused(String id) {
        assertThrows(IllegalArgumentException.class, () -> Stores.open(dir, id));
    }

    @Test
    void aTenantFolderThatLinksToAnotherTenantIsRefused() throws Exception {
        try (TenantStore a = Stores.open(dir, "acme")) {
            a.append("case_opened", "c-1", TenantStoreTest.body("secret", "acme only"));
        }
        Files.createSymbolicLink(dir.resolve("tenants/beta"), dir.resolve("tenants/acme"));
        assertThrows(IllegalArgumentException.class, () -> Stores.open(dir, "beta"));
    }

    @Test
    void anotherTenantsFileCopiedIntoPlaceIsRefused() throws Exception {
        Path acmeFile;
        try (TenantStore a = Stores.open(dir, "acme")) {
            a.append("case_opened", "c-1", TenantStoreTest.body("secret", "acme only"));
            acmeFile = a.file();
        }
        Files.createDirectories(dir.resolve("tenants/beta"));
        Files.copy(acmeFile, dir.resolve("tenants/beta/log.db"));
        var e = assertThrows(StoreException.class, () -> Stores.open(dir, "beta"));
        assertTrue(e.getMessage().contains("another tenant"), e.getMessage());
    }

    @Test
    void attachIsRefusedOnEveryConnectionAHandleGivesOut() throws Exception {
        Path acmeFile;
        try (TenantStore a = Stores.open(dir, "acme")) {
            a.append("case_opened", "c-1", TenantStoreTest.body("secret", "acme only"));
            acmeFile = a.file();
        }
        try (TenantStore b = Stores.open(dir, "beta")) {
            String attach = "ATTACH DATABASE '" + acmeFile + "' AS other";
            var w = assertThrows(StoreException.class, () -> b.write(tx -> {
                try (Statement s = tx.connection().createStatement()) {
                    return s.execute(attach);
                }
            }));
            assertTrue(w.getMessage().contains("too many attached databases"), w.getMessage());
            var r = assertThrows(StoreException.class, () -> b.query(c -> {
                try (Statement s = c.createStatement()) {
                    return s.execute(attach);
                }
            }));
            assertTrue(r.getMessage().contains("too many attached databases"), r.getMessage());
            // and nothing of acme is visible in beta's own file
            int rows = b.query(c -> {
                try (Statement s = c.createStatement(); ResultSet rs = s.executeQuery("SELECT count(*) FROM events")) {
                    rs.next();
                    return rs.getInt(1);
                }
            });
            assertEquals(0, rows);
        }
    }

    @Test
    void caseIdsOfAnotherTenantAreNotReadable() {
        try (TenantStore a = Stores.open(dir, "acme"); TenantStore b = Stores.open(dir, "beta")) {
            a.append("case_opened", "c-1", TenantStoreTest.body("secret", "acme only"));
            a.append("case_opened", "c-acme", TenantStoreTest.body("secret", "acme only"));
            b.append("case_opened", "c-1", TenantStoreTest.body("secret", "beta only"));

            assertEquals(1, b.read("c-1").size());
            assertEquals("beta only", b.read("c-1").getFirst().body().get("secret").asText());
            assertTrue(b.read("c-acme").isEmpty());
            assertTrue(b.read("x' OR '1'='1").isEmpty());
            assertEquals(java.util.List.of("c-1"), b.caseIds());
            assertTrue(b.readFrom(0, 1000).stream().noneMatch(e -> e.body().toString().contains("acme")));
            assertNotEquals(a.file(), b.file());
            assertTrue(a.verify().ok());
            assertTrue(b.verify().ok());
        }
    }
}
