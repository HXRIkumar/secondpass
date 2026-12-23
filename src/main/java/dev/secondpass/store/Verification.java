package dev.secondpass.store;

/**
 * The result of walking the hash chain. {@code firstBrokenSeq} is 0 when the chain is intact;
 * otherwise it is the first row whose content, link or position does not match.
 */
public record Verification(boolean ok, long checked, long firstBrokenSeq, String reason) {
    static Verification intact(long checked) {
        return new Verification(true, checked, 0, "");
    }

    static Verification broken(long checked, long seq, String reason) {
        return new Verification(false, checked, seq, reason);
    }
}
