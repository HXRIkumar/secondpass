package dev.secondpass.rules;

import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * Runs the real rule files, so it needs them on disk: SECONDPASS_HOME must point at a folder whose
 * vendor/ was filled by scripts/fetch-rules.sh. Without them every test is skipped.
 */
class SecondJurisdictionTest {

    private static final String BIS_OLD_EXAMPLE = "peppol-bis3/3.0.22/examples/rules/examples/base-example.xml";
    private static final String BIS_NEW_EXAMPLE = "peppol-bis3/3.1.0/examples/rules/examples/base-example.xml";
    private static final String AE_NEW_EXAMPLE = "pint-ae/1.0.5/unpacked/trn-invoice/example/Commercial invoice.xml";
    private static final String AE_OLD_EXAMPLE = "pint-ae/1.0.4/unpacked/trn-invoice/example/Doc-level-allowance-E-category.xml";

    private static Validator validator;
    private static Path vendor;

    @BeforeAll
    static void setUp(@TempDir Path home) throws IOException {
        String env = System.getenv("SECONDPASS_HOME");
        assumeTrue(env != null, "SECONDPASS_HOME is not set");
        vendor = Path.of(env, "vendor");
        for (String f : new String[] {BIS_OLD_EXAMPLE, BIS_NEW_EXAMPLE, AE_NEW_EXAMPLE, AE_OLD_EXAMPLE})
            assumeTrue(Files.exists(vendor.resolve(f)), "missing " + f + "; run scripts/fetch-rules.sh");
        // This checkout's rule packs with the downloaded files, whatever rulepacks.json the home holds.
        Files.copy(Path.of("rulepacks.json"), home.resolve("rulepacks.json"));
        Files.createSymbolicLink(home.resolve("vendor"), vendor);
        validator = new Validator(home);
    }

    private static byte[] read(String file) throws IOException {
        return Files.readAllBytes(vendor.resolve(file));
    }

    @Test
    void bisExamplesPassUnderTheirOwnVersion() throws IOException {
        assertEquals(Set.of(), validator.check("peppol-bis3", "3.0.22", read(BIS_OLD_EXAMPLE)).fatalRuleIds());
        assertEquals(Set.of(), validator.check("peppol-bis3", "3.1.0", read(BIS_NEW_EXAMPLE)).fatalRuleIds());
    }

    @Test
    void oldBisExampleFailsTheStricterGlnRule() throws IOException {
        // 3.1.0 accepts only 13-digit GLNs under scheme 0088; the 3.0.22 example carries longer ones.
        assertEquals(Set.of("PEPPOL-COMMON-R040"), validator.check("peppol-bis3", "3.1.0", read(BIS_OLD_EXAMPLE)).fatalRuleIds());
    }

    @Test
    void greekVatPrefixFailsOnlyUnderTheNewVersion() throws IOException {
        String xml = Files.readString(vendor.resolve(BIS_NEW_EXAMPLE));
        String buyerVat = "<cbc:CompanyID>SE4598375937</cbc:CompanyID>";
        assertTrue(xml.contains(buyerVat));
        byte[] edited = xml.replace(buyerVat, "<cbc:CompanyID>EL4598375937</cbc:CompanyID>").getBytes(StandardCharsets.UTF_8);

        assertEquals(Set.of(), validator.check("peppol-bis3", "3.0.22", edited).fatalRuleIds());
        assertEquals(Set.of("BR-CO-09"), validator.check("peppol-bis3", "3.1.0", edited).fatalRuleIds());
    }

    @Test
    void germanSelfBilledInvoicePassesOnlyUnderTheNewVersion() throws IOException {
        // Type code 389 between two German parties: 3.0.22 rejects the code, 3.1.0 accepts it.
        String xml = Files.readString(vendor.resolve(BIS_NEW_EXAMPLE));
        String sellerLegal = "<cbc:CompanyID>GB983294</cbc:CompanyID>\n            </cac:PartyLegalEntity>";
        assertTrue(xml.contains(sellerLegal));
        byte[] edited = xml
                .replace("<cbc:InvoiceTypeCode>380</cbc:InvoiceTypeCode>", "<cbc:InvoiceTypeCode>389</cbc:InvoiceTypeCode>")
                .replaceFirst("<cbc:IdentificationCode>GB</cbc:IdentificationCode>", "<cbc:IdentificationCode>DE</cbc:IdentificationCode>")
                .replaceFirst("<cbc:IdentificationCode>SE</cbc:IdentificationCode>", "<cbc:IdentificationCode>DE</cbc:IdentificationCode>")
                .replace(sellerLegal, sellerLegal + "<cac:Contact><cbc:Name>Seller Contact</cbc:Name>"
                        + "<cbc:Telephone>12345</cbc:Telephone><cbc:ElectronicMail>seller@example.com</cbc:ElectronicMail></cac:Contact>")
                .getBytes(StandardCharsets.UTF_8);

        assertEquals(Set.of("PEPPOL-EN16931-P0100"), validator.check("peppol-bis3", "3.0.22", edited).fatalRuleIds());
        assertEquals(Set.of(), validator.check("peppol-bis3", "3.1.0", edited).fatalRuleIds());
    }

    @Test
    void aePacksAreUnchanged() throws IOException {
        assertEquals(Set.of(), validator.check("pint-ae", "1.0.5", read(AE_NEW_EXAMPLE)).fatalRuleIds());
        assertEquals(Set.of(), validator.check("pint-ae", "1.0.4", read(AE_OLD_EXAMPLE)).fatalRuleIds());
        assertEquals(Set.of("ibr-168-ae"), validator.check("pint-ae", "1.0.5", read(AE_OLD_EXAMPLE)).fatalRuleIds());
    }
}
