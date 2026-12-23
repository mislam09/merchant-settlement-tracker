package io.github.mislam09.settlement.matching;

import io.github.mislam09.settlement.money.Money;
import java.time.Instant;
import java.time.LocalDate;

/**
 * One line of the processor's own ledger. Gross and net are signed from the merchant's side, so a refund
 * is negative. The fee is positive when the merchant pays it. {@code payoutRef} is null until the
 * processor has put the entry into a payout.
 *
 * @param payoutKnown false if the processor's files do not say which payout an entry is in, so that a missing
 *                    {@code payoutRef} means nothing
 */
public record Entry(long id, String entryId, EntryType type, String orderRef, String parentRef, Money gross,
                    Money fee, Money net, LocalDate date, Instant at, String payoutRef, boolean payoutKnown) {

    public RecordRef ref() {
        return new RecordRef(RecordKind.ENTRY, id);
    }

    public String currency() {
        return net.currency();
    }
}
