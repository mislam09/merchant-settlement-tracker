package io.github.mislam09.settlement.imports;

import java.util.List;

/**
 * The columns an import can fill. The loader, the comparison with recorded rows and the wording of a
 * conflict all follow this list. The first column of a row is always the external id.
 */
enum RecordTable {
    SALES(ImportKind.SALES, new Column("sold_on", "date", "date"), new Column("sold_at", "timestamptz", "time"),
            new Column("amount_minor", "bigint", "amount"), new Column("currency", "text", "currency"),
            new Column("tender", "text", "tender"), new Column("payment_ref", "text", "charge id")),
    ENTRIES(ImportKind.PROCESSOR, new Column("type", "text", "type"), new Column("order_ref", "text", "order number"),
            new Column("parent_ref", "text", "original charge"), new Column("gross_minor", "bigint", "gross"),
            new Column("fee_minor", "bigint", "fee"), new Column("net_minor", "bigint", "net"),
            new Column("currency", "text", "currency"), new Column("occurred_on", "date", "date"),
            new Column("occurred_at", "timestamptz", "time"), new Column("payout_ref", "text", "payout id")),
    PAYOUTS(ImportKind.PAYOUTS, new Column("amount_minor", "bigint", "amount"), new Column("currency", "text", "currency"),
            new Column("initiated_on", "date", "date"), new Column("bank_ref", "text", "bank reference")),
    BANK_LINES(ImportKind.BANK, new Column("booked_on", "date", "date"), new Column("amount_minor", "bigint", "amount"),
            new Column("currency", "text", "currency"), new Column("description", "text", "description"),
            new Column("reference", "text", "reference"));

    record Column(String name, String type, String label) {

        boolean isMoney() {
            return type.equals("bigint");
        }
    }

    private final ImportKind kind;
    private final List<Column> columns;

    RecordTable(ImportKind kind, Column... columns) {
        this.kind = kind;
        this.columns = List.of(columns);
    }

    static RecordTable of(ImportKind kind) {
        for (RecordTable table : values()) {
            if (table.kind == kind) {
                return table;
            }
        }
        throw new IllegalArgumentException("No table for " + kind);
    }

    ImportKind kind() {
        return kind;
    }

    String tableName() {
        return kind.table();
    }

    List<Column> columns() {
        return columns;
    }
}
