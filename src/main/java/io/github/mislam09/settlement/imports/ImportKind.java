package io.github.mislam09.settlement.imports;

import static io.github.mislam09.settlement.imports.Field.*;

import java.util.List;
import java.util.stream.Stream;

/** The four exports a merchant has: what was sold, what the processor did, what it paid out, what the bank received. */
public enum ImportKind {
    SALES("Sales", "sales", List.of(ORDER_ID, SOLD_AT, AMOUNT), List.of(CURRENCY, TENDER, PAYMENT_ID)),
    PROCESSOR("Processor entries", "processor_entries", List.of(ENTRY_ID, TYPE, CREATED_AT, GROSS),
            List.of(FEE, NET, CURRENCY, ORDER_REF, PARENT_ID, PAYOUT_ID)),
    PAYOUTS("Payouts", "payouts", List.of(PAYOUT_ID, PAYOUT_DATE, AMOUNT), List.of(CURRENCY, BANK_REFERENCE)),
    BANK("Bank statement", "bank_lines", List.of(BOOKED_ON), List.of(AMOUNT, CREDIT, DEBIT, CURRENCY, DESCRIPTION, REFERENCE, LINE_ID));

    private final String label;
    private final String table;
    private final List<Field> required;
    private final List<Field> optional;

    ImportKind(String label, String table, List<Field> required, List<Field> optional) {
        this.label = label;
        this.table = table;
        this.required = required;
        this.optional = optional;
    }

    public String label() {
        return label;
    }

    String table() {
        return table;
    }

    public List<Field> required() {
        return required;
    }

    public List<Field> fields() {
        return Stream.concat(required.stream(), optional.stream()).toList();
    }
}
