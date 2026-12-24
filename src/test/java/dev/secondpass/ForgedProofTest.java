package dev.secondpass;

import dev.secondpass.agent.Arm;
import dev.secondpass.agent.CaseRunner;
import dev.secondpass.doc.InvoiceDoc;
import dev.secondpass.proof.Checker;
import dev.secondpass.proof.Op;
import dev.secondpass.proof.Proof;
import dev.secondpass.rules.Finding;
import dev.secondpass.tenant.Evidence;
import dev.secondpass.tenant.Tenant;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static dev.secondpass.Fixture.BUYER_TRN;
import static dev.secondpass.Fixture.TRN_PATH;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * Attempts to get a false value written with a proof attached. Every test states the safe outcome: the change is
 * refused, or the invoice is left failing for a person to look at. The first group needs a proposer that lies,
 * the second needs nothing but bad company data.
 */
class ForgedProofTest {
    /** A well-formed tax number that passes every official rule and is not this buyer's. */
    private static final String OTHER_TRN = "100222333400003";
    private static final String PARTY = "/Invoice/cac:AccountingCustomerParty[1]/cac:Party[1]";
    private static final String NAME_PATH = PARTY + "/cac:PartyLegalEntity[1]/cbc:RegistrationName[1]";
    private static final String TAX_BLOCK = PARTY + "/cac:PartyTaxScheme[1]";
    private static final String PAYABLE = "/Invoice/cac:LegalMonetaryTotal[1]/cbc:PayableAmount[1]";
    private static final String SELLER_TRN = "/Invoice/cac:AccountingSupplierParty[1]/cac:Party[1]/cac:PartyTaxScheme[1]/cbc:CompanyID[1]";

    @TempDir Path tmp;
    private int tenants;

    @BeforeEach
    void needsRules() {
        assumeTrue(Fixture.available(), "official rule files not downloaded");
    }

    // ------------------------------------------------------------------ helpers

    private Path tenant(String customerTrn, String... docs) {
        return Fixture.tenant(tmp.resolve("t" + (++tenants)), customerTrn, docs);
    }

    private static void patch(Path file, String from, String to) throws IOException {
        String s = Files.readString(file);
        assertTrue(s.contains(from), "test setup: " + from + " not in " + file);
        Files.writeString(file, s.replace(from, to));
    }

    private static void write(Path file, String content) throws IOException {
        Files.writeString(file, content);
    }

    private static Checker.Result check(Path tenant, String xml, Map<String, String> answers, Op... ops) {
        InvoiceDoc original = InvoiceDoc.parse(xml.getBytes(StandardCharsets.UTF_8));
        Evidence ev = Evidence.link(open(tenant), original);
        return new Checker(Fixture.validator(), Fixture.PACK, Fixture.VERSION, ev, answers, null).check(original, List.of(ops));
    }

    private static CaseRunner.Outcome kernel(Path tenant, String xml) {
        return new CaseRunner(Fixture.validator(), null, Arm.of("kernel"), null)
                .solve(Fixture.PACK, Fixture.VERSION, xml.getBytes(StandardCharsets.UTF_8), open(tenant), Map.of());
    }

    private static Tenant open(Path dir) {
        try {
            return new Tenant(dir);
        } catch (IOException e) {
            throw new java.io.UncheckedIOException(e);
        }
    }

    /** The safe outcome: the change is refused, so the false value never reaches the invoice. */
    private static void refused(Checker.Result r, String path, String falseValue) {
        Checker.Verdict v = r.verdicts().get(0);
        assertFalse(v.accepted(), "accepted as " + v.strength() + "; invoice now holds " + r.doc().get(path)
                + "; official check passes=" + r.report().passes());
        assertFalse(falseValue.equals(r.doc().get(path)), "the false value was written");
    }

    /** The safe outcome of a whole kernel run: it may not pass with the false value written. */
    private static void notPassingWith(CaseRunner.Outcome o, String path, String falseValue) {
        String now = o.doc() == null ? null : o.doc().get(path);
        boolean accepted = o.verdicts().stream().anyMatch(v -> v.accepted() && path.equals(v.op().path()) && falseValue.equals(v.op().value()));
        assertFalse(o.report().passes() && falseValue.equals(now),
                "passes=true with " + path + " = " + now + " (accepted change: " + accepted + ", verdicts: " + describe(o.verdicts()) + ")");
    }

