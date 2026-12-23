package io.github.mislam09.settlement.matching;

import io.github.mislam09.settlement.money.Money;
import java.time.LocalDate;

public record BankLine(long id, LocalDate date, Money amount, String description, String reference) {

    public RecordRef ref() {
        return new RecordRef(RecordKind.BANK_LINE, id);
    }
}
