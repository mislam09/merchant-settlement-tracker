package io.github.mislam09.settlement.matching;

import io.github.mislam09.settlement.Sha256;
import io.github.mislam09.settlement.matching.Discrepancy.Effect;
import io.github.mislam09.settlement.money.Money;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.function.Supplier;
import java.util.stream.Collectors;

/** Collects what the two matchers find. */
final class Results {

    private final List<MatchGroup> groups = new ArrayList<>();
    private final List<Discrepancy> discrepancies = new ArrayList<>();
    private final Set<RecordRef> outOfScope = new HashSet<>();

    void add(MatchGroup group) {
        groups.add(group);
    }

    void add(Discrepancy discrepancy) {
        discrepancies.add(discrepancy);
    }

    void leaveOut(RecordRef ref) {
        outOfScope.add(ref);
    }

    Outcome toOutcome() {
        return new Outcome(List.copyOf(groups), List.copyOf(discrepancies), Set.copyOf(outOfScope));
    }

    /** An error here stops the whole run, so it says which records it is about. */
    static void whileJudging(Supplier<String> records, Runnable step) {
        try {
            step.run();
        } catch (RuntimeException e) {
            throw new IllegalStateException("Could not reconcile " + records.get() + ": " + e.getMessage(), e);
        }
    }

    static Discrepancy discrepancy(DiscrepancyType type, Leg leg, String key, String reason, Money expected,
                                   Money actual, Collection<RecordRef> expectedRecords,
                                   Collection<RecordRef> actualRecords, List<Effect> effects, LocalDate date) {
        return new Discrepancy(type + ":" + key, type, leg, reason, expected, actual,
                expectedRecords.stream().sorted().toList(), actualRecords.stream().sorted().toList(), effects, date);
    }

    /** Of a fixed length, because a tie can hold thousands of records and the key is indexed. */
    static String keyOf(Collection<RecordRef> refs) {
        return Sha256.shortHex(refs.stream().sorted().map(RecordRef::toString).collect(Collectors.joining("+")));
    }

    static LocalDate latest(Collection<LocalDate> dates) {
        return dates.stream().max(LocalDate::compareTo).orElseThrow();
    }

    static Money sum(Collection<Money> amounts, String currency) {
        return amounts.stream().reduce(new Money(0, currency), Money::plus);
    }

    static String plural(int count, String singular) {
        return count == 1 ? "1 " + singular : count + " " + (singular.endsWith("y")
                ? singular.substring(0, singular.length() - 1) + "ies" : singular + "s");
    }

    /**
     * Whether removing whole repeats of one amount explains the surplus. Two equal amounts of 60 against an
     * expected 100 are not a duplicate, because removing one leaves 60.
     */
    static boolean isRepeat(Collection<Money> amounts, Money surplus) {
        return amounts.stream().collect(Collectors.groupingBy(Money::minor, Collectors.counting()))
                .entrySet().stream().anyMatch(e -> {
                    long amount = e.getKey();
                    long repeats = e.getValue() - 1;
                    return repeats > 0 && amount != 0 && surplus.minor() % amount == 0
                            && surplus.minor() / amount >= 1 && surplus.minor() / amount <= repeats;
                });
    }
}
