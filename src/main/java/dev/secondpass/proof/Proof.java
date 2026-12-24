package dev.secondpass.proof;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;

/**
 * Why a change is allowed. One flat shape so a language model can fill it under a strict schema;
 * {@code kind} says which fields matter:
 * <ul>
 * <li>record: {@code source} = type:key of a linked record, {@code field}, {@code via}</li>
 * <li>document: {@code source} = document id, {@code quote} copied from it, {@code span} inside the quote, {@code via}</li>
 * <li>compute: {@code expr} over other values of the same invoice</li>
 * <li>rule: {@code rule} = id of the rule that leaves only one possible value</li>
 * <li>human: a person answered the question for this field</li>
 * <li>unbacked: (remove only) the tenant's own source for this field is empty</li>
 * <li>example: (add only) the format needs a value, no rule looks at it, and the publisher's examples all write this one</li>
 * <li>breakdown: a value of a tax breakdown's category that every line of that category states</li>
 * </ul>
 */
@JsonIgnoreProperties(ignoreUnknown = true)
public record Proof(String kind, String source, String field, String quote, String span, String via, String expr, String rule) {
    public static Proof record(String ref, String field, String via) { return new Proof("record", ref, field, null, null, via, null, null); }
    public static Proof document(String docId, String quote, String span, String via) { return new Proof("document", docId, null, quote, span, via, null, null); }
    public static Proof compute(String expr) { return new Proof("compute", null, null, null, null, null, expr, null); }
    public static Proof rule(String ruleId) { return new Proof("rule", null, null, null, null, null, null, ruleId); }
    public static Proof human() { return new Proof("human", null, null, null, null, null, null, null); }
    public static Proof example() { return new Proof("example", null, null, null, null, null, null, null); }
    public static Proof breakdown() { return new Proof("breakdown", null, null, null, null, null, null, null); }
    public static Proof unbacked() { return new Proof("unbacked", null, null, null, null, null, null, null); }
}
