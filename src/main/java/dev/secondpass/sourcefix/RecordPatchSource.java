package dev.secondpass.sourcefix;

import java.util.List;
import java.util.Optional;

/**
 * EXTENSION POINT (not implemented here). A per-invoice corrector that reads attached documents could later
 * offer the correct value for a broken master record. The engine still replays whatever is offered and
 * keeps it only when every invoice of the group then clears the finding.
 */
public interface RecordPatchSource {

    /** One master record that the group's failing value comes from. */
    record SourceRecordCause(String recordType, String key, String field, String currentValue, List<String> caseIds) {}

    /** A replacement value for {@code cause.field}, or empty when this source has no proof. */
    Optional<String> propose(SourceRecordCause cause);
}
