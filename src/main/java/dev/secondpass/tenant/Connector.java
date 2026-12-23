package dev.secondpass.tenant;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonProperty;

import java.util.List;
import java.util.Map;

/** What a tenant's systems expose: record types, document types, trust order and the field map. */
@JsonIgnoreProperties(ignoreUnknown = true)
public record Connector(
        String tenant,
        @JsonProperty("record_types") Map<String, RecordType> recordTypes,
        @JsonProperty("document_types") Map<String, DocumentType> documentTypes,
        @JsonProperty("authority_order") List<String> authorityOrder,
        @JsonProperty("invoice_key") InvoiceKey invoiceKey,
        Map<String, Map<String, String>> lookups,
        @JsonProperty("field_map") List<MapEntry> fieldMap) {

    @JsonIgnoreProperties(ignoreUnknown = true)
    public record RecordType(String key, String authority, Map<String, String> links) {}

    @JsonIgnoreProperties(ignoreUnknown = true)
    public record DocumentType(String authority) {}

    @JsonIgnoreProperties(ignoreUnknown = true)
    public record InvoiceKey(String path, String record, String field) {}

    /** One field-map entry: which source field feeds which invoice value, through which transform. */
    @JsonIgnoreProperties(ignoreUnknown = true)
    public record MapEntry(String path, String from, String via) {}

    /** Position in the tenant's trust order, 0 = most trusted. Unknown names are least trusted. */
    public int rank(String authority) {
        int i = authorityOrder == null ? -1 : authorityOrder.indexOf(authority);
        return i < 0 ? Integer.MAX_VALUE : i;
    }

    public String recordAuthority(String type) {
        RecordType t = recordTypes.get(type);
        return t == null ? null : t.authority();
    }

    public String documentAuthority(String type) {
        DocumentType t = documentTypes == null ? null : documentTypes.get(type);
        return t == null ? null : t.authority();
    }
}
