package io.github.mislam09.settlement.matching;

import java.time.LocalDate;
import java.util.Collection;
import java.util.Comparator;
import java.util.List;
import java.util.Optional;
import java.util.function.Predicate;

/** What each source can be expected to know. A record without a counterpart is a problem only on dates that are covered. */
public record Coverage(List<Source> files) {

    /**
     * One file and one currency in it.
     *
     * @param payoutIds whether this is a file of entries that says which payout each is in
     */
    public record Source(RecordKind kind, String currency, DateRange dates, boolean payoutIds) {
    }

    Periods of(RecordKind kind, BusinessCalendar calendar) {
        return periods(file -> file.kind() == kind, calendar);
    }

    /** Each currency has a bank account and payouts of its own, and may have its own processor files. */
    Periods of(RecordKind kind, String currency, BusinessCalendar calendar) {
        return periods(file -> file.kind() == kind && file.currency().equals(currency), calendar);
    }

    /** How far the longest single file runs that lists the entries of this date and currency with their payout ids. */
    Optional<LocalDate> payoutIdsListedUntil(LocalDate date, String currency) {
        return files.stream().filter(file -> file.payoutIds() && file.currency().equals(currency) && file.dates().contains(date))
                .map(file -> file.dates().last()).max(Comparator.naturalOrder());
    }

    /** The processor tells of payouts in its report on them and in the entries. */
    Periods ofProcessor(String currency, BusinessCalendar calendar) {
        return periods(file -> (file.kind() == RecordKind.ENTRY || file.kind() == RecordKind.PAYOUT) && file.currency().equals(currency), calendar);
    }

    private Periods periods(Predicate<Source> relevant, BusinessCalendar calendar) {
        Collection<DateRange> dates = files.stream().filter(relevant).map(Source::dates).toList();
        return Periods.of(dates, calendar);
    }
}
