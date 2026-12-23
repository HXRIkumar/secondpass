package dev.secondpass.store;

import com.fasterxml.jackson.databind.JsonNode;

/** One row of a tenant's event log, exactly as stored. {@code at} is an ISO-8601 UTC instant. */
public record Event(long seq, String at, String kind, String caseId, JsonNode body, String prevHash, String hash) {}
