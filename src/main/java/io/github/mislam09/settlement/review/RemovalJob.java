package io.github.mislam09.settlement.review;

import io.github.mislam09.settlement.imports.ImportRemoval;
import io.github.mislam09.settlement.jobs.JobHandler;
import io.github.mislam09.settlement.jobs.JobQueue;
import io.github.mislam09.settlement.jobs.JobType;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

/** Removes an import together with the decisions that no longer have records to stand on. */
@Component
public class RemovalJob implements JobHandler {

    private final JdbcClient jdbc;
    private final JobQueue jobs;
    private final ImportRemoval removal;
    private final ReviewService review;

    RemovalJob(JdbcClient jdbc, JobQueue jobs, ImportRemoval removal, ReviewService review) {
        this.jdbc = jdbc;
        this.jobs = jobs;
        this.removal = removal;
        this.review = review;
    }

    @Transactional
    public void request(long importId, String user) {
        int found = jdbc.sql("update imports set status = 'REMOVING', failure = null, removed_by = ? where id = ? and status = 'DONE'")
                .params(user, importId).update();
        if (found == 0) {
            throw new ReviewException("Only an import that is complete can be removed.");
        }
        jobs.requestRemoval(importId);
    }

    @Override
    public JobType type() {
        return JobType.REMOVE_IMPORT;
    }

    @Override
    public Isolation isolation() {
        // What was committed while this job waited for the lock must be visible.
        return Isolation.READ_COMMITTED;
    }

    @Override
    public void run(Long importId) {
        removal.takeBack(importId);
        review.endDecisionsWithoutRecords(jdbc.sql("select removed_by from imports where id = ?").param(importId).query(String.class).single());
        jobs.requestReconciliation();
    }

    @Override
    public void gaveUp(Long importId, String error) {
        jdbc.sql("update imports set status = 'DONE', removed_by = null, failure = ? where id = ?")
                .params("The import could not be removed. The last error was: " + error, importId).update();
    }
}
