package io.github.mislam09.settlement.jobs;

import io.github.mislam09.settlement.TrackerProperties;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

/**
 * A job table. A claim is committed at once so that others can see it, and then the work runs in a second
 * transaction that keeps the job's row locked. A worker that dies loses that lock with its connection, and
 * the job is free again when the lease runs out. A worker that is merely slow keeps the lock, so nobody
 * takes its job however long it needs.
 */
@Component
public class JobQueue {

    private static final String RECONCILE_KEY = "reconcile";

    private final JdbcClient jdbc;
    private final TrackerProperties properties;

    JobQueue(JdbcClient jdbc, TrackerProperties properties) {
        this.jdbc = jdbc;
        this.properties = properties;
    }

    public void requestImport(long importId) {
        enqueue(JobType.IMPORT, importId, "import:" + importId);
    }

    public void requestRemoval(long importId) {
        enqueue(JobType.REMOVE_IMPORT, importId, "remove:" + importId);
    }

    /**
     * The whole ledger is one unit of work, because a deposit in the first days of a month settles a payout
     * from the month before. Requests that arrive while one is waiting are merged into it.
     */
    public void requestReconciliation() {
        enqueue(JobType.RECONCILE, null, RECONCILE_KEY);
    }

    /**
     * On conflict the waiting job is updated rather than left alone, because the update locks it. No worker
     * can then start it before the caller's data is committed, and so it cannot miss that data.
     */
    private void enqueue(JobType type, Long subjectId, String exclusiveKey) {
        jdbc.sql("""
                        insert into jobs (type, subject_id, exclusive_key) values (?, ?, ?)
                        on conflict (exclusive_key) where status = 'QUEUED'
                        do update set run_at = least(jobs.run_at, excluded.run_at)""")
                .params(type.name(), subjectId, exclusiveKey).update();
    }

    /** Takes the next job that is due, or one whose worker let the lease run out. */
    @Transactional
    public Optional<Job> claim() {
        return jdbc.sql("""
                        update jobs set status = 'RUNNING', attempts = attempts + 1, lease_token = :token,
                            lease_until = clock_timestamp() + make_interval(secs => :lease)
                        where id = (
                            select id from jobs due
                            where status = 'QUEUED' and run_at <= clock_timestamp()
                                and not exists (select from jobs r where r.exclusive_key = due.exclusive_key and r.status = 'RUNNING')
                              or status = 'RUNNING' and lease_until < clock_timestamp()
                            order by run_at, id
                            for update skip locked
                            limit 1)
                        returning id, type, subject_id, attempts, max_attempts, lease_token""")
                .param("token", UUID.randomUUID())
                .param("lease", properties.lease().toMillis() / 1000.0)
                .query((rs, i) -> new Job(rs.getLong("id"), JobType.valueOf(rs.getString("type")),
                        rs.getObject("subject_id", Long.class), rs.getInt("attempts"), rs.getInt("max_attempts"),
                        rs.getObject("lease_token", UUID.class)))
                .optional();
    }

    /** Locks the job for the current transaction. False means that another worker has taken it over. */
    boolean holdLease(Job job) {
        return jdbc.sql("select 1 from jobs where id = ? and lease_token = ? and status = 'RUNNING' for update")
                .params(job.id(), job.leaseToken()).query(Integer.class).optional().isPresent();
    }

    void complete(Job job) {
        jdbc.sql("""
                        update jobs set status = 'DONE', lease_token = null, lease_until = null, last_error = null,
                            finished_at = clock_timestamp()
                        where id = ?""").param(job.id()).update();
    }

    /**
     * Puts the job back with a growing delay, or ends it after the last attempt. If an identical job is
     * already waiting, that one does the work and this one ends.
     *
     * @return whether the job has ended for good
     */
    @Transactional
    boolean retryOrFail(Job job, String error) {
        return jdbc.sql("""
                        update jobs set
                            status = case when attempts >= max_attempts or exists (
                                select from jobs q where q.exclusive_key = jobs.exclusive_key and q.status = 'QUEUED')
                                then 'FAILED' else 'QUEUED' end,
                            run_at = clock_timestamp() + make_interval(secs => power(2, least(attempts, 8))),
                            lease_token = null, lease_until = null, last_error = :error, finished_at = clock_timestamp()
                        where id = :id and lease_token = :token
                        returning status = 'FAILED' and attempts >= max_attempts""")
                .param("error", error).param("id", job.id()).param("token", job.leaseToken())
                .query(Boolean.class).optional().orElse(false);
    }
}
