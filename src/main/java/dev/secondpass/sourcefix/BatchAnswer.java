package dev.secondpass.sourcefix;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;
import dev.secondpass.tenant.Connector;

import java.util.List;
import java.util.Map;

/**
 * What the engine hands back for a batch: {@code batch_answer.json} as the contract defines it
 * ({@code batch_id}, {@code groups}, {@code field_map_patch}, {@code record_patches}, {@code usage}),
 * plus two sections of its own: {@code questions} for a person and {@code explain}, the replay evidence.
 */
@JsonInclude(JsonInclude.Include.NON_NULL)
public record BatchAnswer(
        @JsonProperty("batch_id") String batchId,
        List<Group> groups,
        @JsonProperty("field_map_patch") List<Connector.MapEntry> fieldMapPatch,
        @JsonProperty("record_patches") List<RecordPatch> recordPatches,
        Usage usage,
        List<Question> questions,
        List<GroupExplain> explain) {

    /** {@code kind} is mapping, source_record or unknown. {@code ref} is the field-map path, {@code type:key:field}, or free text. */
    public record Cause(String kind, String ref) {}

    public record Group(Cause cause, @JsonProperty("case_ids") List<String> caseIds) {}

    public record RecordPatch(String record, String field, String value) {}

    public record Usage(@JsonProperty("model_calls") int modelCalls, @JsonProperty("input_tokens") int inputTokens,
                        @JsonProperty("output_tokens") int outputTokens, @JsonProperty("cost_usd") double costUsd, double seconds) {}

    /** A choice the data could not settle. {@code options} are the competing entries (or values) and what each would write. */
    @JsonInclude(JsonInclude.Include.NON_EMPTY)
    public record Question(Cause cause, String question, List<Option> options) {}

    @JsonInclude(JsonInclude.Include.NON_EMPTY)
    public record Option(String from, String via, String value, @JsonProperty("would_write") Map<String, String> wouldWrite, String note) {}

    /** Why a group got the cause it got: the fingerprint, what was tried, and the replay counts. */
    @JsonInclude(JsonInclude.Include.NON_EMPTY)
    public record GroupExplain(
            Cause cause,
            int cases,
            Map<String, Integer> fingerprint,
            @JsonProperty("suspected_entry") Connector.MapEntry suspectedEntry,
            @JsonProperty("candidates_tried") int candidatesTried,
            @JsonProperty("eliminated_before_replay") Map<String, Integer> eliminatedBeforeReplay,
            List<Trial> replayed,
            String decision,
            List<String> notes,
            @JsonProperty("suspect_history") List<String> suspectHistory,
            /** Invoices that could not be read rule by rule and joined the group because its patch alone makes them pass. */
            int adopted) {}

    /** One candidate entry and what replay showed. -1 means the stage was not reached. */
    public record Trial(
            String from, String via, int cost,
            @JsonProperty("rejected_changed") int rejectedChanged,
            @JsonProperty("transform_failures") int transformFailures,
            @JsonProperty("history_covered") int historyCovered,
            @JsonProperty("history_changed") int historyChanged,
            @JsonProperty("history_witnesses") int historyWitnesses,
            @JsonProperty("sample_fixed") int sampleFixed,
            @JsonProperty("sample_size") int sampleSize,
            int fixed,
            @JsonProperty("now_pass") int nowPass,
            @JsonProperty("new_findings") int newFindings,
            String outcome) {}
}
