package io.github.mislam09.settlement.jobs;

import io.github.mislam09.settlement.TrackerProperties;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.function.Function;
import java.util.stream.Collectors;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.SmartLifecycle;
import org.springframework.dao.ConcurrencyFailureException;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/** Runs jobs on a few threads. Any number of processes may do this against one database. */
@Component
public class JobWorker implements SmartLifecycle {

    private static final Logger log = LoggerFactory.getLogger(JobWorker.class);

    private static final class LeaseLostException extends RuntimeException {
    }

    private final JobQueue queue;
    private final Map<JobType, JobHandler> handlers;
    private final PlatformTransactionManager transactions;
    private final JdbcClient jdbc;
    private final TrackerProperties properties;
    private volatile ExecutorService threads;

    JobWorker(JobQueue queue, List<JobHandler> handlers, PlatformTransactionManager transactions, JdbcClient jdbc,
              TrackerProperties properties) {
        this.queue = queue;
        this.handlers = handlers.stream().collect(Collectors.toMap(JobHandler::type, Function.identity()));
        this.transactions = transactions;
        this.jdbc = jdbc;
        this.properties = properties;
    }

    /** Runs one job if any is due. */
    public boolean runNext() {
        Optional<Job> claimed = queue.claim();
        claimed.ifPresent(this::run);
        return claimed.isPresent();
    }

    void run(Job job) {
        JobHandler handler = handlers.get(job.type());
        if (job.attempts() > job.maxAttempts()) {
            fail(job, handler, "The worker stopped before finishing, " + job.maxAttempts() + " times in a row");
            return;
        }
        TransactionTemplate transaction = new TransactionTemplate(transactions);
        transaction.setIsolationLevel(handler.isolation().value());
        try {
            transaction.executeWithoutResult(status -> {
                if (!queue.holdLease(job)) {
                    throw new LeaseLostException();
                }
                // Frees the row lock if this worker hangs without its connection breaking.
                jdbc.sql("set local transaction_timeout = '15min'").update();
                handler.run(job.subjectId());
                queue.complete(job);
            });
        } catch (LeaseLostException e) {
            log.warn("Job {} was taken over by another worker", job.id());
        } catch (ConcurrencyFailureException e) {
            log.info("Job {} ({}) met a concurrent change and starts over", job.id(), job.type());
            fail(job, handler, "Data changed while the job ran: " + e.getMessage());
        } catch (RuntimeException | OutOfMemoryError | StackOverflowError e) {
            log.warn("Job {} ({}) failed on attempt {}", job.id(), job.type(), job.attempts(), e);
            fail(job, handler, e.getClass().getSimpleName() + ": " + e.getMessage());
        }
    }

    private void fail(Job job, JobHandler handler, String error) {
        new TransactionTemplate(transactions).executeWithoutResult(status -> {
            if (queue.retryOrFail(job, error)) {
                handler.gaveUp(job.subjectId(), error);
            }
        });
    }

    private void poll() {
        while (!Thread.currentThread().isInterrupted()) {
            try {
                if (!runNext()) {
                    Thread.sleep(properties.pollInterval());
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            } catch (RuntimeException e) {
                log.error("Could not read the job table; trying again", e);
                pauseAfterError();
            }
        }
    }

    private static void pauseAfterError() {
        try {
            Thread.sleep(5_000);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    @Override
    public void start() {
        if (properties.workers() == 0) {
            return;
        }
        threads = Executors.newFixedThreadPool(properties.workers(), Thread.ofPlatform().name("job-worker-", 1).factory());
        for (int i = 0; i < properties.workers(); i++) {
            threads.execute(this::poll);
        }
    }

    @Override
    public void stop() {
        ExecutorService running = threads;
        threads = null;
        if (running != null) {
            running.shutdownNow();
            try {
                running.awaitTermination(20, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
    }

    @Override
    public boolean isRunning() {
        return threads != null;
    }
}
