package io.github.mislam09.settlement.matching;

import java.time.Duration;
import java.util.Set;

/**
 * @param bankDescriptors words that mark a bank line as coming from the processor; when empty, every credit counts
 * @param offlineTenders  tenders the processor never sees, such as cash
 * @param settlementDays  business days a deposit may take after the payout
 * @param payoutDays      business days an entry may wait before the processor pays it out
 * @param saleWindow      how far apart the shop's and the processor's clocks may be for one sale
 */
public record Rules(Set<String> bankDescriptors, Set<String> offlineTenders, int settlementDays, int payoutDays,
                    Duration saleWindow, BusinessCalendar calendar) {
}
