package io.github.mislam09.settlement.matching;

/** Why records were put together, strongest evidence first. */
public enum MatchRule {
    MANUAL("Linked by hand"),
    REFERENCE("Same reference"),
    PARTIAL_REFERENCE("Shortened reference and equal amount"),
    AMOUNT_IN_WINDOW("Equal amount in the expected window"),
    COMBINATION("Only combination that adds up"),
    PARTIAL_REFERENCE_ONLY("Shortened reference, different amount"),
    NOTHING_DUE("Nothing to deposit"),
    UNMATCHED("No counterpart");

    private final String label;

    MatchRule(String label) {
        this.label = label;
    }

    public String label() {
        return label;
    }
}
