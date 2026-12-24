package io.github.mislam09.settlement.imports;

import io.github.mislam09.settlement.db.LedgerLock;
import io.github.mislam09.settlement.imports.ParsedFile.ParsedRow;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

/**
 * Takes an import back as if the file had never been sent. The records it touched are deleted and then read again
 * from the other files that contain them, in the order in which those were imported.
 */
@Component
public class ImportRemoval {

    private final JdbcTemplate jdbc;
    private final LedgerLock lock;
    private final StoredFiles files;
    private final RecordLoader loader;
    private final ConflictStore conflicts;

    ImportRemoval(JdbcTemplate jdbc, LedgerLock lock, StoredFiles files, RecordLoader loader, ConflictStore conflicts) {
        this.jdbc = jdbc;
        this.lock = lock;
        this.files = files;
        this.loader = loader;
        this.conflicts = conflicts;
    }

    public void takeBack(long importId) {
        lock.own();
        RecordTable table = RecordTable.of(ImportKind.valueOf(jdbc.queryForObject("select kind from imports where id = ?", String.class, importId)));
        jdbc.execute("create temporary table touched (external_id text primary key, id bigint not null) on commit drop");
        jdbc.execute("create temporary table decided (external_id text, incoming jsonb, id bigint, decision text) on commit drop");
        jdbc.execute("create temporary table mentioned (external_id text primary key) on commit drop");
        int removed = takeBack(importId, table);
        if (table == RecordTable.ENTRIES) {
            takeBack(importId, RecordTable.PAYOUTS);
        }
        jdbc.update("delete from import_coverage where import_id = ?", importId);
        jdbc.update("delete from import_notes where import_id = ?", importId);
        jdbc.update("update imports set status = 'REMOVED', removed_at = clock_timestamp(), rows_removed = ?, content = '' where id = ?",
                removed, importId);
    }

    /** @return how many records no other file contains */
    private int takeBack(long importId, RecordTable table) {
        collectTouched(importId, table);
        String ofTouched = " where external_id in (select external_id from touched)";
        // If a version from this file was in use, the ones it had replaced were set aside with it and not by choice.
        jdbc.update("insert into decided select external_id, incoming, id, case when not (decision = 'REPLACED' and exists (select from record_conflicts used "
                + "where used.kind = c.kind and used.external_id = c.external_id and used.import_id = ? and used.decision = 'REPLACED' and used.id > c.id)) "
                + "then decision end from record_conflicts c" + ofTouched + " and kind = ?", importId, table.kind().name());
        noteMentionedPayouts(table);
        jdbc.update("delete from record_conflicts" + ofTouched + " and kind = ?", table.kind().name());
        jdbc.update("delete from " + table.tableName() + ofTouched);

        Set<String> touched = new HashSet<>(jdbc.queryForList("select external_id from touched", String.class));
        // A payout is recorded as soon as any file mentions it, which may have been a file of entries.
        Set<String> mentioning = table != RecordTable.PAYOUTS ? Set.of() : new HashSet<>(jdbc.queryForList(
                "select external_id from processor_entries where payout_ref in (select external_id from touched)", String.class));
        for (Other other : others(importId, table, !mentioning.isEmpty())) {
            ParsedFile file = files.parseAgain(other.id()).only(other.table() == table ? touched : mentioning);
            if (file.rows().isEmpty()) {
                continue;
            }
            if (other.table() == table) {
                loader.apply(other.id(), table, file, new ArrayList<>());
            } else {
                loader.applyMentionedPayouts(other.id(), file);
            }
            restoreIds(table.tableName(), "");
            restoreIds("record_conflicts", " and t.kind = '" + table.kind() + "' and t.incoming = o.incoming");
            repeatDecisions(other.id());
        }
        noteMentionedPayouts(table);
        return touched.size() - jdbc.queryForObject("select count(*) from " + table.tableName() + ofTouched, Integer.class);
    }

    /** The first entry that mentions a payout sets its currency, so payouts depend on the entries that change now. */
    private void noteMentionedPayouts(RecordTable table) {
        if (table == RecordTable.ENTRIES) {
            jdbc.update("insert into mentioned select distinct payout_ref from processor_entries where payout_ref is not null "
                    + "and external_id in (select external_id from touched) on conflict do nothing");
        }
    }

    private record Other(long id, RecordTable table) {
    }

    private List<Other> others(long importId, RecordTable table, boolean withEntries) {
        return jdbc.query("select id, kind from imports where (kind = ? or ? and kind = ?) and id <> ? and status in ('DONE', 'REMOVING') "
                + "order by finished_at, id", (rs, i) -> new Other(rs.getLong("id"), RecordTable.of(ImportKind.valueOf(rs.getString("kind")))),
                table.kind().name(), withEntries, RecordTable.ENTRIES.kind().name(), importId);
    }

    /**
     * An import touches the records it was the first to bring and those it disagreed with. If it also filled blanks,
     * any of its rows may have done so. If it has payout ids, every entry in it counts as listed with them.
     */
    private void collectTouched(long importId, RecordTable table) {
        jdbc.execute("truncate touched, decided");
        jdbc.update("insert into touched select external_id, id from " + table.tableName() + " where import_id = ? or external_id in "
                + "(select external_id from record_conflicts where kind = ? and import_id = ?)"
                + (table == RecordTable.PAYOUTS ? " or external_id in (select external_id from mentioned)" : ""), importId, table.kind().name(), importId);
        boolean anyRow = jdbc.queryForObject("select (rows_completed > 0 or kind = 'PROCESSOR' and not without_payout_ids) and kind = ? "
                + "from imports where id = ?", Boolean.class, table.kind().name(), importId);
        if (anyRow) {
            List<Object[]> ids = files.parseAgain(importId).rows().stream().map(ParsedRow::externalId).distinct().map(id -> new Object[]{id}).toList();
            jdbc.batchUpdate("insert into touched select external_id, id from " + table.tableName() + " where external_id = ? on conflict do nothing", ids);
        }
    }

    private void restoreIds(String table, String condition) {
        String old = table.equals("record_conflicts") ? "decided" : "touched";
        jdbc.update("update " + table + " t set id = o.id from " + old + " o where o.external_id = t.external_id and t.id <> o.id" + condition);
    }

    private void repeatDecisions(long importId) {
        record Decision(long conflict, String decision) {
        }
        for (Decision made : jdbc.query("select c.id, d.decision from record_conflicts c join decided d on d.id = c.id "
                + "where c.import_id = ? and c.decision is null and d.decision is not null order by c.id",
                (rs, i) -> new Decision(rs.getLong(1), rs.getString(2)), importId)) {
            if (made.decision().equals("KEPT")) {
                conflicts.keepRecorded(made.conflict());
            } else {
                conflicts.useIncoming(made.conflict());
            }
        }
    }
}
