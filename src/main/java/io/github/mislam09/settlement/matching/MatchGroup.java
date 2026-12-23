package io.github.mislam09.settlement.matching;

import io.github.mislam09.settlement.money.Money;
import java.time.LocalDate;
import java.util.List;

/**
 * A set of records that settle each other. Every record in scope is in exactly one group per leg, alone
 * if nothing matches it. Member amounts are signed so that a group that settles sums to zero: what is
 * owed is positive and what arrived is negative.
 */
public record MatchGroup(String key, Leg leg, String currency, State state, MatchRule rule, String reason,
                         List<Member> members, LocalDate date, Long manualLinkId) {

    public enum State {
        /** Settled in full. */
        MATCHED,
        /** Not settled, and the imported files do not yet reach the date by which it should be. */
        WAITING,
        /** Needs a person. The group's discrepancies account for its whole balance. */
        DISCREPANT
    }

    public record Member(RecordRef ref, Money amount) {
    }

    public Money balance() {
        return members.stream().map(Member::amount).reduce(new Money(0, currency), Money::plus);
    }
}
