package io.github.mislam09.settlement.matching;

import java.time.LocalDate;
import java.util.Optional;
import java.util.stream.Stream;

/** The dates an imported source covers, judged by its first and last record. */
record DateRange(LocalDate first, LocalDate last) {

    static final DateRange ALWAYS = new DateRange(LocalDate.MIN, LocalDate.MAX);

    boolean contains(LocalDate date) {
        return !date.isBefore(first) && !date.isAfter(last);
    }

    static Optional<DateRange> of(Stream<LocalDate> dates) {
        return dates.map(date -> new DateRange(date, date)).reduce((a, b) -> new DateRange(
                a.first.isBefore(b.first) ? a.first : b.first, a.last.isAfter(b.last) ? a.last : b.last));
    }
}
