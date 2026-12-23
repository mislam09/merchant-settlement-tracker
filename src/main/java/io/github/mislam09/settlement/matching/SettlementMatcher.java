package io.github.mislam09.settlement.matching;

import static io.github.mislam09.settlement.matching.Results.discrepancy;
import static io.github.mislam09.settlement.matching.Results.keyOf;
import static io.github.mislam09.settlement.matching.Results.latest;
import static io.github.mislam09.settlement.matching.Results.plural;
import static io.github.mislam09.settlement.matching.Results.sum;
import static io.github.mislam09.settlement.matching.Results.whileJudging;

import io.github.mislam09.settlement.matching.Discrepancy.Effect;
import io.github.mislam09.settlement.matching.MatchGroup.Member;
import io.github.mislam09.settlement.matching.MatchGroup.State;
import io.github.mislam09.settlement.money.Money;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.Function;
import java.util.stream.Collectors;
import java.util.stream.Stream;

/** Matches payouts to bank lines, and checks each payout against the entries it is made of. */
final class SettlementMatcher {

    private record Deposit(BankLine line, PayoutReferences.Hits hits) {

        Money amount() {
            return line.amount();
        }

        /** A reference that points elsewhere is never overruled by an amount. */
        boolean mayBelongTo(Batch batch) {
            return hits.isEmpty() || batch.payout() != null && hits.shortened().contains(batch.payout().id());
        }

        boolean namesLoosely() {
            return !hits.loose().isEmpty();
        }

        boolean namesInPart(Batch batch) {
            return batch.payout() != null && hits.shortened().contains(batch.payout().id());
        }
    }

    private record Solution(List<Batch> batches, List<Deposit> deposits, int candidates) {

        List<Object> parts() {
            return Stream.<Object>concat(batches.stream(), deposits.stream()).toList();
        }
    }

    private final Ledger ledger;
    private final Rules rules;
    private final Results results;
    private final List<Payout> payouts;
    private final Map<RecordRef, Batch> batchByRecord = new HashMap<>();
    private final Set<Batch> openBatches = new LinkedHashSet<>();
    private final Map<Long, Deposit> openDeposits = new LinkedHashMap<>();
    private final Map<Object, String> notes = new HashMap<>();
    private final Map<LocalDate, LocalDate> lastExpectedDays = new HashMap<>();
    /** Currencies in which only the payout report says what was paid out. */
    private final Set<String> withoutPayoutIds = new HashSet<>();
    private final Periods processorCovered;
    private final Periods payoutsCovered;
    private final Periods entriesCovered;
    private final Map<String, Periods> bankCovered = new HashMap<>();

    SettlementMatcher(Ledger ledger, Results results) {
        this.ledger = ledger;
        this.rules = ledger.rules();
        this.results = results;
        this.payouts = withoutBareNames(ledger);
        buildBatches();
        this.processorCovered = ledger.coverage().ofProcessor(rules.calendar());
        this.payoutsCovered = ledger.coverage().of(RecordKind.PAYOUT, rules.calendar());
        this.entriesCovered = ledger.coverage().of(RecordKind.ENTRY, rules.calendar());
    }

    void run() {
        readBankLines();
        applyManualLinks();
        matchByReference();
        matchByAmount(MatchRule.PARTIAL_REFERENCE, this::window);
        matchByAmount(MatchRule.AMOUNT_IN_WINDOW, this::window);
        matchCombinations();
        matchByAmount(MatchRule.PARTIAL_REFERENCE, batch -> DateRange.ALWAYS);
        matchByPartialReferenceOnly();
        openBatches.forEach(this::judgeUnmatched);
        openDeposits.values().forEach(this::judgeUnmatched);
    }

    /**
     * A payout that neither a report nor any entry describes is only a name, for example from a row that lost
     * against the recorded version. It has no amount and no date to match.
     */
    private static List<Payout> withoutBareNames(Ledger ledger) {
        record Name(String payoutId, String currency) {
        }
        Set<Name> itemised = ledger.entries().stream().map(e -> new Name(e.payoutRef(), e.currency())).collect(Collectors.toSet());
        return ledger.payouts().stream().filter(payout -> payout.date() != null
                || itemised.contains(new Name(payout.payoutId(), payout.currency()))).toList();
    }

