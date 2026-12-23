package io.github.mislam09.settlement.matching;

public enum EntryType {
    CHARGE, REFUND, CHARGEBACK, CHARGEBACK_REVERSAL, FEE, ADJUSTMENT;

    /** Money going back to the customer. */
    public boolean isReturn() {
        return this == REFUND || this == CHARGEBACK;
    }
}
