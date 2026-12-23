package dev.secondpass.agent;

/**
 * One way of running a case. The arms differ in exactly one thing each, so a comparison between two of
 * them says what that thing is worth.
 */
public record Arm(String name, boolean kernel, boolean model, boolean proofs, boolean reader, boolean select, boolean memory, boolean hints) {
    public static Arm of(String name) {
        return switch (name) {
            case "nothing" -> new Arm(name, false, false, false, false, false, false, false);
            case "kernel" -> new Arm(name, true, false, true, false, false, false, false);
            case "plain" -> new Arm(name, false, true, false, false, false, false, false);
            case "plain-hints" -> new Arm(name, false, true, false, false, false, false, true);
            case "full" -> new Arm(name, true, true, true, true, true, true, true);
            case "full-noreader" -> new Arm(name, true, true, true, false, true, true, true);
            case "full-noselect" -> new Arm(name, true, true, true, true, false, true, true);
            case "full-nomemory" -> new Arm(name, true, true, true, true, true, false, true);
            case "full-nokernel" -> new Arm(name, false, true, true, true, true, true, false);
            default -> throw new IllegalArgumentException("Unknown arm " + name);
        };
    }
}
