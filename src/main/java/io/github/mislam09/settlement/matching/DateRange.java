package io.github.mislam09.settlement.matching;

import java.time.LocalDate;

/** Both ends are included. */
public record DateRange(LocalDate first, LocalDate last) {

    static final DateRange ALWAYS = new DateRange(LocalDate.MIN, LocalDate.MAX);

    boolean contains(LocalDate date) {
        return !date.isBefore(first) && !date.isAfter(last);
    }

    boolean overlaps(DateRange other) {
        return !other.last.isBefore(first) && !other.first.isAfter(last);
    }

    @Override
    public String toString() {
        return first.equals(last) ? first.toString() : first + " to " + last;
    }
}
