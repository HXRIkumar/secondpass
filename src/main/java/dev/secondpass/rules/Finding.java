package dev.secondpass.rules;

/** One failed official rule, exactly as the official stylesheet reported it. */
public record Finding(String ruleId, String flag, String location, String text, String test) {
    public boolean fatal() {
        return "fatal".equals(flag);
    }
}
