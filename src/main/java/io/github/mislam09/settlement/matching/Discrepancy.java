package io.github.mislam09.settlement.matching;

import io.github.mislam09.settlement.money.Money;
import java.time.LocalDate;
import java.util.List;

/**
 * Something the records cannot explain on their own.
 *
 * @param key      stable across runs, so a person's decision about it survives a rerun
 * @param expected what the first side of the hand-over says; null when there is nothing on that side
 * @param actual   what the other side says; null when there is nothing on that side
 * @param effects  how much of each group's balance this discrepancy accounts for
 */
public record Discrepancy(String key, DiscrepancyType type, Leg leg, String reason, Money expected, Money actual,
                          List<RecordRef> expectedRecords, List<RecordRef> actualRecords, List<Effect> effects,
                          LocalDate date) {

    public record Effect(String groupKey, Money amount, LocalDate date) {
    }
}
