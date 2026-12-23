package io.github.mislam09.settlement.imports;

import io.github.mislam09.settlement.imports.RecordTable.Column;
import io.github.mislam09.settlement.matching.RecordConflict;
import io.github.mislam09.settlement.matching.RecordKind;
import io.github.mislam09.settlement.matching.RecordRef;
import io.github.mislam09.settlement.money.Money;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.LocalDate;
import java.util.List;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/** Second versions of known records, kept until a person says which version is right. */
@Component
public class ConflictStore {

    private final JdbcTemplate jdbc;
    private final ObjectMapper json;

    ConflictStore(JdbcTemplate jdbc, ObjectMapper json) {
        this.jdbc = jdbc;
        this.json = json;
    }

    /** Conflicts in which the recorded version is still in use, whether or not a person has confirmed it. */
    public List<RecordConflict> withRecordedVersionInUse() {
        return Stream.of(RecordTable.values()).flatMap(table -> jdbc.query("""
                        select c.id, c.external_id, c.line_no, i.filename, c.incoming, r.id as record_id, to_jsonb(r) as recorded
                        from record_conflicts c join imports i on i.id = c.import_id join %s r on r.external_id = c.external_id
                        where c.kind = ? and c.decision is distinct from 'REPLACED' order by c.id""".formatted(table.tableName()),
                (rs, i) -> describe(table, rs), table.kind().name()).stream()).toList();
    }

    public void keepRecorded(long conflictId) {
        jdbc.update("update record_conflicts set decision = 'KEPT' where id = ?", conflictId);
    }

    /**
     * Overwrites the recorded values with the incoming ones. Values that the new version leaves blank stay. Earlier
     * conflicts over the same record compared versions that no longer matter, so they end too.
     */
    public void useIncoming(long conflictId) {
        String kind = jdbc.queryForObject("select kind from record_conflicts where id = ?", String.class, conflictId);
        jdbc.update("update record_conflicts c set decision = 'REPLACED' from record_conflicts used where used.id = ? "
                + "and c.kind = used.kind and c.external_id = used.external_id and c.id <= used.id", conflictId);
        RecordTable table = RecordTable.of(ImportKind.valueOf(kind));
        String assignments = table.columns().stream().map(c -> c.name() + " = coalesce(n." + c.name() + ", r." + c.name() + ")")
                .collect(Collectors.joining(", "));
        jdbc.update("update " + table.tableName() + " r set " + assignments + " from record_conflicts c, "
                + "jsonb_populate_record(null::" + table.tableName() + ", c.incoming) n "
                + "where c.id = ? and r.external_id = c.external_id", conflictId);
        if (table == RecordTable.ENTRIES) {
            jdbc.update("""
                    insert into payouts (external_id, currency, import_id, line_no)
                    select e.payout_ref, e.currency, c.import_id, c.line_no from record_conflicts c join processor_entries e using (external_id)
                    where c.id = ? and e.payout_ref is not null on conflict (external_id) do nothing""", conflictId);
        }
    }

    private RecordConflict describe(RecordTable table, ResultSet rs) throws SQLException {
        JsonNode recorded = json.readTree(rs.getString("recorded"));
        JsonNode incoming = json.readTree(rs.getString("incoming"));
        List<Column> changed = table.columns().stream().filter(c -> incoming.has(c.name()) && !recorded.get(c.name()).isNull()
                && !incoming.get(c.name()).equals(recorded.get(c.name()))).toList();
        String changes = changed.stream().map(c -> c.label() + " was " + text(c, recorded) + " and is now " + text(c, incoming))
                .collect(Collectors.joining("; "));
        Column amount = changed.stream().filter(Column::isMoney).findFirst().orElse(null);
        String dateColumn = table.columns().stream().filter(c -> c.type().equals("date")).findFirst().orElseThrow().name();
        JsonNode date = recorded.get(dateColumn).isNull() ? incoming.get(dateColumn) : recorded.get(dateColumn);
        RecordKind kind = switch (table) {
            case SALES -> RecordKind.SALE;
            case ENTRIES -> RecordKind.ENTRY;
            case PAYOUTS -> RecordKind.PAYOUT;
            case BANK_LINES -> RecordKind.BANK_LINE;
        };
        return new RecordConflict(rs.getLong("id"), new RecordRef(kind, rs.getLong("record_id")), rs.getString("external_id"),
                rs.getString("filename"), rs.getInt("line_no"), changes,
                amount == null ? null : money(amount, recorded), amount == null ? null : money(amount, incoming),
                LocalDate.parse(date.asString()));
    }

    private static String text(Column column, JsonNode row) {
        return column.isMoney() ? money(column, row).toString() : row.get(column.name()).asString();
    }

    private static Money money(Column column, JsonNode row) {
        return new Money(row.get(column.name()).asLong(), row.get("currency").asString());
    }
}
