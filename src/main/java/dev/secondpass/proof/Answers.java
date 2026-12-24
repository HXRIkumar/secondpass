package dev.secondpass.proof;

import dev.secondpass.doc.InvoiceDoc;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

/**
 * A person's answer is evidence to read, not text to paste. People answer the way they talk: "It corrects invoice
 * A-17 issued on 2026-06-10." is one answer about two fields, and neither field's value is that sentence. The
 * official rules would accept the whole sentence as an invoice number, so this is checked here.
 */
public final class Answers {
    private Answers() {}

    private static final Pattern DATE = Pattern.compile("\\d{4}-\\d{2}-\\d{2}");

    /** True when the answer is a sentence about values, not one value. */
    public static boolean statement(String answer) {
        String a = answer.strip();
        return a.split("\\s+").length >= 3 && a.matches(".*[.!?]");
    }

    /** The words of a sentence that could be the value of this field: dates for a date, words with a digit otherwise. */
    public static List<String> candidates(String answer, String path) {
        boolean date = InvoiceDoc.generic(InvoiceDoc.elementOf(path)).endsWith("Date");
        List<String> out = new ArrayList<>();
        for (String raw : answer.strip().split("\\s+")) {
            String t = raw.replaceAll("^\\p{Punct}+|\\p{Punct}+$", "");
            boolean isDate = DATE.matcher(t).matches();
            if ((date ? isDate : !isDate && t.matches(".*\\d.*")) && !out.contains(t)) out.add(t);
        }
        return out;
    }

    /** The value an answer gives for a field, or null when a sentence does not single one out. */
    public static String read(String answer, String path) {
        if (!statement(answer)) return answer.strip();
        List<String> c = candidates(answer, path);
        return c.size() == 1 ? c.get(0) : null;
    }

    /** Does the answer say this value for this field? */
    public static boolean says(String answer, String path, String value) {
        if (!statement(answer)) return Values.same(answer, value);
        if (value == null) return false;
        // A sentence that names two numbers of the same kind does not say which of them belongs in this field.
        List<String> alike = candidates(answer, path).stream().filter(t -> shape(t).equals(shape(value.strip()))).toList();
        return alike.size() == 1 && Values.same(alike.get(0), value);
    }

    private static String shape(String s) {
        return s.replaceAll("[0-9]", "9").replaceAll("[A-Za-z]", "A");
    }

    /**
     * The answer that covers a field: the one given for it, or a sentence given for the block it sits in (asked at a
     * neighbouring field of the same block, or at the block itself).
     */
    public static String covering(Map<String, String> answers, String path) {
        String own = answers.get(path);
        if (own != null) return own;
        for (Map.Entry<String, String> a : answers.entrySet()) {
            if (statement(a.getValue()) && sameBlock(a.getKey(), path)) return a.getValue();
        }
        return null;
    }

    /** Asked at a field beside this one, or at an element this one sits in. The invoice as a whole is not a block. */
    public static boolean sameBlock(String asked, String path) {
        String a = InvoiceDoc.elementOf(asked), p = InvoiceDoc.elementOf(path);
        if (a.lastIndexOf('/') <= 0) return false;
        if (p.startsWith(a + "/")) return true;
        String parent = a.substring(0, a.lastIndexOf('/'));
        return parent.lastIndexOf('/') > 0 && p.startsWith(parent + "/");
    }
}