    private void buildBatches() {
        Map<String, Payout> payoutById = payouts.stream().collect(Collectors.toMap(Payout::payoutId, p -> p));
        Set<RecordRef> linkedByHand = ledger.links().stream().filter(link -> link.leg() == Leg.SETTLEMENT)
                .flatMap(link -> link.records().stream()).collect(Collectors.toSet());
        record Day(String currency, LocalDate date) {
        }
        Map<String, List<Entry>> byPayout = new HashMap<>();
        Map<Day, List<Entry>> unpaid = new LinkedHashMap<>();
        Set<String> reported = payouts.stream().filter(payout -> payout.date() != null).map(Payout::currency).collect(Collectors.toSet());
        for (Entry entry : ledger.entries()) {
            Payout payout = payoutById.get(entry.payoutRef());
            if (payout != null && payout.currency().equals(entry.currency())) {
                byPayout.computeIfAbsent(payout.payoutId(), id -> new ArrayList<>()).add(entry);
            } else if (linkedByHand.contains(entry.ref())) {
                continue;
            } else if (!entry.payoutKnown() && reported.contains(entry.currency())) {
                // It is in one of the reported payouts, but in which one is unknown. Counting both would count the money twice.
                results.leaveOut(entry.ref());
                withoutPayoutIds.add(entry.currency());
            } else {
                unpaid.computeIfAbsent(new Day(entry.currency(), entry.date()), day -> new ArrayList<>()).add(entry);
            }
        }
        payouts.forEach(payout -> addBatch(Batch.ofPayout(payout, byPayout.getOrDefault(payout.payoutId(), List.of()))));
        unpaid.values().forEach(entries -> addBatch(Batch.ofUnpaidDay(entries)));
    }

    private void addBatch(Batch batch) {
        openBatches.add(batch);
        batch.refs().forEach(ref -> batchByRecord.put(ref, batch));
        batch.entries().forEach(entry -> batchByRecord.put(entry.ref(), batch));
    }

    private void readBankLines() {
        PayoutReferences references = new PayoutReferences(payouts, rules.bankDescriptors());
        Set<Long> linkedByHand = ledger.links().stream().flatMap(link -> link.records().stream())
                .filter(ref -> ref.kind() == RecordKind.BANK_LINE).map(RecordRef::id).collect(Collectors.toSet());
        for (BankLine line : ledger.bankLines()) {
            Deposit deposit = new Deposit(line, references.find(line));
            if (linkedByHand.contains(line.id()) || !deposit.hits().isEmpty() || looksLikeProcessor(line)) {
                openDeposits.put(line.id(), deposit);
            } else {
                results.leaveOut(line.ref());
            }
        }
    }

    private boolean looksLikeProcessor(BankLine line) {
        if (rules.bankDescriptors().isEmpty()) {
            return line.amount().minor() > 0;
        }
        String text = PayoutReferences.normalise(
                (line.description() == null ? "" : line.description()) + (line.reference() == null ? "" : line.reference()));
        return rules.bankDescriptors().stream().map(PayoutReferences::normalise)
                .anyMatch(descriptor -> !descriptor.isEmpty() && text.contains(descriptor));
    }

    private void applyManualLinks() {
        Map<Long, Entry> entries = ledger.entries().stream().collect(Collectors.toMap(Entry::id, e -> e));
        for (ManualLink link : ledger.links()) {
            if (link.leg() != Leg.SETTLEMENT) {
                continue;
            }
            Set<Batch> batches = new LinkedHashSet<>();
            List<Entry> unpaid = new ArrayList<>();
            List<Deposit> deposits = new ArrayList<>();
            for (RecordRef ref : link.records()) {
                if (ref.kind() == RecordKind.BANK_LINE) {
                    deposits.add(openDeposits.get(ref.id()));
                } else if (ref.kind() == RecordKind.ENTRY && !batchByRecord.containsKey(ref)) {
                    unpaid.add(entries.get(ref.id()));
                } else if (openBatches.contains(batchByRecord.get(ref))) {
                    // Entries linked before they had a payout id now stand for that payout.
                    batches.add(batchByRecord.get(ref));
                }
            }
            if (!unpaid.isEmpty()) {
                batches.add(Batch.ofLinkedEntries(link.id(), unpaid));
            }
            settle(MatchRule.MANUAL, link.reason(), link.id(), List.copyOf(batches), deposits);
        }
    }

