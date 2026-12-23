package io.github.mislam09.settlement.matching;

import java.util.Collection;
import java.util.List;
import java.util.function.Predicate;

/** What each source can be expected to know. A record without a counterpart is a problem only on dates that are covered. */
public record Coverage(List<Source> files) {

    /** One file and one currency in it. */
    public record Source(RecordKind kind, String currency, DateRange dates) {
    }

    Periods of(RecordKind kind, BusinessCalendar calendar) {
        return periods(file -> file.kind() == kind, calendar);
    }

    /** Each currency is a bank account of its own, with its own statements. */
    Periods ofBank(String currency, BusinessCalendar calendar) {
        return periods(file -> file.kind() == RecordKind.BANK_LINE && file.currency().equals(currency), calendar);
    }

    /** The processor tells of payouts in its report on them and in the entries. */
    Periods ofProcessor(BusinessCalendar calendar) {
        return periods(file -> file.kind() == RecordKind.ENTRY || file.kind() == RecordKind.PAYOUT, calendar);
    }

    private Periods periods(Predicate<Source> relevant, BusinessCalendar calendar) {
        Collection<DateRange> dates = files.stream().filter(relevant).map(Source::dates).toList();
        return Periods.of(dates, calendar);
    }
}
