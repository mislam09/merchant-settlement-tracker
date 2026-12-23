package io.github.mislam09.settlement.jobs;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.mislam09.settlement.IntegrationTest;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.transaction.support.TransactionTemplate;

class JobQueueTest extends IntegrationTest {

    @Autowired
    private TransactionTemplate transaction;

    @Test
    void aCrashedWorkersJobIsTakenOverAndTheOldClaimIsWorthless() {
        long importId = imports.accept("a.csv", "order_id,sold_at,amount,currency\n1,2026-12-01,5.00,USD\n".getBytes(StandardCharsets.UTF_8),
                null, "pat").importId();
        Job crashed = jobs.claim().orElseThrow();
        assertThat(jobs.claim()).as("the lease protects the job").isEmpty();

        expireLeases();
        Job recovered = jobs.claim().orElseThrow();
        assertThat(recovered.id()).isEqualTo(crashed.id());
        assertThat(recovered.attempts()).isEqualTo(2);

        worker.run(crashed);
        assertThat(count("sales")).as("the first worker wakes up too late").isZero();
        worker.run(recovered);
        assertThat(count("sales")).isEqualTo(1);
        assertThat(importQueries.find(importId).orElseThrow().status()).isEqualTo("DONE");
    }

    @Test
    void aSlowWorkerKeepsItsJobEvenPastTheLease() {
        jobs.requestReconciliation();
        Job slow = jobs.claim().orElseThrow();
        expireLeases();
        transaction.executeWithoutResult(status -> {
            assertThat(jobs.holdLease(slow)).isTrue();
            assertThat(inAnotherThread(() -> jobs.claim().isPresent())).as("the row lock outlives the lease").isFalse();
        });
        assertThat(jobs.claim()).as("without the lock the expired lease counts").isPresent();
    }

    @Test
    void onlyOneReconciliationRunsAtATime() {
        jobs.requestReconciliation();
        Job first = jobs.claim().orElseThrow();
        jobs.requestReconciliation();
        jobs.requestReconciliation();
        assertThat(count("jobs")).as("later requests are merged").isEqualTo(2);
        assertThat(jobs.claim()).as("the second waits for the first").isEmpty();
        worker.run(first);
        assertThat(jobs.claim()).isPresent();
    }

    @Test
    void aRequestKeepsAWaitingJobFromStartingBeforeItsDataIsCommitted() {
        jobs.requestReconciliation();
        transaction.executeWithoutResult(status -> {
            jobs.requestReconciliation();
            assertThat(inAnotherThread(() -> jobs.claim().isPresent())).isFalse();
        });
        assertThat(jobs.claim()).isPresent();
    }

    @Test
    void aFailingJobIsRetriedLaterAndFinallyGivenUp() {
        long importId = imports.accept("a.csv", "order_id,sold_at,amount,currency\n1,2026-12-01,5.00,USD\n".getBytes(StandardCharsets.UTF_8),
                null, "pat").importId();
        jdbc.execute("alter table sales add constraint broken check (external_id <> '1')");
        try {
            for (int attempt = 1; attempt <= 5; attempt++) {
                assertThat(worker.runNext()).isTrue();
                assertThat(jobs.claim()).as("the next attempt has to wait").isEmpty();
                jdbc.update("update jobs set run_at = now() - interval '1 second' where status = 'QUEUED'");
            }
        } finally {
            jdbc.execute("alter table sales drop constraint broken");
        }
        assertThat(jdbc.queryForObject("select status from jobs", String.class)).isEqualTo("FAILED");
        assertThat(importQueries.find(importId).orElseThrow()).satisfies(view -> {
            assertThat(view.status()).isEqualTo("FAILED");
            assertThat(view.failure()).contains("broken");
        });
        assertThat(count("sales")).isZero();
        assertThat(jobs.claim()).isEmpty();
    }

    @Test
    void aJobThatKillsItsWorkerEveryTimeIsGivenUp() {
        jobs.requestReconciliation();
        for (int crash = 1; crash <= 5; crash++) {
            assertThat(jobs.claim()).isPresent();
            expireLeases();
        }
        worker.runNext();
        assertThat(jdbc.queryForMap("select status, last_error from jobs")).containsEntry("status", "FAILED")
                .hasEntrySatisfying("last_error", error -> assertThat((String) error).contains("stopped before finishing"));
    }

    private void expireLeases() {
        jdbc.update("update jobs set lease_until = now() - interval '1 second' where status = 'RUNNING'");
    }

    private static <T> T inAnotherThread(Supplier<T> action) {
        try {
            return CompletableFuture.supplyAsync(action).get(10, TimeUnit.SECONDS);
        } catch (Exception e) {
            throw new AssertionError(e);
        }
    }
}
