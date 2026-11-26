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
