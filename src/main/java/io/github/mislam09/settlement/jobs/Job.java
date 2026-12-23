package io.github.mislam09.settlement.jobs;

import java.util.UUID;

/** A job this worker has claimed. The token proves the claim; it changes when another worker takes over. */
public record Job(long id, JobType type, Long subjectId, int attempts, int maxAttempts, UUID leaseToken) {
}
