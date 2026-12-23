package dev.secondpass.proof;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;

/** One proposed change to an invoice: set, add or remove one value, with the reason it is allowed. */
@JsonIgnoreProperties(ignoreUnknown = true)
public record Op(String op, String path, String value, Proof proof) {
    public static Op set(String path, String value, Proof proof) { return new Op("set", path, value, proof); }
    public static Op add(String path, String value, Proof proof) { return new Op("add", path, value, proof); }
    public static Op remove(String path, Proof proof) { return new Op("remove", path, null, proof); }
}
