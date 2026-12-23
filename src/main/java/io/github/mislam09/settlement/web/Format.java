package io.github.mislam09.settlement.web;

import io.github.mislam09.settlement.matching.DateRange;
import io.github.mislam09.settlement.money.Money;
import io.github.mislam09.settlement.settings.SettingsStore;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.YearMonth;
import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.Locale;
import java.util.stream.Collectors;
import org.springframework.stereotype.Component;

/** Turns values into text for the templates. */
@Component("format")
public class Format {

    private static final DateTimeFormatter DAY = DateTimeFormatter.ofPattern("EEE d MMM yyyy", Locale.ENGLISH);
    private static final DateTimeFormatter DATE = DateTimeFormatter.ofPattern("d MMM yyyy", Locale.ENGLISH);
    private static final DateTimeFormatter MOMENT = DateTimeFormatter.ofPattern("d MMM yyyy, HH:mm", Locale.ENGLISH);
    private static final DateTimeFormatter CLOCK = DateTimeFormatter.ofPattern("HH:mm:ss", Locale.ENGLISH);
    private static final DateTimeFormatter MONTH = DateTimeFormatter.ofPattern("MMMM yyyy", Locale.ENGLISH);

    private final SettingsStore settings;

    Format(SettingsStore settings) {
        this.settings = settings;
    }

    public String money(Money money) {
        return money == null ? "none" : amount(money) + " " + money.currency();
    }

    /** Without the currency, for columns that name it once. */
    public String amount(Money money) {
        return money.format().replace('-', '\u2212');
    }

    /** With an explicit plus or minus. */
    public String signed(Money money) {
        return (money.minor() > 0 ? "+" : "") + money(money);
    }

    public String day(LocalDate date) {
        return DAY.format(date);
    }

    public String dates(List<DateRange> ranges) {
        return ranges.stream().map(range -> range.first().equals(range.last()) ? DATE.format(range.first())
                : DATE.format(range.first()) + " to " + DATE.format(range.last())).collect(Collectors.joining(", "));
    }

    public String clock(LocalDateTime time) {
        return CLOCK.format(time);
    }

    public String month(YearMonth month) {
        return MONTH.format(month);
    }

    public String moment(OffsetDateTime time) {
        return MOMENT.format(time.atZoneSameInstant(settings.get().businessZone()));
    }

    public String count(long number, String singular) {
        String formatted = String.format(Locale.ROOT, "%,d", number);
        return formatted + " " + (number == 1 ? singular : singular + (singular.endsWith("h") ? "es" : "s"));
    }
}
