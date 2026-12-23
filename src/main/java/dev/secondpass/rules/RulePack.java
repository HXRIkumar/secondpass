package dev.secondpass.rules;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;

import java.util.List;
import java.util.Map;

/**
 * One published version of one jurisdiction's official rules.
 * The files themselves are downloaded by scripts/fetch-rules.sh and never committed.
 */
@JsonIgnoreProperties(ignoreUnknown = true)
public record RulePack(
        String id,
        String version,
        String jurisdiction,
        String title,
        String mandatoryFrom,
        String source,
        String sha256,
        String root,
        Map<String, List<String>> docTypes,
        Map<String, String> examples,
        Map<String, List<String>> sources,
        ReleaseNotes releaseNotes,
        String xsd) {

    /** Where the publisher's own list of changes for this version is, as plain text. */
    @JsonIgnoreProperties(ignoreUnknown = true)
    public record ReleaseNotes(String pdf, String text, String sectionStart, String sectionEnd) {}

    public String key() {
        return id + "@" + version;
    }
}
