package io.github.mislam09.settlement.imports;

import io.github.mislam09.settlement.matching.RecordKind;
import java.util.List;
import java.util.Optional;

/**
 * The columns an import can fill. The loader, the comparison with recorded rows and the wording of a
 * conflict all follow this list. The first column of a row is always the external id.
 */
enum RecordTable {
    SALES(ImportKind.SALES, RecordKind.SALE, new Column("sold_on", "date", "date"), new Column("sold_at", "timestamptz", "time"),
            new Column("amount_minor", "bigint", "amount"), new Column("currency", "text", "currency"),
            new Column("tender", "text", "tender"), new Column("payment_ref", "text", "charge id")),
    ENTRIES(ImportKind.PROCESSOR, RecordKind.ENTRY, new Column("type", "text", "type"), new Column("order_ref", "text", "order number"),
            new Column("parent_ref", "text", "original charge"), new Column("gross_minor", "bigint", "gross"),
            new Column("fee_minor", "bigint", "fee"), new Column("net_minor", "bigint", "net"),
            new Column("currency", "text", "currency"), new Column("occurred_on", "date", "date"),
            new Column("occurred_at", "timestamptz", "time"), new Column("payout_ref", "text", "payout id")),
    PAYOUTS(ImportKind.PAYOUTS, RecordKind.PAYOUT, new Column("amount_minor", "bigint", "amount"), new Column("currency", "text", "currency"),
            new Column("initiated_on", "date", "date"), new Column("bank_ref", "text", "bank reference")),
    BANK_LINES(ImportKind.BANK, RecordKind.BANK_LINE, new Column("booked_on", "date", "date"), new Column("amount_minor", "bigint", "amount"),
            new Column("currency", "text", "currency"), new Column("description", "text", "description"),
            new Column("reference", "text", "reference"));

    record Column(String name, String type, String label) {

        boolean isMoney() {
            return type.equals("bigint");
        }
    }

    private final ImportKind kind;
    private final RecordKind recordKind;
    private final List<Column> columns;

    RecordTable(ImportKind kind, RecordKind recordKind, Column... columns) {
        this.kind = kind;
        this.recordKind = recordKind;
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

    RecordKind recordKind() {
        return recordKind;
    }

    String tableName() {
        return kind.table();
    }

    List<Column> columns() {
        return columns;
    }

    /** The name of the first column of this type. */
    Optional<String> first(String type) {
        return columns.stream().filter(column -> column.type().equals(type)).map(Column::name).findFirst();
    }
}
