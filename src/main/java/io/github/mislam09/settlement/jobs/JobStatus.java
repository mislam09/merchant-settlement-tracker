package io.github.mislam09.settlement.jobs;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;

/** What the pages say about background work. */
@Component
public class JobStatus {

    /**
     * @param imports        imports that wait or run
     * @param removals       imports that wait to be removed
     * @param reconciling    whether a reconciliation waits or runs
     * @param reconcileError why the last reconciliation gave up, or null
     */
    public record Status(int imports, int removals, boolean reconciling, String reconcileError) {

        public boolean busy() {
            return imports > 0 || removals > 0 || reconciling;
        }

        public String message() {
            if (imports > 0) {
                return imports == 1 ? "Importing a file" : "Importing " + imports + " files";
            }
            return removals > 0 ? "Removing an import" : "Reconciling";
        }
    }

    private final JdbcClient jdbc;

    JobStatus(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    public Status now() {
        return jdbc.sql("""
                        select count(*) filter (where type = 'IMPORT') as imports,
                            count(*) filter (where type = 'REMOVE_IMPORT') as removals, count(*) filter (where type = 'RECONCILE') > 0 as reconciling,
                            (select last_error from (select status, last_error from jobs where type = 'RECONCILE' order by id desc limit 1) j
                             where j.status = 'FAILED') as error
                        from jobs where status in ('QUEUED', 'RUNNING')""")
                .query((rs, i) -> new Status(rs.getInt("imports"), rs.getInt("removals"), rs.getBoolean("reconciling"), rs.getString("error"))).single();
    }
}
