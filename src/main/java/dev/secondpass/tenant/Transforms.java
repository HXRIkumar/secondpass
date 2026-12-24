package dev.secondpass.tenant;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.time.format.ResolverStyle;
import java.util.Locale;
import java.util.Map;

/**
 * The closed list of ways a source value may be reshaped on its way into an invoice.
 * Anything not on this list is not a transform, so a proof cannot smuggle a new value in through one.
 */
public final class Transforms {
    private Transforms() {}

    /** Thrown when a transform cannot be applied to a value (bad date, missing lookup key, ...). */
    public static final class Failed extends RuntimeException {
        public Failed(String message) { super(message); }
    }

    public static boolean known(String via) {
        if (via == null) return false;
        return switch (name(via)) {
            case "identity", "trim", "upper", "nospace", "alnum" -> arg(via) == null;
            case "date", "decimal", "lookup", "const" -> arg(via) != null;
            default -> false;
        };
    }

    public static String name(String via) {
        int c = via.indexOf(':');
        return c < 0 ? via : via.substring(0, c);
    }

    public static String arg(String via) {
        int c = via.indexOf(':');
        return c < 0 ? null : via.substring(c + 1);
    }

    /** Applies a transform. A null input stays null (no source value means no invoice value), except for const. */
    public static String apply(String via, String raw, Map<String, Map<String, String>> lookups) {
        String name = name(via);
        String arg = arg(via);
        if (name.equals("const")) return arg;
        if (raw == null) return null;
        switch (name) {
            case "identity": return raw;
            case "trim": return raw.strip();
            case "upper": return raw.toUpperCase(Locale.ROOT);
            case "nospace": return raw.replaceAll("[\\s\\u00A0-]", "");
            case "alnum": return raw.replaceAll("[^\\p{L}\\p{Nd}]", "");
            case "date":
                try {
                    DateTimeFormatter f = DateTimeFormatter.ofPattern(arg.replace("yyyy", "uuuu"), Locale.ENGLISH)
                            .withResolverStyle(ResolverStyle.STRICT);
                    return LocalDate.parse(raw.strip(), f).toString();
                } catch (RuntimeException e) {
                    throw new Failed("'" + raw + "' is not a date in the form " + arg);
                }
            case "decimal":
                try {
                    return new BigDecimal(raw.strip()).setScale(Integer.parseInt(arg), RoundingMode.HALF_UP).toPlainString();
                } catch (RuntimeException e) {
                    throw new Failed("'" + raw + "' is not a number");
                }
            case "lookup":
                Map<String, String> table = lookups == null ? null : lookups.get(arg);
                if (table == null) throw new Failed("No lookup table called " + arg);
                String out = table.get(raw);
                if (out == null) throw new Failed("Lookup table " + arg + " has no entry for '" + raw + "'");
                return out;
            default:
                throw new Failed("Unknown transform " + via);
        }
    }
}