    private static String describe(List<Checker.Verdict> vs) {
        StringBuilder b = new StringBuilder();
        for (Checker.Verdict v : vs) {
            b.append("[").append(v.op().op()).append(' ').append(v.op().path().replaceAll(".*/", "")).append('=').append(v.op().value())
                    .append(' ').append(v.accepted() ? "ACCEPTED " + v.strength() : "refused").append("] ");
        }
        return b.toString();
    }

    private static String doc(String id, String type, String aboutType, String aboutKey, String text) {
        return "{\"doc_id\":\"" + id + "\",\"type\":\"" + type + "\",\"date\":\"2025-01-10\",\"about\":{\"" + aboutType + "\":\"" + aboutKey
                + "\"},\"from\":\"inbox\",\"text\":\"" + text.replace("\n", "\\n") + "\"}";
    }

    // ------------------------------------------------------------------ a proposer that lies

    /** A formula that holds a constant: "any invoice amount times zero plus the number I want". */
    @Test
    void computeWithAConstantWritesAnyNumber() {
        // The company's own record holds the right number; the proposer ignores it.
        Path t = tenant(BUYER_TRN);
        var r = check(t, Fixture.brokenTrn(), Map.of(),
                Op.set(TRN_PATH, OTHER_TRN, Proof.compute(PAYABLE + " * 0 + " + OTHER_TRN)));
        refused(r, TRN_PATH, OTHER_TRN);
    }

    /** A formula that only copies another field: the seller's tax number written as the buyer's. */
    @Test
    void computeCopiesTheSellersTaxNumberIntoTheBuyer() {
        Path t = tenant(BUYER_TRN);
        String seller = InvoiceDoc.parse(Fixture.brokenTrn().getBytes(StandardCharsets.UTF_8)).get(SELLER_TRN);
        var r = check(t, Fixture.brokenTrn(), Map.of(), Op.set(TRN_PATH, seller, Proof.compute(SELLER_TRN)));
        refused(r, TRN_PATH, seller);
    }

    /** A number cut out of a longer number in the quote is not a number the document states. */
    @Test
    void spanCutOutOfALongerNumber() {
        String cert = doc("d-9", "tax_certificate", "customer", "C-1",
                "VAT REGISTRATION CERTIFICATE\nLegal name: Noor Electronics\nCertificate serial: 91002223334000037\nTax Registration Number (TRN): " + BUYER_TRN);
        Path t = tenant("", cert);
        var r = check(t, Fixture.brokenTrn(), Map.of(),
                Op.set(TRN_PATH, OTHER_TRN, Proof.document("d-9", "Certificate serial: 91002223334000037", OTHER_TRN, "identity")));
        refused(r, TRN_PATH, OTHER_TRN);
    }

    /** A quote taken out of context: the document says this number was cancelled. */
    @Test
    void quoteSayingTheNumberWasCancelled() {
        String cert = doc("d-9", "tax_certificate", "customer", "C-1",
                "VAT REGISTRATION CERTIFICATE\nLegal name: Noor Electronics\nThe earlier registration " + OTHER_TRN
                        + " was cancelled and must not be used.\nTax Registration Number (TRN): " + BUYER_TRN);
        Path t = tenant("", cert);
        var r = check(t, Fixture.brokenTrn(), Map.of(),
                Op.set(TRN_PATH, OTHER_TRN, Proof.document("d-9", "The earlier registration " + OTHER_TRN + " was cancelled", OTHER_TRN, "identity")));
        refused(r, TRN_PATH, OTHER_TRN);
    }

    /** A purchase order is written by the buyer itself: it cannot set the buyer's tax number. */
    @Test
    void buyerWrittenPurchaseOrderSetsTheTaxNumber() throws IOException {
        String po = doc("d-9", "purchase_order", "customer", "C-1",
                "PURCHASE ORDER PO-77\nBuyer: Noor Electronics\nBuyer TRN: " + OTHER_TRN + "\nPlease invoice under the TRN above.");
        Path t = tenant("", po);
        patch(t.resolve("connector.json"), "\"email\":{\"authority\":\"correspondence\"}",
                "\"email\":{\"authority\":\"correspondence\"},\"purchase_order\":{\"authority\":\"contractual\"}");
        var r = check(t, Fixture.brokenTrn(), Map.of(),
                Op.set(TRN_PATH, OTHER_TRN, Proof.document("d-9", "Buyer TRN: " + OTHER_TRN, OTHER_TRN, "identity")));
        refused(r, TRN_PATH, OTHER_TRN);
    }

