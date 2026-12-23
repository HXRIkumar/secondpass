package dev.secondpass.proof;

import java.math.BigDecimal;
import java.math.MathContext;
import java.math.RoundingMode;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * A tiny arithmetic language over the values of one invoice: numbers, addresses, {@code sum(address with [*])},
 * {@code + - * /}, brackets and {@code round(x, places)} (half up). Nothing else: no functions that could
 * produce a value that is not arithmetic on the invoice itself.
 */
public final class Expr {
    private final String src;
    private final Map<String, String> leaves;
    private final Set<String> refs = new LinkedHashSet<>();
    private int pos;

    private Expr(String src, Map<String, String> leaves) {
        this.src = src;
        this.leaves = leaves;
    }

    public record Result(BigDecimal value, Set<String> refs) {}

    /** @throws IllegalArgumentException when the expression is malformed or reads a value that is not a number */
    public static Result eval(String src, Map<String, String> leaves) {
        Expr e = new Expr(src, leaves);
        BigDecimal v = e.sum();
        e.ws();
        if (e.pos != src.length()) throw new IllegalArgumentException("Unexpected '" + src.substring(e.pos) + "'");
        return new Result(v, e.refs);
    }

    private BigDecimal sum() {
        BigDecimal v = product();
        while (true) {
            ws();
            if (eat('+')) v = v.add(product());
            else if (eat('-')) v = v.subtract(product());
            else return v;
        }
    }

    private BigDecimal product() {
        BigDecimal v = unary();
        while (true) {
            ws();
            if (eat('*')) v = v.multiply(unary());
            else if (eat('/')) {
                BigDecimal d = unary();
                if (d.signum() == 0) throw new IllegalArgumentException("Division by zero");
                v = v.divide(d, MathContext.DECIMAL64);
            } else return v;
        }
    }

    private BigDecimal unary() {
        ws();
        if (eat('-')) return unary().negate();
        if (eat('(')) {
            BigDecimal v = sum();
            expect(')');
            return v;
        }
        if (src.startsWith("round(", pos)) {
            pos += 6;
            BigDecimal v = sum();
            expect(',');
            ws();
            int start = pos;
            while (pos < src.length() && Character.isDigit(src.charAt(pos))) pos++;
            if (start == pos) throw new IllegalArgumentException("round needs a number of places");
            int places = Integer.parseInt(src.substring(start, pos));
            expect(')');
            return v.setScale(places, RoundingMode.HALF_UP);
        }
        if (src.startsWith("sum(", pos)) {
            pos += 4;
            ws();
            String pattern = path();
            expect(')');
            Pattern p = Pattern.compile(Pattern.quote(pattern).replace("[*]", "\\E\\[\\d+]\\Q"));
            BigDecimal total = BigDecimal.ZERO;
            for (Map.Entry<String, String> leaf : leaves.entrySet()) {
                if (!p.matcher(leaf.getKey()).matches()) continue;
                total = total.add(number(leaf.getKey(), leaf.getValue()));
            }
            return total;
        }
        if (pos < src.length() && src.charAt(pos) == '/') {
            String path = path();
            if (!leaves.containsKey(path)) throw new IllegalArgumentException("No value at " + path);
            return number(path, leaves.get(path));
        }
        int start = pos;
        while (pos < src.length() && (Character.isDigit(src.charAt(pos)) || src.charAt(pos) == '.')) pos++;
        if (start == pos) throw new IllegalArgumentException("Expected a number or an address at position " + pos);
        return new BigDecimal(src.substring(start, pos));
    }

    private BigDecimal number(String path, String text) {
        BigDecimal v = Values.decimal(text);
        if (v == null) throw new IllegalArgumentException("The value at " + path + " is not a number");
        refs.add(path);
        return v;
    }

    /** Reads an address. A slash continues it only when a name or attribute follows; a star only inside brackets. */
    private String path() {
        int start = pos;
        while (pos < src.length()) {
            char c = src.charAt(pos);
            if (c == '/') {
                char next = pos + 1 < src.length() ? src.charAt(pos + 1) : ' ';
                if (!Character.isLetter(next) && next != '@') break;
            } else if (c == '*') {
                if (pos == 0 || src.charAt(pos - 1) != '[') break;
            } else if (!(Character.isLetterOrDigit(c) || c == ':' || c == '_' || c == '@' || c == '[' || c == ']')) {
                break;
            }
            pos++;
        }
        if (start == pos) throw new IllegalArgumentException("Expected an address at position " + pos);
        return src.substring(start, pos);
    }

    private void ws() {
        while (pos < src.length() && Character.isWhitespace(src.charAt(pos))) pos++;
    }

    private boolean eat(char c) {
        if (pos < src.length() && src.charAt(pos) == c) {
            pos++;
            return true;
        }
        return false;
    }

    private void expect(char c) {
        ws();
        if (!eat(c)) throw new IllegalArgumentException("Expected '" + c + "' at position " + pos);
    }
}
