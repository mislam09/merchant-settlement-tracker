package io.github.mislam09.settlement.matching;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.mislam09.settlement.matching.Discrepancy.Effect;
import io.github.mislam09.settlement.matching.MatchGroup.Member;
import io.github.mislam09.settlement.matching.MatchGroup.State;
import io.github.mislam09.settlement.money.Money;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import java.util.function.LongConsumer;
import java.util.function.Predicate;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;

/**
 * Rules that must hold for any ledger, checked on random ones. Amounts and dates come from small ranges, so
 * that ties, duplicates and accidental sums are common. The seed in the message reproduces a failure.
 */
class ReconcilerInvariantsTest {

    private static final int LEDGERS = 10_000;

    private static void forRandomLedgers(LongConsumer property) {
        for (long seed = 1; seed <= LEDGERS; seed++) {
            try {
                property.accept(seed);
            } catch (AssertionError | RuntimeException e) {
                throw new AssertionError("Fails for the ledger with seed " + seed, e);
            }
        }
    }

    @Test
    void everyRecordIsCountedExactlyOncePerLeg() {
        forRandomLedgers(ReconcilerInvariantsTest::checkMembership);
    }

    private static void checkMembership(long seed) {
        Ledger ledger = RandomLedger.of(seed);
        Outcome outcome = Reconciler.reconcile(ledger);

        Set<RecordRef> sales = refs(ledger.sales().stream().map(Sale::ref));
        sales.addAll(refs(ledger.entries().stream().filter(e -> e.type() == EntryType.CHARGE).map(Entry::ref)));
        List<RecordRef> salesMembers = members(outcome, Leg.SALES).stream().map(Member::ref).filter(ref -> !isReturn(ledger, ref)).toList();
        assertThat(salesMembers).doesNotHaveDuplicates();
        assertThat(union(salesMembers, outcome.outOfScope(), RecordKind.SALE)).isEqualTo(sales);

        Set<RecordRef> settlement = refs(describedPayouts(ledger).map(Payout::ref));
        settlement.addAll(refs(ledger.bankLines().stream().map(BankLine::ref)));
        settlement.addAll(refs(ledger.entries().stream().filter(e -> !isInPayout(ledger, e)).map(Entry::ref)));
        List<RecordRef> settlementMembers = members(outcome, Leg.SETTLEMENT).stream().map(Member::ref).toList();
        assertThat(settlementMembers).doesNotHaveDuplicates();
        assertThat(union(settlementMembers, outcome.outOfScope(), RecordKind.PAYOUT, RecordKind.BANK_LINE, RecordKind.ENTRY))
                .isEqualTo(settlement);
    }

    @Test
    void moneyIsNeitherCreatedNorLost() {
        forRandomLedgers(ReconcilerInvariantsTest::checkTotals);
    }

    private static void checkTotals(long seed) {
        Ledger ledger = RandomLedger.of(seed);
        Outcome outcome = Reconciler.reconcile(ledger);
        for (String currency : List.of("USD", "JPY")) {
            long entries = total(ledger.entries().stream().filter(e -> !outcome.outOfScope().contains(e.ref())).map(Entry::net), currency);
            long unitemised = total(ledger.payouts().stream().filter(p -> p.amount() != null)
                    .filter(p -> ledger.entries().stream().noneMatch(e -> p.payoutId().equals(e.payoutRef()) && e.currency().equals(p.currency())))
                    .map(Payout::amount), currency);
            long deposits = total(ledger.bankLines().stream().filter(l -> !outcome.outOfScope().contains(l.ref())).map(BankLine::amount), currency);
            assertThat(total(members(outcome, Leg.SETTLEMENT).stream().map(Member::amount), currency))
                    .isEqualTo(entries + unitemised - deposits);

            long sales = total(ledger.sales().stream().filter(s -> !outcome.outOfScope().contains(s.ref())).map(Sale::amount), currency);
            long charges = total(ledger.entries().stream().filter(e -> e.type() == EntryType.CHARGE).map(Entry::gross), currency);
            long corrections = total(members(outcome, Leg.SALES).stream().filter(m -> isReturn(ledger, m.ref())).map(Member::amount), currency);
            assertThat(total(members(outcome, Leg.SALES).stream().map(Member::amount), currency))
                    .isEqualTo(sales - charges + corrections);
        }
    }