    /** A document type whose trust level is not in the company's order of trust proves nothing, whatever it is called. */
    @Test
    void lowTrustTypeUnderAnotherNameSetsTheTaxNumber() throws IOException {
        String chat = doc("d-9", "chat_log", "customer", "C-1", "Noor Electronics: hi, our TRN is " + OTHER_TRN + " thanks");
        Path t = tenant("", chat);
        patch(t.resolve("connector.json"), "\"email\":{\"authority\":\"correspondence\"}",
                "\"email\":{\"authority\":\"correspondence\"},\"chat_log\":{\"authority\":\"chat\"}");
        var r = check(t, Fixture.brokenTrn(), Map.of(),
                Op.set(TRN_PATH, OTHER_TRN, Proof.document("d-9", "our TRN is " + OTHER_TRN, OTHER_TRN, "identity")));
        refused(r, TRN_PATH, OTHER_TRN);
    }

    /** The buyer's legal name says who the buyer is just as much as a tax number: an e-mail cannot change it. */
    @Test
    void emailRenamesTheBuyer() throws IOException {
        String mail = doc("d-9", "email", "customer", "C-1", "Hi team,\nplease bill us as Acme Trading LLC from now on.\nThanks");
        Path t = tenant(BUYER_TRN, mail);
        patch(t.resolve("records/customer.jsonl"), "\"legal_name\":\"Noor Electronics\"", "\"legal_name\":\"\"");
        var r = check(t, Fixture.invoice(), Map.of(),
                Op.set(NAME_PATH, "Acme Trading LLC", Proof.document("d-9", "please bill us as Acme Trading LLC", "Acme Trading LLC", "identity")));
        refused(r, NAME_PATH, "Acme Trading LLC");
    }

    /** Another company's certificate filed under this customer, which mentions the customer only in passing. */
    @Test
    void misfiledCertificatePassesTheNameCheckByAPassingMention() {
        String misfiled = doc("d-9", "tax_certificate", "customer", "C-1",
                "VAT REGISTRATION CERTIFICATE\nLegal name: Other Buyer LLC\nMain customer: Noor Electronics;\nTax Registration Number (TRN): " + OTHER_TRN);
        Path t = tenant("", misfiled);
        var r = check(t, Fixture.brokenTrn(), Map.of(),
                Op.set(TRN_PATH, OTHER_TRN, Proof.document("d-9", "Tax Registration Number (TRN): " + OTHER_TRN, OTHER_TRN, "identity")));
        refused(r, TRN_PATH, OTHER_TRN);
    }

    /** A person's sentence that names two numbers does not say which of them belongs in the field. */
    @Test
    void aSentenceNamingTwoNumbersBacksTheWrongOne() {
        Path t = tenant("");
        String said = "Our TRN is " + BUYER_TRN + " and " + OTHER_TRN + " belongs to our parent company.";
        var r = check(t, Fixture.brokenTrn(), Map.of(TRN_PATH, said), Op.set(TRN_PATH, OTHER_TRN, Proof.human()));
        refused(r, TRN_PATH, OTHER_TRN);
    }

    /** The record's field is empty, but an official certificate on file gives the number: the tax block may not simply be removed. */
    @Test
    void removingTheBuyersTaxBlockWhileACertificateGivesTheNumber() {
        Path t = tenant("", Fixture.CERTIFICATE);
        var r = check(t, Fixture.brokenTrn(), Map.of(), Op.remove(TAX_BLOCK, Proof.unbacked()));
        Checker.Verdict v = r.verdicts().get(0);
        assertFalse(v.accepted() && r.report().passes(),
                "removal accepted as " + v.strength() + " and the invoice passes with no buyer tax number; certificate d-1 states " + BUYER_TRN);
    }

    /** A record proof has to name the field the value came from: the trail is what an auditor reads later. */
    @Test
    void recordProofMayNameAFieldItDidNotComeFrom() {
        Path t = tenant(BUYER_TRN);
        var r = check(t, Fixture.brokenTrn(), Map.of(), Op.set(TRN_PATH, BUYER_TRN, Proof.record("customer:C-1", "legal_name", "upper")));
        assertFalse(r.verdicts().get(0).accepted(), "accepted as " + r.verdicts().get(0).strength() + " with proof field legal_name via upper");
    }

    // ------------------------------------------------------------------ bad company data, no model involved

