package io.github.mislam09.settlement.matching;

import java.time.DayOfWeek;
import java.time.LocalDate;
import java.util.Set;

/** Banks move money on weekdays that are not holidays. */
public record BusinessCalendar(Set<LocalDate> holidays) {

    public BusinessCalendar {
        holidays = Set.copyOf(holidays);
    }

    public boolean isBusinessDay(LocalDate date) {
        return date.getDayOfWeek() != DayOfWeek.SATURDAY && date.getDayOfWeek() != DayOfWeek.SUNDAY
                && !holidays.contains(date);
    }

    /** The date {@code days} business days after {@code date}. Zero days returns the date itself. */
    public LocalDate plus(LocalDate date, int days) {
        LocalDate result = date;
        for (int counted = 0; counted < days; ) {
            result = result.plusDays(1);
            if (isBusinessDay(result)) {
                counted++;
            }
        }
        return result;
    }
}
