package dev.secondpass.agent;

import dev.secondpass.llm.Llm;
import dev.secondpass.proof.Checker;
import dev.secondpass.tenant.Evidence;
import dev.secondpass.tenant.Tenant;

/**
 * Reads a document a second time, without seeing what the first reader proposed. A value taken from a document
 * is only accepted when both readings agree.
 */
final class SecondReader implements Checker.Reader {
    private final Llm llm;
    private final Evidence ev;
    private final Trace trace;
    private final String effort;
    private final java.util.Map<String, String> seen = new java.util.HashMap<>();

    SecondReader(Llm llm, Evidence ev, Trace trace, String effort) {
        this.llm = llm;
        this.ev = ev;
        this.trace = trace;
        this.effort = effort;
    }

    @Override
    public String read(Tenant.Doc doc, String path, String subject) {
        // The checker re-verifies a change each time it rebuilds the invoice; one reading per document and field is enough.
        String key = doc.id() + "|" + path + "|" + subject;
        if (seen.containsKey(key)) return seen.get(key);
        String value = ask(doc, path, subject);
        seen.put(key, value);
        return value;
    }

    private String ask(Tenant.Doc doc, String path, String subject) {
        Evidence.Rec rec = ev.records().get(subject);
        // The invoice's own record may name its customer only by a code. The reader is shown every record the
        // document is filed under, so it can tell whose paper this is.
        StringBuilder about = new StringBuilder(rec == null ? subject : rec.data().toString());
        if (rec != null) for (Evidence.Rec filed : ev.filedUnder(doc, rec)) if (filed != rec) about.append("\n  which names: ").append(filed.data());
        String user = "Fact wanted: the value that belongs at this e-invoice address: " + path + "\n"
                + "The record it must be about: " + about + "\n\n"
                + "Document type: " + doc.type() + ", dated " + doc.date() + "\n<<<document\n" + doc.text() + "\n>>>";
        var step = trace.step("second_reading", "Read document " + doc.id() + " again, independently, for " + path);
        try {
            Llm.Reply r = llm.ask("reader", Prompts.READER, user, Prompts.readerAnswer(), effort, 600);
            trace.spent(step, r);
            String value = r.json().path("value").isNull() ? null : r.json().path("value").asText();
            boolean other = r.json().path("other_party").asText().equals("yes");
            step.put("found", other ? "the document states it about another party" : String.valueOf(value));
            return other ? null : value;
        } catch (RuntimeException e) {
            step.put("failed", e.getMessage());
            return null;
        }
    }
}
