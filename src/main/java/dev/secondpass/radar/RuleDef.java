package dev.secondpass.radar;

/**
 * One rule as its authors wrote it. {@code logic} is everything that decides the outcome:
 * where the rule applies, what it tests, and the variables and functions the test relies on.
 */
public record RuleDef(String docType, String id, String flag, String text, String logic) {
    public String key() {
        return docType + "|" + id;
    }
}