    @Test
    void discrepanciesAccountForWhateverIsLeftInAGroup() {
        forRandomLedgers(ReconcilerInvariantsTest::checkEffects);
    }

    private static void checkEffects(long seed) {
        Outcome outcome = Reconciler.reconcile(RandomLedger.of(seed));
        Map<String, Long> explained = new HashMap<>();
        outcome.discrepancies().stream().flatMap(d -> d.effects().stream())
                .forEach(e -> explained.merge(e.groupKey(), e.amount().minor(), Long::sum));
        for (MatchGroup group : outcome.groups()) {
            if (group.state() != State.WAITING) {
                assertThat(explained.getOrDefault(group.key(), 0L)).as(group.toString()).isEqualTo(group.balance().minor());
            }
            if (group.state() == State.MATCHED) {
                assertThat(group.balance().minor()).as(group.toString()).isZero();
            }
        }
        Set<String> keys = outcome.groups().stream().map(MatchGroup::key).collect(Collectors.toSet());
        assertThat(keys).hasSameSizeAs(outcome.groups()).containsAll(explained.keySet());
        assertThat(outcome.discrepancies()).extracting(Discrepancy::key).doesNotHaveDuplicates();
    }

    @Test
    void theOrderOfTheRecordsDoesNotMatter() {
        forRandomLedgers(ReconcilerInvariantsTest::checkOrderIndependence);
    }

    private static void checkOrderIndependence(long seed) {
        Ledger ledger = RandomLedger.of(seed);
        Outcome expected = Reconciler.reconcile(ledger);
        Outcome shuffled = Reconciler.reconcile(new Ledger(shuffle(ledger.sales(), seed), shuffle(ledger.entries(), seed),
                shuffle(ledger.payouts(), seed), shuffle(ledger.bankLines(), seed), shuffle(ledger.links(), seed),
                ledger.separations(), ledger.conflicts(), ledger.coverage(), ledger.rules()));
        assertThat(Set.copyOf(shuffled.groups())).isEqualTo(Set.copyOf(expected.groups()));
        assertThat(Set.copyOf(shuffled.discrepancies())).isEqualTo(Set.copyOf(expected.discrepancies()));
    }

    /** Tries every subset and expects exactly one solution wherever the search accepted a combination. */
    @Test
    void anAcceptedCombinationIsTheOnlyOne() {
        forRandomLedgers(ReconcilerInvariantsTest::checkCombinations);
    }

    private static void checkCombinations(long seed) {
        Ledger ledger = RandomLedger.of(seed);
        Outcome outcome = Reconciler.reconcile(ledger);
        List<Batch> left = batchesLeftForCombinations(ledger, outcome);
        PayoutReferences references = new PayoutReferences(describedPayouts(ledger).toList(), ledger.rules().bankDescriptors());
        for (MatchGroup group : outcome.groups()) {
            List<Member> lines = group.members().stream().filter(m -> m.ref().kind() == RecordKind.BANK_LINE).toList();
            if (group.rule() != MatchRule.COMBINATION || lines.size() != 1) {
                continue;
            }
            BankLine line = ledger.bankLines().stream().filter(l -> l.ref().equals(lines.getFirst().ref())).findFirst().orElseThrow();
            List<Batch> candidates = left.stream().filter(b -> b.currency().equals(group.currency()))
                    .filter(b -> b.refs().stream().noneMatch(ref -> ledger.separations().contains(new Separation(ref, line.ref()))))
                    .filter(b -> b.expectedDeposit().minor() != 0 && !line.date().isBefore(b.date())
                            && !line.date().isAfter(ledger.rules().calendar().plus(b.date(), ledger.rules().settlementDays())))
                    .toList();
            Set<Long> named = references.find(line).shortened();
            int solutions = 0;
            for (int subset = 1; subset < 1 << candidates.size(); subset++) {
                long sum = 0;
                boolean fitsReference = named.isEmpty();
                for (int i = 0; i < candidates.size(); i++) {
                    if ((subset >> i & 1) == 1) {
                        Payout payout = candidates.get(i).payout();
                        sum += candidates.get(i).expectedDeposit().minor();
                        fitsReference |= payout != null && named.contains(payout.id());
                    }
                }
                int size = Integer.bitCount(subset);
                solutions += size >= 2 && size <= SubsetSearch.MAX_SIZE && fitsReference && sum == line.amount().minor() ? 1 : 0;
            }
            assertThat(solutions).as("ways to reach " + line).isEqualTo(1);
        }
    }

