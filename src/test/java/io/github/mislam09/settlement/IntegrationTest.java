package io.github.mislam09.settlement;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.mislam09.settlement.imports.ImportQueries;
import io.github.mislam09.settlement.imports.ImportQueries.ImportView;
import io.github.mislam09.settlement.imports.ImportService;
import io.github.mislam09.settlement.jobs.JobQueue;
import io.github.mislam09.settlement.jobs.JobWorker;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.postgresql.PostgreSQLContainer;

/** The whole application against a real PostgreSQL. No worker thread runs, so each test decides when jobs do. */
@SpringBootTest
@AutoConfigureMockMvc
public abstract class IntegrationTest {

    protected static final Path SAMPLES = Path.of("samples");

    @ServiceConnection
    static final PostgreSQLContainer POSTGRES = new PostgreSQLContainer("postgres:17-alpine");

    static {
        POSTGRES.start();
    }

    @Autowired
    protected JdbcTemplate jdbc;
    @Autowired
    protected ImportService imports;
    @Autowired
    protected ImportQueries importQueries;
    @Autowired
    protected JobQueue jobs;
    @Autowired
    protected JobWorker worker;

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry registry) {
        registry.add("tracker.workers", () -> 0);
        registry.add("tracker.password", () -> "test-only");
    }

    @BeforeEach
    protected void emptyTheDatabase() {
        jdbc.execute("""
                truncate jobs, imports, import_notes, import_coverage, sales, processor_entries, payouts, bank_lines, record_conflicts, file_formats,
                    reconciliation_runs, manual_links, manual_link_records, separations, match_groups, match_members, discrepancies,
                    discrepancy_records, discrepancy_effects, review_events""");
        // Test classes share the database and run in any order, so every setting has to start from what the migrations set.
        jdbc.execute("create table if not exists migrated_settings as table settings");
        jdbc.execute("truncate settings");
        jdbc.update("insert into settings select * from migrated_settings");
        jdbc.update("update settings set bank_descriptors = '{EXAMPLEPAY}', offline_tenders = '{cash}'");
    }

    /** Stores a file and runs all jobs that follow from it. */
    protected ImportView importFile(String filename, String content) {
        return importFile(filename, content.getBytes(StandardCharsets.UTF_8), null);
    }

    protected ImportView importFile(String filename, byte[] content, Long format) {
        long id = imports.accept(filename, content, format, "pat").importId();
        runJobs();
        return importQueries.find(id).orElseThrow();
    }

    protected ImportView importSample(String path) throws IOException {
        return importFile(Path.of(path).getFileName().toString(), Files.readAllBytes(SAMPLES.resolve(path)), null);
    }

    protected void runJobs() {
        while (worker.runNext()) {
            assertThat(jdbc.queryForList("select last_error from jobs where last_error is not null", String.class)).isEmpty();
        }
    }

    protected int count(String table) {
        return jdbc.queryForObject("select count(*) from " + table, Integer.class);
    }

    protected List<String> openTypes() {
        return jdbc.queryForList("select type from discrepancies where status = 'OPEN' order by type", String.class);
    }

    protected long openDiscrepancy(String type) {
        return jdbc.queryForObject("select id from discrepancies where status = 'OPEN' and type = ?", Long.class, type);
    }
}
