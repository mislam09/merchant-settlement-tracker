package io.github.mislam09.settlement.matching;

/** Two records a person has said do not belong together. */
public record Separation(RecordRef first, RecordRef second) {

    public Separation {
        if (first.compareTo(second) > 0) {
            RecordRef swap = first;
            first = second;
            second = swap;
        }
    }
}
