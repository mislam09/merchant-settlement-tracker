package io.github.mislam09.settlement.matching;

import io.github.mislam09.settlement.money.Money;
import java.time.LocalDate;

/**
 * A batch the processor sent to the bank. {@code amount} and {@code date} are null when only the entries
 * mention the payout and no payout report has been imported.
 */
public record Payout(long id, String payoutId, String currency, Money amount, LocalDate date, String bankRef) {

    public RecordRef ref() {
        return new RecordRef(RecordKind.PAYOUT, id);
    }
}