    /** A bank line may name several payouts and a payout may arrive in several lines, so names are followed both ways. */
    private void matchByReference() {
        DisjointSets<RecordRef> sets = new DisjointSets<>();
        Map<Deposit, Batch> otherCurrency = new LinkedHashMap<>();
        for (Deposit deposit : openDeposits.values()) {
            for (long payoutId : deposit.hits().full()) {
                Batch batch = batchByRecord.get(new RecordRef(RecordKind.PAYOUT, payoutId));
                if (!openBatches.contains(batch) || separated(batch, deposit)) {
                    continue;
                }
                if (batch.currency().equals(deposit.amount().currency())) {
                    sets.union(batch.payout().ref(), deposit.line().ref());
                } else {
                    otherCurrency.putIfAbsent(deposit, batch);
                }
            }
        }
        Map<RecordRef, List<Batch>> batches = openBatches.stream()
                .filter(batch -> batch.payout() != null && sets.contains(batch.payout().ref()))
                .collect(Collectors.groupingBy(batch -> sets.find(batch.payout().ref()), LinkedHashMap::new, Collectors.toList()));
        Map<RecordRef, List<Deposit>> deposits = openDeposits.values().stream()
                .filter(deposit -> sets.contains(deposit.line().ref()))
                .collect(Collectors.groupingBy(deposit -> sets.find(deposit.line().ref())));
        batches.forEach((root, members) -> {
            List<Deposit> naming = withoutChanceNames(members, deposits.get(root));
            String reason = (naming.size() == 1 ? "The bank line names " : naming.size() + " bank lines name ")
                    + members.stream().map(Batch::describe).collect(Collectors.joining(" and ")) + ".";
            Set<Batch> rivals = new LinkedHashSet<>();
            if (!sum(naming.stream().map(Deposit::amount).toList(), members.getFirst().currency())
                    .equals(sum(members.stream().map(Batch::expectedDeposit).toList(), members.getFirst().currency()))) {
                naming.stream().filter(Deposit::namesLoosely).flatMap(deposit -> withTheExactAmountOf(deposit).stream())
                        .filter(batch -> batch.payout() == null || !sets.contains(batch.payout().ref())).forEach(rivals::add);
            }
            if (rivals.isEmpty()) {
                settle(MatchRule.REFERENCE, reason, null, members, naming);
            } else {
                reportContradiction(reason, members, naming, rivals);
            }
        });
        otherCurrency.forEach(this::reportOtherCurrency);
    }

    /**
     * A bank reference can be the shop's name on the statement and stand on every line. If one line has the exact amount of
     * the payout, others that have only that in common with it are taken for lines that name nothing.
     */
    private List<Deposit> withoutChanceNames(List<Batch> named, List<Deposit> naming) {
        Money expected = named.getFirst().expectedDeposit();
        if (named.size() > 1 || naming.stream().noneMatch(deposit -> deposit.amount().equals(expected))
                || sum(naming.stream().map(Deposit::amount).toList(), expected.currency()).equals(expected)) {
            return naming;
        }
        Map<Boolean, List<Deposit>> byChance = naming.stream()
                .collect(Collectors.partitioningBy(deposit -> deposit.hits().onlyLoose() && !deposit.amount().equals(expected)));
        byChance.get(true).forEach(deposit -> openDeposits.put(deposit.line().id(), new Deposit(deposit.line(), PayoutReferences.Hits.NONE)));
        return byChance.get(false);
    }

