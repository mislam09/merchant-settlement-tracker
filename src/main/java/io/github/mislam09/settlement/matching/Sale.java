package io.github.mislam09.settlement.matching;

import io.github.mislam09.settlement.money.Money;
import java.time.Instant;
import java.time.LocalDate;

/** A sale in the shop or point of sale. {@code at} is null when the export only has dates. */
public record Sale(long id, String orderId, LocalDate date, Instant at, Money amount, String tender,
                   String paymentRef) {

    public RecordRef ref() {
        return new RecordRef(RecordKind.SALE, id);
    }
}
