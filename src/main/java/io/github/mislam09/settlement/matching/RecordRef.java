package io.github.mislam09.settlement.matching;

import java.util.Comparator;

public record RecordRef(RecordKind kind, long id) implements Comparable<RecordRef> {

    private static final Comparator<RecordRef> ORDER =
            Comparator.comparing(RecordRef::kind).thenComparingLong(RecordRef::id);

    @Override
    public int compareTo(RecordRef other) {
        return ORDER.compare(this, other);
    }

    @Override
    public String toString() {
        return kind + ":" + id;
    }
}
