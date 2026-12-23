package io.github.mislam09.settlement.imports;

import io.github.mislam09.settlement.matching.BusinessCalendar;
import io.github.mislam09.settlement.matching.Coverage.Source;
import io.github.mislam09.settlement.matching.DateRange;
import io.github.mislam09.settlement.matching.Periods;
import io.github.mislam09.settlement.settings.SettingsStore;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;

@Component
public class ImportQueries {

    private static final String IMPORTS = """
            select i.id, i.kind, coalesce(f.name, 'Standard') as format, i.filename, i.status, i.failure, i.charset, i.rows_new, i.rows_known,
                i.rows_completed, i.rows_conflicting, i.rows_rejected, i.ignored_columns, i.without_payout_ids, i.uploaded_by, i.uploaded_at,
                i.removed_by, i.removed_at, i.rows_removed
            from imports i left join file_formats f on f.id = i.format_id""";
    private static final int LISTED = 100;

    /**
     * @param added     rows not seen before
     * @param known     rows recorded earlier with the same contents
     * @param completed rows that filled a blank in a recorded row
     * @param removed   records that went when the import was removed
     * @param ignoredColumns columns of the file that were not used
     */
    public record ImportView(long id, ImportKind kind, String format, String filename, String status, String failure, String charset,
                             int added, int known, int completed, int conflicting, int rejected, List<String> ignoredColumns,
                             boolean withoutPayoutIds, String uploadedBy,
                             OffsetDateTime uploadedAt, String removedBy, OffsetDateTime removedAt, int removed) {
    }

    /** @param gaps dates between the periods, for which a file seems to be missing */
    public record CoveredDates(String source, List<DateRange> periods, List<DateRange> gaps) {
    }

    public record NoteView(int line, String outcome, String message, String raw) {
    }

    private final JdbcClient jdbc;
    private final CoverageStore coverage;
    private final SettingsStore settings;

    ImportQueries(JdbcClient jdbc, CoverageStore coverage, SettingsStore settings) {
        this.jdbc = jdbc;
        this.coverage = coverage;
        this.settings = settings;
    }

    /** What the files of each source cover together. Every currency on a bank statement is an account of its own. */
    public List<CoveredDates> coveredDates() {
        BusinessCalendar calendar = settings.get().toRules().calendar();
        Map<String, List<DateRange>> bySource = new LinkedHashMap<>();
        List<Source> files = coverage.read().files();
        for (ImportKind kind : ImportKind.values()) {
            files.stream().filter(file -> file.kind() == RecordTable.of(kind).recordKind())
                    .sorted(Comparator.comparing(Source::currency))
                    .forEach(file -> bySource.computeIfAbsent(kind.label() + (kind == ImportKind.BANK ? ", " + file.currency() : ""),
                            source -> new ArrayList<>()).add(file.dates()));
        }
        return bySource.entrySet().stream().map(source -> {
            Periods periods = Periods.of(source.getValue(), calendar);
            return new CoveredDates(source.getKey(), periods.ranges(), periods.gaps());
        }).toList();
    }

    public List<ImportView> latest() {
        return jdbc.sql(IMPORTS + " order by i.id desc limit " + LISTED).query(ImportQueries::view).list();
    }

    public Optional<ImportView> find(long id) {
        return jdbc.sql(IMPORTS + " where i.id = ?").param(id).query(ImportQueries::view).optional();
    }

    public List<NoteView> notes(long importId) {
        return jdbc.sql("select * from import_notes where import_id = ? order by line_no").param(importId)
                .query((rs, i) -> new NoteView(rs.getInt("line_no"), rs.getString("outcome"), rs.getString("message"), rs.getString("raw")))
                .list();
    }

    private static ImportView view(ResultSet rs, int row) throws SQLException {
        return new ImportView(rs.getLong("id"), ImportKind.valueOf(rs.getString("kind")), rs.getString("format"), rs.getString("filename"),
                rs.getString("status"), rs.getString("failure"), rs.getString("charset"), rs.getInt("rows_new"), rs.getInt("rows_known"),
                rs.getInt("rows_completed"), rs.getInt("rows_conflicting"), rs.getInt("rows_rejected"),
                List.of((String[]) rs.getArray("ignored_columns").getArray()), rs.getBoolean("without_payout_ids"), rs.getString("uploaded_by"),
                rs.getObject("uploaded_at", OffsetDateTime.class), rs.getString("removed_by"),
                rs.getObject("removed_at", OffsetDateTime.class), rs.getInt("rows_removed"));
    }
}
