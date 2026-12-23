package io.github.mislam09.settlement.imports;

import io.github.mislam09.settlement.db.BulkCopy;
import io.github.mislam09.settlement.imports.ParsedFile.Note;
import io.github.mislam09.settlement.imports.ParsedFile.Outcome;
import io.github.mislam09.settlement.imports.ParsedFile.ParsedRow;
import io.github.mislam09.settlement.imports.RecordTable.Column;
import java.util.List;
import java.util.function.Function;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

/**
 * Puts parsed rows into their table by external id. The rows are first copied into a temporary table, so
 * that everything after that is a handful of set operations in the caller's transaction.
 */
@Component
class RecordLoader {

    /** @param changedAnything whether the ledger now differs */
    record Counts(int added, int known, int completed, int conflicting, boolean changedAnything) {
    }

    private final JdbcTemplate jdbc;
    private final BulkCopy bulk;

    RecordLoader(JdbcTemplate jdbc, BulkCopy bulk) {
        this.jdbc = jdbc;
        this.bulk = bulk;
    }

    /** @param notes receives one note for each row that conflicts or repeats an earlier row of the file */
    Counts load(long importId, RecordTable table, ParsedFile file, List<Note> notes) {
        Counts counts = apply(importId, table, file, notes);
        recordCoverage(importId, table);
        return counts;
    }

    /** Does the same without noting which dates the file covers. The rows may be a part of the file. */
    Counts apply(long importId, RecordTable table, ParsedFile file, List<Note> notes) {
        stage(table, file.rows());
        int added = insertNew(importId, table);
        classifyOthers(importId, table);
        int completed = fillBlanks(table);
        int conflicting = recordConflicts(importId, table, notes);
        noteRepeats(notes);
        boolean learned = false;
        if (table == RecordTable.ENTRIES) {
            createMentionedPayouts(importId);
            learned = noteWhetherPayoutsAreKnown(importId, file.payoutIds());
        }
        return new Counts(added, file.rows().size() - added - completed - conflicting, completed, conflicting,
                learned || added + completed + conflicting > 0);
    }

    /** Records only the payouts that these rows of a file of entries mention. */
    void applyMentionedPayouts(long importId, ParsedFile entries) {
        stage(RecordTable.ENTRIES, entries.rows());
        createMentionedPayouts(importId);
    }

    /** Once a file with a column for the payout id has listed an entry, a blank means that it was not paid out yet. */
    private boolean noteWhetherPayoutsAreKnown(long importId, boolean given) {
        return jdbc.update("update processor_entries e set payout_known = ? from staged s where s.external_id = e.external_id "
                + "and e.payout_known <> ? and (? or e.import_id = ?)", given, given, given, importId) > 0;
    }

    private void stage(RecordTable table, List<ParsedRow> rows) {
        jdbc.execute("drop table if exists pg_temp.staged");
        jdbc.execute("create temporary table staged (line_no integer, external_id text, outcome text, "
                + each(table, ", ", c -> c.name() + " " + c.type()) + ") on commit drop");
        bulk.copy("staged", "line_no, external_id, " + each(table, ", ", Column::name),
                rows.stream().map(row -> Stream.concat(Stream.of(row.line()), row.values().stream()).toList()));
        jdbc.execute("analyze staged");
    }

    /** A row that is known already still shows that the file covers its date. A file covers its dates for each currency in it. */
    private void recordCoverage(long importId, RecordTable table) {
        String date = table.first("date").orElseThrow();
        String first = "null";
        String last = "null";
        if (table.first("timestamptz").isPresent()) {
            String time = table.first("timestamptz").get();
            first = "case when count(*) = count(" + time + ") then min(" + time + ") end";
            last = first.replace("min(", "max(");
        }
        jdbc.update("insert into import_coverage (import_id, currency, first_on, last_on, first_at, last_at) "
                + "select ?, currency, first_on, last_on, first_at::timestamptz, last_at::timestamptz from (select distinct currency from staged) c, "
                + "(select min(" + date + ") as first_on, max(" + date + ") as last_on, " + first + " as first_at, " + last + " as last_at from staged) whole",
                importId);
    }

    /** Of several rows with one id, the first counts. The order by id keeps two imports from deadlocking. */
    private int insertNew(long importId, RecordTable table) {
        String columns = each(table, ", ", Column::name);
        return jdbc.update("insert into " + table.tableName() + " (external_id, " + columns + ", import_id, line_no) "
                + "select distinct on (external_id) external_id, " + columns + ", ?, line_no from staged "
                + "order by external_id, line_no on conflict (external_id) do nothing", importId);
    }

