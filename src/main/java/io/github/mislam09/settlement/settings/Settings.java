package io.github.mislam09.settlement.settings;

import io.github.mislam09.settlement.matching.BusinessCalendar;
import io.github.mislam09.settlement.matching.Rules;
import java.time.Duration;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.stream.Collectors;

/** @param businessZone decides on which date a sale or charge falls */
public record Settings(ZoneId businessZone, int settlementDays, int payoutDays, int saleWindowMinutes,
                       List<String> bankDescriptors, List<String> offlineTenders, List<LocalDate> holidays) {

    public Rules toRules() {
        return new Rules(Set.copyOf(bankDescriptors),
                offlineTenders.stream().map(tender -> tender.toLowerCase(Locale.ROOT)).collect(Collectors.toSet()),
                settlementDays, payoutDays, Duration.ofMinutes(saleWindowMinutes),
                new BusinessCalendar(Set.copyOf(holidays)));
    }
}
