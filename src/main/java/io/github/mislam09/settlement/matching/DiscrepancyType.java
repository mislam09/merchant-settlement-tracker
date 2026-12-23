package io.github.mislam09.settlement.matching;

public enum DiscrepancyType {
    SALE_NOT_CHARGED(Leg.SALES, "Sale never charged", "Missing"),
    CHARGE_WITHOUT_SALE(Leg.SALES, "Charge without a sale", "Missing"),
    PARTIAL_PAYMENT(Leg.SALES, "Charged less than the sale", "Partial"),
    OVERCHARGED(Leg.SALES, "Charged more than the sale", "Inconsistent"),
    DUPLICATE_CHARGE(Leg.SALES, "Customer charged twice", "Duplicate"),
    OVER_REFUNDED(Leg.SALES, "Returned more than was charged", "Inconsistent"),
    RETURN_WITHOUT_CHARGE(Leg.SALES, "Refund without a charge", "Missing"),
    ENTRY_INCONSISTENT(Leg.SALES, "Gross, fee and net disagree", "Inconsistent"),
    AMBIGUOUS_CHARGE(Leg.SALES, "Several charges could fit", "Ambiguous"),

    MISSING_DEPOSIT(Leg.SETTLEMENT, "Payout never reached the bank", "Missing"),
    UNEXPECTED_DEPOSIT(Leg.SETTLEMENT, "Bank line without a payout", "Missing"),
    SHORT_DEPOSIT(Leg.SETTLEMENT, "Deposit smaller than the payout", "Partial"),
    OVER_DEPOSIT(Leg.SETTLEMENT, "Deposit larger than the payout", "Inconsistent"),
    DUPLICATE_DEPOSIT(Leg.SETTLEMENT, "Payout deposited twice", "Duplicate"),
    DEPOSIT_TIMING(Leg.SETTLEMENT, "Deposit outside the usual days", "Inconsistent"),
    PAYOUT_COMPOSITION(Leg.SETTLEMENT, "Payout differs from its entries", "Inconsistent"),
    NOT_PAID_OUT(Leg.SETTLEMENT, "Processor has not paid out", "Missing"),
    AMBIGUOUS_DEPOSIT(Leg.SETTLEMENT, "Several deposits could fit", "Ambiguous"),

    CURRENCY_MISMATCH(null, "Same reference, different currency", "Inconsistent"),
    CONFLICTING_RECORD(null, "Same id, different contents", "Inconsistent");

    private final Leg leg;
    private final String title;
    private final String family;

    DiscrepancyType(Leg leg, String title, String family) {
        this.leg = leg;
        this.title = title;
        this.family = family;
    }

    /** Null for problems that can occur on either leg. */
    public Leg leg() {
        return leg;
    }

    public String title() {
        return title;
    }

    /** Missing, Duplicate, Partial, Inconsistent or Ambiguous. */
    public String family() {
        return family;
    }
}
