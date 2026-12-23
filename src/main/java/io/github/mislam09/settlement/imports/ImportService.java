package io.github.mislam09.settlement.imports;

import io.github.mislam09.settlement.Sha256;
import io.github.mislam09.settlement.imports.ParsedFile.Note;
import io.github.mislam09.settlement.jobs.JobHandler;
import io.github.mislam09.settlement.jobs.JobQueue;
import io.github.mislam09.settlement.jobs.JobType;
import io.github.mislam09.settlement.settings.Settings;
import io.github.mislam09.settlement.settings.SettingsStore;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

/** Accepts files, and imports them later in a job. Each file is imported completely or not at all. */
@Service
public class ImportService implements JobHandler {

    /** @param repeated the same bytes had already been imported as this import */
    public record Receipt(long importId, boolean repeated) {
    }

    /** What an import needs to know about its file. */
    private record StoredFile(ImportKind kind, Long formatId, byte[] content) {
    }

    /** Enough to find out what is wrong with a file without storing a copy of it line by line. */
    private static final int NOTES_PER_OUTCOME = 1_000;

    private final JdbcClient jdbc;
    private final JdbcTemplate template;
    private final JobQueue jobs;
    private final FileFormatStore formats;
    private final SettingsStore settings;
    private final RecordLoader loader;

    ImportService(JdbcClient jdbc, JdbcTemplate template, JobQueue jobs, FileFormatStore formats, SettingsStore settings,
                  RecordLoader loader) {
        this.jdbc = jdbc;
        this.template = template;
        this.jobs = jobs;
        this.formats = formats;
        this.settings = settings;
        this.loader = loader;
    }

    /**
     * Stores the file and queues its import.
     *
     * @param formatId null to use the built-in format of the kind that the column names suggest
     * @throws IllegalArgumentException with a message for the user if the kind cannot be told
     */
    @Transactional
    public Receipt accept(String filename, byte[] content, Long formatId, String user) {
        ImportKind kind = formatId != null ? formats.get(formatId).kind()
                : FileParser.detectKind(content).orElseThrow(() -> new IllegalArgumentException(filename
                        + " does not have the columns of a known file type. Check the header row, or describe the file under File formats."));
        String sha256 = Sha256.hex(content);
        Optional<Long> created = jdbc.sql("""
                        insert into imports (kind, format_id, filename, sha256, content, uploaded_by) values (?, ?, ?, ?, ?, ?)
                        on conflict do nothing returning id""")
                .params(kind.name(), formatId, FileParser.shorten(filename), sha256, content, user)
                .query(Long.class).optional();
        if (created.isPresent()) {
            jobs.requestImport(created.get());
            return new Receipt(created.get(), false);
        }
        long earlier = jdbc.sql("""
                        select id from imports where kind = ? and sha256 = ? and coalesce(format_id, 0) = coalesce(?::bigint, 0)
                            and status <> 'FAILED'""")
                .params(kind.name(), sha256, formatId).query(Long.class).single();
        return new Receipt(earlier, true);
    }

    @Override
    public JobType type() {
        return JobType.IMPORT;
    }

    @Override
    public Isolation isolation() {
        // Rows inserted by another import that commits first must become visible to the comparison step.
        return Isolation.READ_COMMITTED;
    }

    @Override
    public void run(Long importId) {
        StoredFile file = jdbc.sql("select kind, format_id, content from imports where id = ?").param(importId)
                .query((rs, i) -> new StoredFile(ImportKind.valueOf(rs.getString("kind")),
                        rs.getObject("format_id", Long.class), rs.getBytes("content"))).single();
        FileFormat format = file.formatId() == null ? FileFormat.standard(file.kind()) : formats.get(file.formatId());
        Settings current = settings.get();
        ParsedFile parsed;
        try {
            parsed = FileParser.parse(file.content(), format.orCurrency(current.defaultCurrency()), current.businessZone());
        } catch (FileProblem problem) {
            markFailed(importId, problem.getMessage());
            return;
        }
        List<Note> notes = new ArrayList<>(parsed.notes());
        long rejected = parsed.notes().stream().filter(note -> note.outcome() == ParsedFile.Outcome.REJECTED).count();
        RecordLoader.Counts counts = loader.load(importId, RecordTable.of(file.kind()), parsed, notes);
        store(importId, notes);
        jdbc.sql("""
                        update imports set status = 'DONE', charset = ?, rows_new = ?, rows_known = ?, rows_completed = ?,
                            rows_conflicting = ?, rows_rejected = ?, ignored_columns = ?, without_payout_ids = ?, finished_at = clock_timestamp()
                        where id = ?""")
                .params(parsed.charset(), counts.added(), counts.known(), counts.completed(), counts.conflicting(),
                        rejected, parsed.ignoredColumns().toArray(String[]::new), file.kind() == ImportKind.PROCESSOR && !parsed.payoutIds(),
                        importId).update();
        if (counts.changedAnything()) {
            jobs.requestReconciliation();
        }
    }

    @Override
    public void gaveUp(Long importId, String error) {
        markFailed(importId, "The import failed several times. The last error was: " + error);
    }

    private void markFailed(long importId, String reason) {
        jdbc.sql("update imports set status = 'FAILED', failure = ?, finished_at = clock_timestamp() where id = ?")
                .params(reason, importId).update();
    }

    private void store(long importId, List<Note> notes) {
        List<Note> kept = new ArrayList<>();
        for (ParsedFile.Outcome outcome : ParsedFile.Outcome.values()) {
            notes.stream().filter(note -> note.outcome() == outcome).limit(NOTES_PER_OUTCOME).forEach(kept::add);
        }
        template.batchUpdate("insert into import_notes (import_id, line_no, outcome, message, raw) values (?, ?, ?, ?, ?)",
                kept, 500, (statement, note) -> {
                    statement.setLong(1, importId);
                    statement.setInt(2, note.line());
                    statement.setString(3, note.outcome().name());
                    statement.setString(4, note.message());
                    statement.setString(5, note.raw());
                });
    }
}
