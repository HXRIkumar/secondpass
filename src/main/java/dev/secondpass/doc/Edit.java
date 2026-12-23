package dev.secondpass.doc;

/** One change to one place in a document. */
public record Edit(Op op, String path, String value) {
    public enum Op { SET, ADD, REMOVE, DUPLICATE }

    public static Edit set(String path, String value) { return new Edit(Op.SET, path, value); }
    public static Edit add(String path, String value) { return new Edit(Op.ADD, path, value); }
    public static Edit remove(String path) { return new Edit(Op.REMOVE, path, null); }
    public static Edit duplicate(String path) { return new Edit(Op.DUPLICATE, path, null); }

    public void applyTo(InvoiceDoc doc, InvoiceDoc.ChildOrder order) {
        switch (op) {
            case SET -> doc.set(path, value);
            case ADD -> doc.add(path, value, order);
            case REMOVE -> doc.remove(path);
            case DUPLICATE -> doc.duplicate(path);
        }
    }

    @Override
    public String toString() {
        return switch (op) {
            case SET -> "set " + path + " = \"" + value + "\"";
            case ADD -> "add " + path + " = \"" + value + "\"";
            case REMOVE -> "remove " + path;
            case DUPLICATE -> "repeat " + path;
        };
    }
}
