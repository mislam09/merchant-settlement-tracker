package io.github.mislam09.settlement.matching;

import io.github.mislam09.settlement.money.Money;
import java.time.LocalDate;

/**
 * A later import carried a known id with different contents. The first version stays in force until a
 * person decides.
 */
public record RecordConflict(long id, RecordRef record, String externalId, String filename, int line, String changes,
                             Money recorded, Money incoming, LocalDate date) {
}