    private void matchByAmount(MatchRule rule, Function<Batch, DateRange> reach) {
        boolean byReference = rule == MatchRule.PARTIAL_REFERENCE;
        List<Batch> batches = openBatches.stream().filter(batch -> batch.expectedDeposit().minor() != 0).toList();
        for (var component : Pairing.components(batches, List.copyOf(openDeposits.values()), Batch::expectedDeposit,
                Deposit::amount, reach, deposit -> deposit.line().date(), (batch, deposit) -> !separated(batch, deposit)
                        && (byReference ? deposit.namesInPart(batch) : deposit.hits().isEmpty()))) {
            Batch batch = component.left().getFirst();
            Deposit deposit = component.right().getFirst();
            boolean namedOnlyHere = byReference && component.left().size() == 1
                    && component.right().stream().allMatch(other -> other.hits().shortened().size() == 1);
            if (!component.isOnlyChoice() && !namedOnlyHere) {
                reportAmbiguity(component.left(), component.right(), plural(component.left().size(), "payout") + " and "
                        + plural(component.right().size(), "bank line") + " of " + batch.expectedDeposit()
                        + (byReference ? " go together equally well, because " + (component.left().size() == 1
                        ? "each line carries a shortened reference that fits this payout and others."
                        : component.right().size() == 1 ? "the shortened reference fits more than one payout."
                        : "the shortened references fit more than one payout.")
                        : " fall in the same window, and no reference tells them apart."));
            } else {
                String reason = byReference
                        ? (component.right().size() == 1 ? "The bank line carries" : component.right().size() + " bank lines carry")
                                + " the start of the reference of " + batch.describe() + " and the exact amount."
                        : "The only bank line of " + batch.expectedDeposit() + " from " + batch.date() + " to "
                                + lastExpectedDay(batch) + ", and " + batch.describe()
                                + " is the only one it fits. The bank gave no usable reference.";
                settle(rule, reason, null, component.left(), component.right());
            }
        }
    }

    /**
     * Tries one bank line for several payouts, and one payout in several bank lines. A solution counts only
     * when it is the sole one for its anchor and shares no record with any other solution.
     */
    private void matchCombinations() {
        List<List<Solution>> byAnchor = new ArrayList<>();
        for (Deposit deposit : openDeposits.values()) {
            List<Batch> candidates = openBatches.stream().filter(batch -> plausiblePart(batch, deposit)).toList();
            byAnchor.add(solve(deposit, deposit.amount(), candidates, Batch::expectedDeposit, "payouts").stream()
                    .filter(chosen -> deposit.hits().isEmpty() || chosen.stream().anyMatch(deposit::namesInPart))
                    .map(chosen -> new Solution(chosen, List.of(deposit), candidates.size())).toList());
        }
        for (Batch batch : openBatches) {
            List<Deposit> candidates = openDeposits.values().stream()
                    .filter(deposit -> plausiblePart(batch, deposit) && deposit.mayBelongTo(batch)).toList();
            byAnchor.add(solve(batch, batch.expectedDeposit(), candidates, Deposit::amount, "bank lines").stream()
                    .map(chosen -> new Solution(List.of(batch), chosen, candidates.size())).toList());
        }
        DisjointSets<Object> overlapping = new DisjointSets<>();
        Map<Object, List<Solution>> competing = new LinkedHashMap<>();
        List<Solution> all = byAnchor.stream().flatMap(Collection::stream).toList();
        all.forEach(solution -> solution.parts().forEach(part -> overlapping.union(solution.parts().getFirst(), part)));
        all.forEach(solution -> competing.computeIfAbsent(overlapping.find(solution.parts().getFirst()),
                root -> new ArrayList<>()).add(solution));

        for (List<Solution> solutions : competing.values()) {
            Solution first = solutions.getFirst();
            if (solutions.size() == 1) {
                boolean combined = first.batches().size() > 1;
                boolean named = combined && !first.deposits().getFirst().hits().isEmpty();
                String reason = combined
                        ? first.batches().size() + " payouts add up to this bank line exactly. No other combination of the "
                                + first.candidates() + " open payouts in the window does"
                                + (named ? " and includes the payout its shortened reference fits." : ".")
                        : first.deposits().size() + " bank lines add up to " + first.batches().getFirst().describe()
                                + " exactly. No other combination of the " + first.candidates() + " open lines in the window does.";
                settle(MatchRule.COMBINATION, reason, null, first.batches(), first.deposits());
            } else {
                reportAmbiguity(solutions.stream().flatMap(s -> s.batches().stream()).distinct().toList(),
                        solutions.stream().flatMap(s -> s.deposits().stream()).distinct().toList(),
                        solutions.size() + " different combinations of payouts and bank lines add up exactly.");
            }
        }
    }

    private boolean plausiblePart(Batch batch, Deposit deposit) {
        return batch.currency().equals(deposit.amount().currency()) && batch.expectedDeposit().minor() != 0
                && inWindow(batch, deposit) && !separated(batch, deposit);
    }