    private static List<Batch> batchesLeftForCombinations(Ledger ledger, Outcome outcome) {
        Set<String> late = outcome.discrepancies().stream().filter(d -> d.type() == DiscrepancyType.DEPOSIT_TIMING)
                .map(d -> d.key().substring(0, d.key().lastIndexOf(":BANK_LINE"))).collect(Collectors.toSet());
        Set<RecordRef> takenByEarlierRules = outcome.discrepancies().stream()
                .filter(d -> d.leg() == Leg.SETTLEMENT && (d.type() == DiscrepancyType.CURRENCY_MISMATCH
                        || d.type() == DiscrepancyType.AMBIGUOUS_DEPOSIT && !d.reason().contains("combinations")))
                .flatMap(d -> d.expectedRecords().stream()).collect(Collectors.toSet());
        Set<RecordRef> left = outcome.groups().stream().filter(g -> g.leg() == Leg.SETTLEMENT)
                .filter(g -> g.rule() == MatchRule.UNMATCHED || g.rule() == MatchRule.COMBINATION
                        || g.rule() == MatchRule.PARTIAL_REFERENCE_ONLY || g.rule() == MatchRule.PARTIAL_REFERENCE && late.contains(g.key()))
                .flatMap(g -> g.members().stream()).map(Member::ref).filter(ref -> !takenByEarlierRules.contains(ref))
                .collect(Collectors.toSet());
        Stream<Batch> payouts = describedPayouts(ledger).filter(p -> left.contains(p.ref())).map(p -> Batch.ofPayout(p,
                ledger.entries().stream().filter(e -> p.payoutId().equals(e.payoutRef()) && e.currency().equals(p.currency())).toList()));
        Stream<Batch> days = ledger.entries().stream().filter(e -> left.contains(e.ref()))
                .collect(Collectors.groupingBy(e -> e.currency() + e.date())).values().stream().map(Batch::ofUnpaidDay);
        return Stream.concat(payouts, days).toList();
    }

    /** Leaves out payouts that are only a name, without a report or an entry. */
    private static Stream<Payout> describedPayouts(Ledger ledger) {
        return ledger.payouts().stream().filter(p -> p.date() != null || ledger.entries().stream()
                .anyMatch(e -> p.payoutId().equals(e.payoutRef()) && p.currency().equals(e.currency())));
    }

    private static boolean isInPayout(Ledger ledger, Entry entry) {
        return ledger.payouts().stream().anyMatch(p -> p.payoutId().equals(entry.payoutRef()) && p.currency().equals(entry.currency()));
    }

    private static boolean isReturn(Ledger ledger, RecordRef ref) {
        return ref.kind() == RecordKind.ENTRY
                && ledger.entries().stream().anyMatch(e -> e.id() == ref.id() && e.type() != EntryType.CHARGE);
    }

    private static List<Member> members(Outcome outcome, Leg leg) {
        return outcome.groups().stream().filter(g -> g.leg() == leg).flatMap(g -> g.members().stream()).toList();
    }

    private static Set<RecordRef> union(Collection<RecordRef> matched, Set<RecordRef> leftOut, RecordKind... kinds) {
        Predicate<RecordRef> relevant = ref -> List.of(kinds).contains(ref.kind());
        Set<RecordRef> all = new HashSet<>(matched);
        leftOut.stream().filter(relevant).forEach(ref -> assertThat(all.add(ref)).as(ref + " is both matched and left out").isTrue());
        return all;
    }

    private static Set<RecordRef> refs(Stream<RecordRef> refs) {
        return refs.collect(Collectors.toCollection(HashSet::new));
    }

    private static long total(Stream<Money> amounts, String currency) {
        return amounts.filter(m -> m.currency().equals(currency)).mapToLong(Money::minor).sum();
    }

    private static <T> List<T> shuffle(List<T> items, long seed) {
        List<T> copy = new ArrayList<>(items);
        Collections.shuffle(copy, new Random(seed));
        return copy;
    }
}
