package io.github.mislam09.settlement.matching;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.List;
import java.util.Optional;
import java.util.stream.Collectors;

/** The dates that the files of one source cover together, in order and without overlaps. */
public final class Periods {

    private static final int LISTED = 3;

    private final List<DateRange> ranges;

    private Periods(List<DateRange> ranges) {
        this.ranges = ranges;
    }

    /**
     * Two files join only if no business day lies between them. A file does not say why it has no row on a day, so
     * nobody can tell a quiet week from a file that was forgotten.
     */
    public static Periods of(Collection<DateRange> files, BusinessCalendar calendar) {
        List<DateRange> joined = new ArrayList<>();
        for (DateRange next : files.stream().sorted(Comparator.comparing(DateRange::first)).toList()) {
            DateRange last = joined.isEmpty() ? null : joined.getLast();
            if (last == null || next.first().isAfter(calendar.plus(last.last(), 1))) {
                joined.add(next);
            } else if (next.last().isAfter(last.last())) {
                joined.set(joined.size() - 1, new DateRange(last.first(), next.last()));
            }
        }
        return new Periods(List.copyOf(joined));
    }

    public List<DateRange> ranges() {
        return ranges;
    }

    /** What lies between the ranges. */
    public List<DateRange> gaps() {
        List<DateRange> gaps = new ArrayList<>();
        for (int i = 1; i < ranges.size(); i++) {
            gaps.add(new DateRange(ranges.get(i - 1).last().plusDays(1), ranges.get(i).first().minusDays(1)));
        }
        return gaps;
    }

    boolean isEmpty() {
        return ranges.isEmpty();
    }

    Optional<DateRange> around(LocalDate date) {
        return ranges.stream().filter(range -> range.contains(date)).findFirst();
    }

    boolean cover(DateRange dates) {
        return ranges.stream().anyMatch(range -> range.contains(dates.first()) && range.contains(dates.last()));
    }

    boolean overlap(DateRange dates) {
        return ranges.stream().anyMatch(dates::overlaps);
    }

    /**
     * The range that covers everything from {@code first} to {@code last} and goes on after that. A file may have been
     * written before its last day was over, so that day proves nothing yet.
     */
    Optional<DateRange> beyond(LocalDate first, LocalDate last) {
        return around(first).filter(range -> last.isBefore(range.last()));
    }

    @Override
    public String toString() {
        String listed = ranges.stream().limit(LISTED).map(DateRange::toString).collect(Collectors.joining(" and "));
        return ranges.size() <= LISTED ? listed : listed + " and " + (ranges.size() - LISTED) + " more periods";
    }
}