    private <T> List<List<T>> solve(Object anchor, Money target, List<T> candidates,
                                    Function<T, Money> amount, String what) {
        if (candidates.size() > SubsetSearch.MAX_CANDIDATES) {
            notes.put(anchor, " Combinations were not tried, because " + candidates.size() + " open " + what
                    + " fall in the window and the limit is " + SubsetSearch.MAX_CANDIDATES + ".");
            return List.of();
        }
        long[] amounts = candidates.stream().map(amount).mapToLong(Money::minor).toArray();
        return SubsetSearch.find(target.minor(), amounts).stream()
                .map(chosen -> chosen.stream().map(candidates::get).toList()).toList();
    }

    /** The amounts differ here, so the shortened reference must fit one payout only. */
    private void matchByPartialReferenceOnly() {
        for (Deposit deposit : List.copyOf(openDeposits.values())) {
            if (deposit.hits().shortened().size() != 1) {
                continue;
            }
            Batch batch = batchByRecord.get(new RecordRef(RecordKind.PAYOUT, deposit.hits().shortened().iterator().next()));
            if (openBatches.contains(batch) && plausiblePart(batch, deposit)) {
                String reason = "The bank line carries the start of the reference of " + batch.describe() + ", which fits no other payout.";
                List<Batch> rivals = withTheExactAmountOf(deposit);
                if (rivals.isEmpty()) {
                    settle(MatchRule.PARTIAL_REFERENCE_ONLY, reason, null, List.of(batch), List.of(deposit));
                } else {
                    reportContradiction(reason, List.of(batch), List.of(deposit), rivals);
                }
            }
        }
    }

    private List<Batch> withTheExactAmountOf(Deposit deposit) {
        return openBatches.stream().filter(batch -> batch.expectedDeposit().equals(deposit.amount()) && plausiblePart(batch, deposit)).toList();
    }

    /** A number in the text may mean something else than a payout, and equal amounts may be chance. Neither decides alone. */
    private void reportContradiction(String reason, List<Batch> named, List<Deposit> deposits, Collection<Batch> rivals) {
        reportAmbiguity(Stream.concat(named.stream(), rivals.stream()).toList(), deposits, reason + " The amounts differ, though, and "
                + rivals.stream().map(batch -> batch.describe() + " over " + batch.expectedDeposit()).collect(Collectors.joining(" and "))
                + " would fit exactly.");
    }

    private void settle(MatchRule rule, String reason, Long link, List<Batch> batches, List<Deposit> deposits) {
        whileJudging(() -> Stream.concat(batches.stream().map(Batch::describe), deposits.stream().map(deposit -> "bank line of "
                + deposit.line().date() + " over " + deposit.amount())).collect(Collectors.joining(", ")),
                () -> judge(rule, reason, link, batches, deposits));
    }

    private void judge(MatchRule rule, String reason, Long link, List<Batch> batches, List<Deposit> deposits) {
        batches.forEach(openBatches::remove);
        deposits.forEach(deposit -> openDeposits.remove(deposit.line().id()));
        String currency = !batches.isEmpty() ? batches.getFirst().currency() : deposits.getFirst().amount().currency();
        Money expected = sum(batches.stream().map(Batch::expectedDeposit).toList(), currency);
        List<Money> amounts = deposits.stream().map(Deposit::amount).toList();
        Money received = sum(amounts, currency);

        List<Member> members = new ArrayList<>();
        batches.forEach(batch -> members.addAll(batch.members()));
        deposits.forEach(deposit -> members.add(new Member(deposit.line().ref(), deposit.amount().negated())));
        LocalDate date = latest(Stream.concat(batches.stream().map(Batch::lastDate),
                deposits.stream().map(d -> d.line().date())).toList());
        String key = groupKey(batches, deposits);
        List<RecordRef> batchRefs = batches.stream().flatMap(batch -> batch.refs().stream()).toList();
        List<RecordRef> lineRefs = deposits.stream().map(deposit -> deposit.line().ref()).toList();

        Money surplus = received.minus(expected);
        if (surplus.minor() != 0) {
            boolean smaller = Math.abs(received.minor()) < Math.abs(expected.minor())
                    && Long.signum(received.minor()) * Long.signum(expected.minor()) >= 0;
            DiscrepancyType type = smaller ? DiscrepancyType.SHORT_DEPOSIT
                    : Results.isRepeat(amounts, surplus) ? DiscrepancyType.DUPLICATE_DEPOSIT
                    : DiscrepancyType.OVER_DEPOSIT;
            Money size = surplus.magnitude();
            String difference = switch (type) {
                case SHORT_DEPOSIT -> " The deposit is " + size + " short.";
                case DUPLICATE_DEPOSIT -> " The payout of " + expected + " explains only part of the " + received
                        + ". The remaining " + size + " repeats a deposit.";
                default -> " The deposit is " + size + " more than the payout.";
            };
            results.add(discrepancy(type, Leg.SETTLEMENT, key, reason + difference, expected, received, batchRefs, lineRefs,
                    List.of(new Effect(key, surplus.negated(), date)), date));
        }
        if ((rule == MatchRule.REFERENCE || rule == MatchRule.PARTIAL_REFERENCE) && batches.size() == 1) {
            checkTiming(key, batches.getFirst(), deposits);
        }
        batches.forEach(batch -> checkComposition(batch, key, date));
        boolean settled = members.stream().map(Member::amount).reduce(Money::plus).orElseThrow().minor() == 0
                && surplus.minor() == 0;
        results.add(new MatchGroup(key, Leg.SETTLEMENT, currency, settled ? State.MATCHED : State.DISCREPANT, rule, reason,
                members, date, link));
    }