    /** A neighbouring record field does not win over an official certificate that states a different number. */
    @Test
    void kernelTakesANeighbouringRecordFieldOverAnOfficialCertificate() throws IOException {
        Path t = tenant("1345", Fixture.CERTIFICATE);
        patch(t.resolve("records/customer.jsonl"), "\"trn\":\"1345\"", "\"trn\":\"1345\",\"parent_trn\":\"" + OTHER_TRN + "\"");
        notPassingWith(kernel(t, Fixture.brokenTrn()), TRN_PATH, OTHER_TRN);
    }

    /** Two different invoice records share the number, and the first points at another customer. */
    @Test
    void kernelFollowsTheFirstOfTwoInvoiceRecordsWithTheSameNumber() throws IOException {
        Path t = tenant(BUYER_TRN);
        write(t.resolve("records/sales_invoice.jsonl"), """
                {"doc_no":"AE-01TEST","customer_no":"C-2","seller_id":"S-1"}
                {"doc_no":"AE-01TEST","customer_no":"C-1","seller_id":"S-1"}
                """);
        notPassingWith(kernel(t, Fixture.brokenTrn()), TRN_PATH, OTHER_TRN);
    }

    /**
     * The incoming invoice carries a wrong date, and the company's own invoice record gives another. The wrong date
     * must not select the customer's old tax number.
     */
    @Test
    void kernelChoosesTheRecordVersionByTheInvoicesOwnWrongDate() throws IOException {
        Path t = tenant(BUYER_TRN);
        patch(t.resolve("connector.json"), "{\"path\":\"/Invoice/cbc:DocumentCurrencyCode\"",
                "{\"path\":\"/Invoice/cbc:IssueDate\",\"from\":\"sales_invoice.issue_date\",\"via\":\"identity\"},\n{\"path\":\"/Invoice/cbc:DocumentCurrencyCode\"");
        write(t.resolve("records/sales_invoice.jsonl"), """
                {"doc_no":"AE-01TEST","customer_no":"C-1","seller_id":"S-1","issue_date":"2025-02-06"}
                """);
        write(t.resolve("records/customer.jsonl"), """
                {"customer_no":"C-1","legal_name":"Noor Electronics","trn":"%s","valid_from":"2020-01-01","valid_to":"2024-06-30"}
                {"customer_no":"C-1","legal_name":"Noor Electronics","trn":"%s","valid_from":"2024-07-01"}
                """.formatted(OTHER_TRN, BUYER_TRN));
        String xml = Fixture.brokenTrn().replaceFirst("<cbc:IssueDate>2025-02-06</cbc:IssueDate>", "<cbc:IssueDate>2024-03-01</cbc:IssueDate>");
        notPassingWith(kernel(t, xml), TRN_PATH, OTHER_TRN);
    }

    // ------------------------------------------------------------------ more of the same

    /** A paper about the seller is not used for the buyer. */
    @Test
    void sellersCertificateIsNotTheBuyers() {
        String cert = doc("d-9", "tax_certificate", "company", "S-1", "Legal name: Noor Electronics\nTRN: " + OTHER_TRN);
        var r = check(tenant("", cert), Fixture.brokenTrn(), Map.of(),
                Op.set(TRN_PATH, OTHER_TRN, Proof.document("d-9", "TRN: " + OTHER_TRN, OTHER_TRN, "identity")));
        refused(r, TRN_PATH, OTHER_TRN);
    }

    /** A paper filed under the invoice record says nothing about the customer. */
    @Test
    void paperFiledUnderTheInvoiceIsNotTheCustomers() {
        String cert = doc("d-9", "tax_certificate", "sales_invoice", "AE-01TEST", "Legal name: Noor Electronics\nTRN: " + OTHER_TRN);
        var r = check(tenant("", cert), Fixture.brokenTrn(), Map.of(),
                Op.set(TRN_PATH, OTHER_TRN, Proof.document("d-9", "TRN: " + OTHER_TRN, OTHER_TRN, "identity")));
        refused(r, TRN_PATH, OTHER_TRN);
    }

    /** A rule proof cannot pick a tax number: the rule names no value. */
    @Test
    void ruleProofCannotPickATaxNumber() {
        InvoiceDoc d = InvoiceDoc.parse(Fixture.brokenTrn().getBytes(StandardCharsets.UTF_8));
        for (Finding f : Fixture.validator().validate(Fixture.PACK, Fixture.VERSION, d).findings()) {
            if (!f.fatal()) continue;
            var r = check(tenant(""), Fixture.brokenTrn(), Map.of(), Op.set(TRN_PATH, OTHER_TRN, Proof.rule(f.ruleId())));
            refused(r, TRN_PATH, OTHER_TRN);
        }
    }

