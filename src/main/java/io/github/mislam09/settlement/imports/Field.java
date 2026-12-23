package io.github.mislam09.settlement.imports;

import java.util.List;

/** A value the importer looks for, and the column names it recognises without being told. */
public enum Field {
    ORDER_ID("Order number", "order_id", "order", "order_number", "order_no", "receipt_number"),
    SOLD_AT("Sale date and time", "sold_at", "created_at", "date", "order_date", "paid_at"),
    TENDER("Tender", "tender", "payment_method", "payment_type"),
    PAYMENT_ID("Processor's charge id", "payment_id", "charge_id", "payment_reference"),

    ENTRY_ID("Entry id", "entry_id", "id", "transaction_id", "balance_transaction_id"),
    TYPE("Entry type", "type", "transaction_type", "reporting_category"),
    CREATED_AT("Entry date and time", "created_at", "created", "date", "processed_at"),
    GROSS("Gross amount", "gross", "gross_amount", "amount"),
    FEE("Fee", "fee", "fees", "fee_amount"),
    NET("Net amount", "net", "net_amount"),
    ORDER_REF("Order number", "order_id", "order", "order_number", "merchant_reference"),
    PARENT_ID("Original charge id", "charge_id", "original_charge_id", "parent_id", "source_id"),
    PAYOUT_ID("Payout id", "payout_id", "payout", "settlement_id", "batch_id", "transfer_id"),

    PAYOUT_DATE("Payout date", "initiated_on", "payout_date", "date", "settlement_date", "created_at"),
    BANK_REFERENCE("Reference sent to the bank", "bank_reference", "trace_id", "statement_descriptor"),

    BOOKED_ON("Booking date", "booked_on", "booking_date", "date", "posting_date", "transaction_date", "posted_date"),
    CREDIT("Money in", "credit", "money_in", "deposit", "deposits", "credit_amount"),
    DEBIT("Money out", "debit", "money_out", "withdrawal", "withdrawals", "debit_amount"),
    DESCRIPTION("Description", "description", "details", "memo", "narrative", "payee"),
    REFERENCE("Reference", "reference", "bank_reference", "ref", "customer_reference"),
    LINE_ID("Bank's line id", "line_id", "fitid", "bank_transaction_id", "transaction_id"),

    AMOUNT("Amount", "amount", "total", "order_total", "payout_amount", "net_amount"),
    CURRENCY("Currency", "currency", "currency_code", "ccy");

    private final String label;
    private final List<String> knownNames;

    Field(String label, String... knownNames) {
        this.label = label;
        this.knownNames = List.of(knownNames);
    }

    public String label() {
        return label;
    }

    /** The first name is the one used in the documentation and the samples. */
    public List<String> knownNames() {
        return knownNames;
    }
}