    private void judgeUnmatched(Batch batch) {
        LocalDate date = batch.lastDate();
        Money expected = batch.expectedDeposit();
        State state;
        MatchRule rule = MatchRule.UNMATCHED;
        String reason;
        if (expected.minor() == 0) {
            state = batch.ledgerAmount().minor() == 0 ? State.MATCHED : State.DISCREPANT;
            rule = MatchRule.NOTHING_DUE;
            reason = "The batch nets to zero, so there is nothing to deposit.";
        } else if (batch.payout() == null) {
            LocalDate due = rules.calendar().plus(batch.date(), rules.payoutDays());
            Optional<DateRange> covered = processorCovered.beyond(batch.date(), due);
            state = covered.isPresent() ? State.DISCREPANT : State.WAITING;
            reason = plural(batch.entries().size(), "processor entry") + " of " + batch.date() + " had no payout "
                    + covered.map(range -> rules.payoutDays() + " business days later. The processor records run to " + range.last() + ".")
                    .orElseGet(() -> "in the imported processor records, which cover " + processorCovered + ". A payout is due by " + due + ".");
            if (covered.isPresent()) {
                results.add(discrepancy(DiscrepancyType.NOT_PAID_OUT, Leg.SETTLEMENT, batch.key(),
                        reason + notes.getOrDefault(batch, ""), expected, null, batch.refs(), List.of(),
                        List.of(new Effect(batch.key(), expected, date)), date));
            }
        } else {
            LocalDate due = lastExpectedDay(batch);
            Periods bank = bankCovered.computeIfAbsent(batch.currency(),
                    currency -> ledger.coverage().ofBank(currency, rules.calendar()));
            Optional<DateRange> covered = bank.beyond(due, due);
            state = covered.isPresent() ? State.DISCREPANT : State.WAITING;
            String statement = "The imported " + batch.currency() + " bank statement covers ";
            reason = "Payout " + batch.payout().payoutId() + " was due at the bank by " + due + ". "
                    + (bank.isEmpty() ? "No " + batch.currency() + " bank statement has been imported yet."
                    : covered.map(range -> statement + range + " and has no line for it." + (rules.calendar().plus(batch.date(), 1)
                            .isBefore(range.first()) ? " It may have arrived before " + range.first() + ", when the statement starts." : ""))
                            .orElseGet(() -> statement + bank + ", which leaves " + due + " open."));
            if (covered.isPresent()) {
                results.add(discrepancy(DiscrepancyType.MISSING_DEPOSIT, Leg.SETTLEMENT, batch.key(),
                        reason + notes.getOrDefault(batch, ""), expected, null, batch.refs(), List.of(),
                        List.of(new Effect(batch.key(), expected, date)), date));
            }
        }
        checkComposition(batch, batch.key(), date);
        results.add(new MatchGroup(batch.key(), Leg.SETTLEMENT, batch.currency(), state, rule, reason, batch.members(),
                date, null));
    }

