package io.github.mislam09.settlement.jobs;

import org.springframework.transaction.annotation.Isolation;

/** Does the work of one job type inside the transaction that also marks the job as done. */
public interface JobHandler {

    JobType type();

    Isolation isolation();

    void run(Long subjectId);

    /** Called once when the last attempt has failed. */
    void gaveUp(Long subjectId, String error);
}
