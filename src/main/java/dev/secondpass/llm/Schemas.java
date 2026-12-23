package dev.secondpass.llm;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

/** Small helpers for writing the strict answer shapes the model must fill. */
public final class Schemas {
    private Schemas() {}

    private static final ObjectMapper JSON = new ObjectMapper();

    public static ObjectNode string() { return JSON.createObjectNode().put("type", "string"); }

    public static ObjectNode nullable() {
        ObjectNode n = JSON.createObjectNode();
        n.putArray("type").add("string").add("null");
        return n;
    }

    public static ObjectNode oneOf(String... values) {
        ObjectNode n = string();
        ArrayNode e = n.putArray("enum");
        for (String v : values) e.add(v);
        return n;
    }

    public static ObjectNode array(ObjectNode items) {
        ObjectNode n = JSON.createObjectNode().put("type", "array");
        n.set("items", items);
        return n;
    }

    /** An object in which every listed field is required and nothing else is allowed. Pass name, schema, name, schema, ... */
    public static ObjectNode object(Object... fields) {
        ObjectNode n = JSON.createObjectNode().put("type", "object");
        ObjectNode props = n.putObject("properties");
        ArrayNode required = n.putArray("required");
        for (int i = 0; i < fields.length; i += 2) {
            props.set((String) fields[i], (ObjectNode) fields[i + 1]);
            required.add((String) fields[i]);
        }
        n.put("additionalProperties", false);
        return n;
    }
}