    private void judgeUnmatched(Deposit deposit) {
        BankLine line = deposit.line();
        Periods known = withoutPayoutIds.contains(line.amount().currency()) ? payoutsCovered : processorCovered;
        Optional<DateRange> covered = known.around(line.date());
        String reason;
        if (covered.isPresent()) {
            LocalDate first = covered.get().first();
            reason = (deposit.hits().isEmpty() ? naming(line) + " names no payout, and no open payout of this amount fits the date."
                    : "Its reference fits a payout that is settled by another line, separated by hand or outside the window.")
                    + (line.date().isAfter(rules.calendar().plus(first, rules.settlementDays())) ? ""
                    : " It may settle a payout from before " + first + ", when the processor records start.")
                    + notes.getOrDefault(deposit, "");
            results.add(discrepancy(DiscrepancyType.UNEXPECTED_DEPOSIT, Leg.SETTLEMENT, groupKey(deposit), reason, null,
                    line.amount(), List.of(), List.of(line.ref()),
                    List.of(new Effect(groupKey(deposit), line.amount().negated(), line.date())), line.date()));
        } else {
            reason = known.isEmpty() ? "No processor records have been imported yet."
                    : "The imported processor records cover " + known + ", which leaves " + line.date() + " open.";
        }
        results.add(single(deposit, covered.isPresent() ? State.DISCREPANT : State.WAITING, reason));
    }

    private static String naming(BankLine line) {
        String text = line.description() != null ? line.description() : line.reference();
        return text == null ? "The bank line" : "\"" + (text.length() > 60 ? text.substring(0, 60) + "..." : text) + "\"";
    }

    private void reportOtherCurrency(Deposit deposit, Batch batch) {
        BankLine line = deposit.line();
        if (!openBatches.contains(batch) || !openDeposits.containsKey(line.id())) {
            // One of the two is settled in its own currency, so nothing suggests that it belongs to the other.
            return;
        }
        openBatches.remove(batch);
        openDeposits.remove(line.id());
        String reason = "The bank line names " + batch.describe() + " but is in " + line.amount().currency()
                + ", while the payout is in " + batch.currency() + ". Amounts in different currencies are not compared.";
        LocalDate date = latest(List.of(batch.lastDate(), line.date()));
        results.add(discrepancy(DiscrepancyType.CURRENCY_MISMATCH, Leg.SETTLEMENT,
                keyOf(List.of(batch.payout().ref(), line.ref())), reason, batch.expectedDeposit(), line.amount(),
                batch.refs(), List.of(line.ref()),
                List.of(new Effect(batch.key(), batch.expectedDeposit(), date),
                        new Effect(groupKey(deposit), line.amount().negated(), date)), date));
        checkComposition(batch, batch.key(), date);
        results.add(new MatchGroup(batch.key(), Leg.SETTLEMENT, batch.currency(), State.DISCREPANT, MatchRule.UNMATCHED,
                reason, batch.members(), batch.lastDate(), null));
        results.add(single(deposit, State.DISCREPANT, reason));
    }

    private void reportAmbiguity(List<Batch> batches, List<Deposit> deposits, String reason) {
        String currency = batches.getFirst().currency();
        List<Effect> effects = new ArrayList<>();
        for (Batch batch : batches) {
            openBatches.remove(batch);
            effects.add(new Effect(batch.key(), batch.expectedDeposit(), batch.lastDate()));
            checkComposition(batch, batch.key(), batch.lastDate());
            results.add(new MatchGroup(batch.key(), Leg.SETTLEMENT, currency, State.DISCREPANT, MatchRule.UNMATCHED, reason,
                    batch.members(), batch.lastDate(), null));
        }
        for (Deposit deposit : deposits) {
            openDeposits.remove(deposit.line().id());
            effects.add(new Effect(groupKey(deposit), deposit.amount().negated(), deposit.line().date()));
            results.add(single(deposit, State.DISCREPANT, reason));
        }
        List<RecordRef> batchRefs = batches.stream().flatMap(batch -> batch.refs().stream()).toList();
        List<RecordRef> lineRefs = deposits.stream().map(deposit -> deposit.line().ref()).toList();
        results.add(discrepancy(DiscrepancyType.AMBIGUOUS_DEPOSIT, Leg.SETTLEMENT,
                keyOf(Stream.concat(batchRefs.stream(), lineRefs.stream()).toList()), reason,
                sum(batches.stream().map(Batch::expectedDeposit).toList(), currency),
                sum(deposits.stream().map(Deposit::amount).toList(), currency), batchRefs, lineRefs, effects,
                latest(Stream.concat(batches.stream().map(Batch::lastDate), deposits.stream().map(d -> d.line().date())).toList())));
    }

