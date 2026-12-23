package io.github.mislam09.settlement.reconciliation;

import io.github.mislam09.settlement.jobs.JobHandler;
import io.github.mislam09.settlement.jobs.JobType;
import io.github.mislam09.settlement.matching.Outcome;
import io.github.mislam09.settlement.matching.Reconciler;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Isolation;

@Component
class ReconciliationJob implements JobHandler {

    private static final Logger log = LoggerFactory.getLogger(ReconciliationJob.class);

    private final LedgerReader reader;
    private final OutcomeWriter writer;
    private final JdbcClient jdbc;

    ReconciliationJob(LedgerReader reader, OutcomeWriter writer, JdbcClient jdbc) {
        this.reader = reader;
        this.writer = writer;
        this.jdbc = jdbc;
    }

    @Override
    public JobType type() {
        return JobType.RECONCILE;
    }

    @Override
    public Isolation isolation() {
        // One snapshot for the whole run. If a person decides on a discrepancy that this run also changes,
        // the database refuses the run's write and the job is tried again on the new state.
        return Isolation.REPEATABLE_READ;
    }

    @Override
    public void run(Long subjectId) {
        Instant started = Instant.now();
        Outcome outcome = Reconciler.reconcile(reader.read());
        OutcomeWriter.Changes changes = writer.write(outcome);
        jdbc.sql("""
                        insert into reconciliation_runs (started_at, groups_total, groups_changed, discrepancies_open, discrepancies_changed)
                        values (?, ?, ?, (select count(*) from discrepancies where status = 'OPEN'), ?)""")
                .params(OffsetDateTime.ofInstant(started, ZoneOffset.UTC), outcome.groups().size(), changes.groups(),
                        changes.discrepancies()).update();
        log.info("Reconciled {} groups, {} changed", outcome.groups().size(), changes.groups());
    }

    @Override
    public void gaveUp(Long subjectId, String error) {
        log.error("Reconciliation gave up: {}", error);
    }
}
