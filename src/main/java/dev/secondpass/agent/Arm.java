package dev.secondpass.agent;

/**
 * One way of running a case. The ablations ({@code full-no...}) each take one part away from {@code full}, so
 * the gap to {@code full} says what that part is worth. The plain arms are a different design, not an
 * ablation: the same model with the same instructions and the same data, whose edits are applied as given
 * and judged only by the official rules. {@code plain-hints} is also shown what the search found;
 * {@code plain-strong} adds more rounds, more reasoning effort and a pass in which the model reviews its own
 * edits and takes back the ones it cannot point to a source for.
 *
 * <p>{@code full-nochecker} is the full agent with the checker taken away from the model: the search runs
 * first and its finds are still proved, then the model writes straight into the invoice and only the official
 * rules judge what it wrote. It is both the ablation of the checker and the strongest rival without one.
 */
public record Arm(String name, boolean kernel, boolean model, boolean proofs, boolean reader, boolean select, boolean memory, boolean hints, boolean strong) {
    public static Arm of(String name) {
        return switch (name) {
            case "nothing" -> new Arm(name, false, false, false, false, false, false, false, false);
            case "kernel" -> new Arm(name, true, false, true, false, false, false, false, false);
            case "plain" -> new Arm(name, false, true, false, false, false, false, false, false);
            case "plain-hints" -> new Arm(name, false, true, false, false, false, false, true, false);
            case "plain-strong" -> new Arm(name, false, true, false, false, false, false, true, true);
            case "full" -> new Arm(name, true, true, true, true, true, true, true, false);
            case "full-noreader" -> new Arm(name, true, true, true, false, true, true, true, false);
            case "full-noselect" -> new Arm(name, true, true, true, true, false, true, true, false);
            case "full-nomemory" -> new Arm(name, true, true, true, true, true, false, true, false);
            case "full-nochecker" -> new Arm(name, true, true, false, false, true, false, true, false);
            case "full-nokernel" -> new Arm(name, false, true, true, true, true, true, false, false);
            default -> throw new IllegalArgumentException("Unknown arm " + name);
        };
    }
}