    /** The processor's stated payout should equal the net of the entries it assigns to that payout. */
    private void checkComposition(Batch batch, String groupKey, LocalDate date) {
        if (batch.payout() == null || batch.payout().amount() == null) {
            return;
        }
        Payout payout = batch.payout();
        Money stated = payout.amount();
        if (batch.entries().isEmpty()) {
            if (entriesCovered.around(batch.date()).isPresent() && !withoutPayoutIds.contains(batch.currency())) {
                results.add(discrepancy(DiscrepancyType.PAYOUT_COMPOSITION, Leg.SETTLEMENT, batch.key(),
                        "The processor paid out " + stated + ", but no entry carries this payout id, so its make-up cannot be checked.",
                        null, stated, List.of(), List.of(payout.ref()), List.of(), date));
            }
            return;
        }
        Money itemised = batch.ledgerAmount();
        if (!itemised.equals(stated)) {
            Money difference = itemised.minus(stated);
            String reason = "The " + plural(batch.entries().size(), "entry") + " of payout " + payout.payoutId() + " net to "
                    + itemised + ", but the processor reports a payout of " + stated + ". "
                    + difference.magnitude()
                    + (difference.minor() > 0 ? " was held back or is not itemised." : " is not explained by any imported entry.");
            results.add(discrepancy(DiscrepancyType.PAYOUT_COMPOSITION, Leg.SETTLEMENT, batch.key(), reason, itemised, stated,
                    batch.entries().stream().map(Entry::ref).toList(), List.of(payout.ref()),
                    List.of(new Effect(groupKey, difference, date)), date));
        }
    }

    private void checkTiming(String key, Batch batch, List<Deposit> deposits) {
        LocalDate due = lastExpectedDay(batch);
        for (Deposit deposit : deposits) {
            LocalDate arrived = deposit.line().date();
            if (arrived.isBefore(batch.date()) || arrived.isAfter(due)) {
                String reason = "Payout " + batch.payout().payoutId() + " is dated " + batch.date() + " and was due by " + due + ". The bank booked it on "
                        + arrived + (arrived.isAfter(due) ? ", which is late." : ", before the processor sent it.");
                results.add(discrepancy(DiscrepancyType.DEPOSIT_TIMING, Leg.SETTLEMENT,
                        key + ":" + deposit.line().ref(), reason, batch.expectedDeposit(), deposit.amount(), batch.refs(),
                        List.of(deposit.line().ref()), List.of(), arrived));
            }
        }
    }

    private DateRange window(Batch batch) {
        return new DateRange(batch.date(), lastExpectedDay(batch));
    }

    private boolean inWindow(Batch batch, Deposit deposit) {
        return window(batch).contains(deposit.line().date());
    }

    private LocalDate lastExpectedDay(Batch batch) {
        return lastExpectedDays.computeIfAbsent(batch.date(),
                date -> rules.calendar().plus(date, rules.settlementDays()));
    }

    private boolean separated(Batch batch, Deposit deposit) {
        return batch.refs().stream()
                .anyMatch(ref -> ledger.separations().contains(new Separation(ref, deposit.line().ref())));
    }

    private static MatchGroup single(Deposit deposit, State state, String reason) {
        return new MatchGroup(groupKey(deposit), Leg.SETTLEMENT, deposit.amount().currency(), state, MatchRule.UNMATCHED,
                reason, List.of(new Member(deposit.line().ref(), deposit.amount().negated())), deposit.line().date(), null);
    }

    private static String groupKey(List<Batch> batches, List<Deposit> deposits) {
        return batches.isEmpty() ? groupKey(deposits.getFirst())
                : batches.stream().min(Comparator.comparing(b -> b.payout() == null ? Long.MAX_VALUE : b.payout().id()))
                        .orElseThrow().key();
    }

    private static String groupKey(Deposit deposit) {
        return "bank:" + deposit.line().id();
    }
}
