package io.github.mislam09.settlement.imports;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Optional;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;

@Component
public class ImportQueries {

    private static final String IMPORTS = """
            select i.id, i.kind, coalesce(f.name, 'Standard') as format, i.filename, i.status, i.failure, i.charset, i.rows_new, i.rows_known,
                i.rows_completed, i.rows_conflicting, i.rows_rejected, i.uploaded_by, i.uploaded_at, i.finished_at
            from imports i left join file_formats f on f.id = i.format_id""";
    private static final int LISTED = 100;

    /**
     * @param added     rows not seen before
     * @param known     rows recorded earlier with the same contents
     * @param completed rows that filled a blank in a recorded row
     */
    public record ImportView(long id, ImportKind kind, String format, String filename, String status, String failure, String charset,
                             int added, int known, int completed, int conflicting, int rejected, String uploadedBy,
                             OffsetDateTime uploadedAt, OffsetDateTime finishedAt) {
    }

    public record NoteView(int line, String outcome, String message, String raw) {
    }

    private final JdbcClient jdbc;

    ImportQueries(JdbcClient jdbc) {
        this.jdbc = jdbc;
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
                rs.getInt("rows_completed"), rs.getInt("rows_conflicting"), rs.getInt("rows_rejected"), rs.getString("uploaded_by"),
                rs.getObject("uploaded_at", OffsetDateTime.class), rs.getObject("finished_at", OffsetDateTime.class));
    }
}