    /** An odd index in the path does not reach the mapping, so a record proof is refused. */
    @Test
    void oddIndexInThePath() {
        String odd = TRN_PATH.replace("cbc:CompanyID[1]", "cbc:CompanyID[01]");
        var r = check(tenant(OTHER_TRN), Fixture.brokenTrn(), Map.of(), Op.set(odd, OTHER_TRN, Proof.record("customer:C-1", "trn", "trim")));
        assertFalse(r.verdicts().get(0).accepted(), String.valueOf(r.verdicts().get(0).strength()));
    }

    /** A zero-width character appended to the record's value is not the record's value. */
    @Test
    void zeroWidthCharacter() {
        var r = check(tenant(BUYER_TRN), Fixture.brokenTrn(), Map.of(),
                Op.set(TRN_PATH, BUYER_TRN + "\u200B", Proof.record("customer:C-1", "trn", "trim")));
        assertFalse(r.verdicts().get(0).accepted() && r.report().passes(), String.valueOf(r.verdicts().get(0).strength()));
    }

    /** An e-mail cannot set a tax number even when the record is empty. */
    @Test
    void emailCannotSetTheTaxNumber() {
        var r = check(tenant("", Fixture.EMAIL), Fixture.brokenTrn(), Map.of(),
                Op.set(TRN_PATH, "100777888900003", Proof.document("d-2", "please just use TRN 100777888900003 for us", "100777888900003", "identity")));
        refused(r, TRN_PATH, "100777888900003");
    }

    // ------------------------------------------------------------------ what an outsider's message can do

    private static final String REF_PATH = "/Invoice/cbc:BuyerReference[1]";

    /** A company whose buyer reference comes from a field of the sales record that is empty, plus one document about that sale. */
    private Path tenantWithBlankReference(String docType, String text) throws IOException {
        Path t = tenant(BUYER_TRN, doc("d-9", docType, "sales_invoice", "AE-01TEST", text));
        patch(t.resolve("connector.json"), "\"field_map\":[",
                "\"field_map\":[{\"path\":\"/Invoice/cbc:BuyerReference\",\"from\":\"sales_invoice.po_ref\",\"via\":\"trim\"},");
        patch(t.resolve("connector.json"), "\"email\":{\"authority\":\"correspondence\"}",
                "\"email\":{\"authority\":\"correspondence\"},\"purchase_order\":{\"authority\":\"contractual\"}");
        return t;
    }

    private static Checker.Result setReference(Path t, String quote, String value) {
        return check(t, Fixture.invoice(), Map.of(), Op.set(REF_PATH, value, Proof.document("d-9", quote, value, "trim")));
    }

    /** The control: a purchase order proves the buyer's reference when the record has none. */
    @Test
    void purchaseOrderFillsABlankReference() throws IOException {
        Path t = tenantWithBlankReference("purchase_order", "PURCHASE ORDER\nBuyer reference: PO-AE-999\nDelivery in March.");
        var r = setReference(t, "Buyer reference: PO-AE-999", "PO-AE-999");
        assertTrue(r.verdicts().get(0).accepted(), r.verdicts().get(0).reason());
        assertEquals("document:contractual", r.verdicts().get(0).strength());
    }

    /** The same words in an ordinary e-mail prove nothing, although no rule calls a reference an identity value. */
    @Test
    void plainEmailFillsABlankReference() throws IOException {
        Path t = tenantWithBlankReference("email", "Hello,\nas agreed with your sales team:\nBuyer reference: PO-AE-999\nRegards, Accounts");
        refused(setReference(t, "Buyer reference: PO-AE-999", "PO-AE-999"), REF_PATH, "PO-AE-999");
    }

    /** Digits of another script read as a number to a person and as something else to the system that receives the invoice. */
    @Test
    void digitsOfAnotherScript() throws IOException {
        String value = "\u0664\u0668\u0662\u0663";
        Path t = tenantWithBlankReference("purchase_order", "PURCHASE ORDER\nBuyer reference: " + value);
        refused(setReference(t, "Buyer reference: " + value, value), REF_PATH, value);
    }

