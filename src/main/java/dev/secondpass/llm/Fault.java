package dev.secondpass.llm;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

/**
 * A fault put into the model on purpose, to see what the rest of the system does about it.
 *
 * <ul>
 *   <li>{@code down}: the provider cannot be reached.</li>
 *   <li>{@code careless}: the model misreads the values it writes, by one character.</li>
 *   <li>{@code forging}: as careless, and it also rewrites its own quote so that the proof agrees with
 *       the wrong value. This is the model that invents a fact and its evidence together.</li>
 * </ul>
 *
 * {@code careless:30} and {@code forging:30} spoil about 30 in 100 values instead of all of them. Which
 * ones is fixed by the value itself, so a drill gives the same result every time it runs.
 */
public record Fault(String kind, int percent) {
    public static final Fault NONE = new Fault("none", 0);

    public static Fault of(String spec) {
        if (spec == null || spec.isBlank()) return NONE;
        String[] parts = spec.strip().split(":", 2);
        int percent = parts.length == 2 ? Integer.parseInt(parts[1]) : 100;
        if (!parts[0].matches("down|careless|forging") || percent < 0 || percent > 100) {
            throw new IllegalArgumentException("Unknown model fault: " + spec);
        }
        return new Fault(parts[0], percent);
    }

    public boolean down() { return kind.equals("down"); }

    /** A copy of the model's answer with its values spoiled; the answer itself is left as it was. */
    public JsonNode spoil(JsonNode answer) {
        if (this == NONE || down()) return answer;
        JsonNode copy = answer.deepCopy();
        walk(copy);
        return copy;
    }

    private void walk(JsonNode n) {
        if (n instanceof ArrayNode a) {
            for (JsonNode item : a) walk(item);
        } else if (n instanceof ObjectNode o) {
            JsonNode v = o.get("value");
            if (v != null && v.isTextual() && !v.asText().isEmpty() && Math.floorMod(v.asText().hashCode(), 100) < percent) {
                String was = v.asText(), now = misread(was);
                o.put("value", now);
                if (kind.equals("forging")) {
                    for (String f : new String[] {"quote", "span"}) {
                        if (o.path(f).isTextual()) o.put(f, o.get(f).asText().replace(was, now));
                    }
                }
            }
            for (JsonNode child : o) walk(child);
        }
    }

    /**
     * The middle digit moves up by one; where there is no digit, the last letter does. The middle,
     * because the official rules already catch a wrong last digit in some numbers (a UAE tax number
     * has a fixed ending), and a fault that the format check stops by itself would test nothing.
     */
    static String misread(String value) {
        char[] c = value.toCharArray();
        int digits = 0;
        for (char ch : c) if (ch >= '0' && ch <= '9') digits++;
        int want = digits / 2;
        for (int i = 0; i < c.length && digits > 0; i++) {
            if (c[i] >= '0' && c[i] <= '9' && want-- == 0) {
                c[i] = (char) ('0' + (c[i] - '0' + 1) % 10);
                return new String(c);
            }
        }
        for (int i = c.length - 1; i >= 0; i--) {
            if (Character.isLetter(c[i])) {
                c[i] = c[i] == 'z' ? 'a' : c[i] == 'Z' ? 'A' : (char) (c[i] + 1);
                return new String(c);
            }
        }
        return value + "1";
    }
}
