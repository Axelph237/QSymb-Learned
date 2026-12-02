//AI_CLAUDE: Claude Code wrote this file. The project's DECISIONS.md records which design choices were mine.
import com.google.gson.annotations.SerializedName;

public enum AttemptOutcome {
    @SerializedName("skipped_gates") SKIPPED_GATES,
    @SerializedName("no_match") NO_MATCH,
    @SerializedName("accepted") ACCEPTED,
    @SerializedName("rejected") REJECTED;

    public boolean matched() {
        return this == ACCEPTED || this == REJECTED;
    }
}