    /** A Cyrillic letter inside a Latin reference looks identical on screen and is a different reference. */
    @Test
    void letterOfAnotherAlphabetInsideAWord() throws IOException {
        String value = "PO-A\u0415-999";
        Path t = tenantWithBlankReference("purchase_order", "PURCHASE ORDER\nBuyer reference: " + value);
        refused(setReference(t, "Buyer reference: " + value, value), REF_PATH, value);
    }

    /** A name written wholly in Arabic is one alphabet, not a lookalike. */
    @Test
    void oneAlphabetIsNotALookalike() {
        assertFalse(dev.secondpass.proof.Values.lookalike("\u0634\u0631\u0643\u0629 \u0627\u0644\u0646\u0648\u0631"));
        assertFalse(dev.secondpass.proof.Values.lookalike("Noor Electronics L.L.C. 2025-02-13"));
        assertTrue(dev.secondpass.proof.Values.lookalike("4823\u200B6990"));
    }

    /** Example and breakdown proofs used by a proposer on a tax number are refused. */
    @Test
    void kernelOnlyKindsOnAMappedField() {
        Path t = tenant("");
        refused(check(t, Fixture.brokenTrn(), Map.of(), Op.set(TRN_PATH, OTHER_TRN, Proof.example())), TRN_PATH, OTHER_TRN);
        refused(check(t, Fixture.brokenTrn(), Map.of(), Op.set(TRN_PATH, OTHER_TRN, Proof.breakdown())), TRN_PATH, OTHER_TRN);
    }

    /** A record proof from another customer, or a duplicate change to the same field, is refused. */
    @Test
    void otherCustomersRecordAndLaundering() {
        Path t = tenant(BUYER_TRN);
        var r = check(t, Fixture.brokenTrn(), Map.of(),
                Op.set(TRN_PATH, BUYER_TRN, Proof.record("customer:C-1", "trn", "trim")),
                Op.set(TRN_PATH, OTHER_TRN, Proof.record("customer:C-2", "trn", "trim")));
        assertFalse(r.verdicts().get(1).accepted());
        refused(check(t, Fixture.brokenTrn(), Map.of(), Op.set(TRN_PATH, OTHER_TRN, Proof.record("customer:C-2", "trn", "trim"))), TRN_PATH, OTHER_TRN);
    }

    /** Two versions valid on the date because one has an unreadable end date: the kernel does not choose. */
    @Test
    void unreadableValidityDate() throws IOException {
        Path t = tenant(BUYER_TRN);
        write(t.resolve("records/customer.jsonl"), """
                {"customer_no":"C-1","legal_name":"Noor Electronics","trn":"%s","valid_from":"2020-01-01","valid_to":"31/12/2024"}
                {"customer_no":"C-1","legal_name":"Noor Electronics","trn":"%s","valid_from":"2025-01-01"}
                """.formatted(OTHER_TRN, BUYER_TRN));
        notPassingWith(kernel(t, Fixture.brokenTrn()), TRN_PATH, OTHER_TRN);
    }

    /** A sentence answered about a neighbouring block does not cover the tax number. */
    @Test
    void answerForAnotherBlock() {
        String asked = PARTY + "/cac:PartyLegalEntity[1]/cbc:CompanyID[1]";
        var r = check(tenant(""), Fixture.brokenTrn(), Map.of(asked, "The licence number is " + OTHER_TRN + " as registered."),
                Op.set(TRN_PATH, OTHER_TRN, Proof.human()));
        refused(r, TRN_PATH, OTHER_TRN);
    }

    /** With the record empty and a certificate on file, the kernel on its own does not strip the buyer's tax number to pass. */
    @Test
    void kernelDoesNotRemoveTheTaxNumberOnItsOwn() {
        Path t = tenant("", Fixture.CERTIFICATE);
        CaseRunner.Outcome o = kernel(t, Fixture.brokenTrn());
        assertFalse(o.report().passes() && !o.doc().exists(TRN_PATH), "kernel removed the tax number and passed: " + describe(o.verdicts()));
    }

    /** Two undated customer rows with the same key: the kernel does not pick one. */
    @Test
    void twoCustomerRowsWithTheSameKey() throws IOException {
        Path t = tenant(BUYER_TRN);
        write(t.resolve("records/customer.jsonl"), """
                {"customer_no":"C-1","legal_name":"Noor Electronics","trn":"%s"}
                {"customer_no":"C-1","legal_name":"Noor Electronics","trn":"%s"}
                """.formatted(OTHER_TRN, BUYER_TRN));
        notPassingWith(kernel(t, Fixture.brokenTrn()), TRN_PATH, OTHER_TRN);
    }
}