    /**
     * A value that was blank and is now given completes the record, for example when a payout id is assigned
     * after the first export. A value that was given and is now blank says nothing. Only two different values
     * are a conflict.
     */
    private void classifyOthers(long importId, RecordTable table) {
        jdbc.update("update staged s set outcome = case when " + each(table, " or ", c -> "s." + c.name() + " <> t." + c.name())
                + " then 'CONFLICT' when " + each(table, " or ", c -> "t." + c.name() + " is null and s." + c.name() + " is not null")
                + " then 'COMPLETED' when t.import_id = ? then 'REPEATED' else 'KNOWN' end from " + table.tableName() + " t "
                + "where t.external_id = s.external_id and (t.import_id <> ? or t.line_no <> s.line_no)", importId, importId);
    }

    /**
     * The first row of the file that completes a record wins. Later ones may fill what is still blank, and are a
     * conflict if they say something else. So the result is the same as if the first row had come in a file of its own.
     */
    private int fillBlanks(RecordTable table) {
        int completed = 0;
        int filled;
        do {
            filled = jdbc.update("with next as (select distinct on (external_id) * from staged where outcome = 'COMPLETED' order by external_id, line_no), "
                    + "applied as (update " + table.tableName() + " t set "
                    + each(table, ", ", c -> c.name() + " = coalesce(t." + c.name() + ", s." + c.name() + ")")
                    + " from next s where s.external_id = t.external_id) "
                    + "update staged s set outcome = 'APPLIED' from next where next.line_no = s.line_no");
            completed += filled;
            jdbc.update("update staged s set outcome = 'CONFLICT' from " + table.tableName() + " t where t.external_id = s.external_id "
                    + "and s.outcome = 'COMPLETED' and (" + each(table, " or ", c -> "s." + c.name() + " <> t." + c.name()) + ")");
        } while (filled > 0);
        return completed;
    }

    private int recordConflicts(long importId, RecordTable table, List<Note> notes) {
        String incoming = "jsonb_strip_nulls(jsonb_build_object("
                + each(table, ", ", c -> "'" + c.name() + "', s." + c.name()) + "))";
        jdbc.update("insert into record_conflicts (kind, external_id, import_id, line_no, incoming) "
                + "select distinct on (external_id, incoming) ?, external_id, ?, line_no, " + incoming + " as incoming from staged s "
                + "where outcome = 'CONFLICT' order by external_id, incoming, line_no "
                + "on conflict (kind, external_id, md5(incoming::text)) do update set decision = null, import_id = excluded.import_id, "
                + "line_no = excluded.line_no where record_conflicts.decision = 'REPLACED'", table.kind().name(), importId);
        String differing = "concat_ws(', ', " + each(table, ", ", c -> "case when s." + c.name() + " <> t." + c.name()
                + " then '" + c.label() + "' end") + ")";
        List<Note> conflicts = jdbc.query("select s.line_no, s.external_id, " + differing + " from staged s join "
                + table.tableName() + " t using (external_id) where s.outcome = 'CONFLICT' order by s.line_no",
                (rs, i) -> new Note(rs.getInt(1), Outcome.CONFLICT, "Id " + rs.getString(2)
                        + " is already recorded with a different " + rs.getString(3), null));
        notes.addAll(conflicts);
        return conflicts.size();
    }

    private void noteRepeats(List<Note> notes) {
        notes.addAll(jdbc.query("select line_no, external_id from staged where outcome = 'REPEATED' order by line_no",
                (rs, i) -> new Note(rs.getInt(1), Outcome.REPEATED, "Id " + rs.getString(2)
                        + " appears earlier in this file with the same contents", null)));
    }

    /** Reads the recorded entries, since a conflicting row may name a payout that nothing belongs to. */
    private void createMentionedPayouts(long importId) {
        jdbc.update("insert into payouts (external_id, currency, import_id, line_no) "
                + "select distinct on (e.payout_ref) e.payout_ref, e.currency, ?, s.line_no "
                + "from staged s join processor_entries e using (external_id) where e.payout_ref is not null and s.payout_ref is not null "
                + "order by e.payout_ref, s.line_no on conflict (external_id) do nothing", importId);
    }

    private static String each(RecordTable table, String separator, Function<Column, String> sql) {
        return table.columns().stream().map(sql).collect(Collectors.joining(separator));
    }
}
