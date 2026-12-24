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
import java.util.Objects;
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

    private static final String NEWER_EXPORT = " A newer export of the processor entries from those days will tell.";

    private record Solution(List<Batch> batches, List<Deposit> deposits, int candidates) {

        List<Object> parts() {
            return Stream.<Object>concat(batches.stream(), deposits.stream()).toList();
        }
    }

    /**
     * One day's entries for which the files leave open in which payout they are.
     *
     * @param payoutDates when that payout can have been sent. If the file has payout ids, this starts where the file ends,
     *                    since a payout from before would have been named.
     */
    private record OpenDay(Batch day, DateRange payoutDates) {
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
    private final List<OpenDay> openDays = new ArrayList<>();
    /** Open days that may be in a payout of the report, which does not cover all the dates in question. */
    private final List<OpenDay> perhapsReported = new ArrayList<>();
    /** Dates on which money may arrive that no file explains yet, by currency. */
    private final Map<String, List<DateRange>> unexplainedArrivals = new HashMap<>();
    /** Currencies in which some entries come from a file without payout ids. */
    private final Set<String> withoutPayoutIds;
    private final Map<RecordRef, Set<RecordRef>> undone = new HashMap<>();
    private final Map<String, Periods> processorCovered = new HashMap<>();
    private final Map<String, Periods> entriesCovered = new HashMap<>();
    private final Map<String, Periods> payoutsCovered = new HashMap<>();
    private final Map<String, Periods> bankCovered = new HashMap<>();

    SettlementMatcher(Ledger ledger, Results results) {
        this.ledger = ledger;
        this.rules = ledger.rules();
        this.results = results;
        this.payouts = withoutBareNames(ledger);
        this.withoutPayoutIds = ledger.entries().stream().filter(entry -> !entry.payoutKnown()).map(Entry::currency).collect(Collectors.toSet());
        for (Separation pair : ledger.separations()) {
            undone.computeIfAbsent(pair.first(), ref -> new HashSet<>()).add(pair.second());
            undone.computeIfAbsent(pair.second(), ref -> new HashSet<>()).add(pair.first());
        }
        buildBatches();
    }

    void run() {
        readBankLines();
        applyManualLinks();
        matchByReference();
        matchByAmount(MatchRule.PARTIAL_REFERENCE, this::window);
        matchByAmount(MatchRule.AMOUNT_IN_WINDOW, this::window);
        matchDaysThatNoPayoutTook();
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
        for (Entry entry : ledger.entries()) {
            Payout payout = payoutById.get(entry.payoutRef());
            if (payout != null && payout.currency().equals(entry.currency())) {
                byPayout.computeIfAbsent(payout.payoutId(), id -> new ArrayList<>()).add(entry);
            } else if (!linkedByHand.contains(entry.ref())) {
                unpaid.computeIfAbsent(new Day(entry.currency(), entry.date()), day -> new ArrayList<>()).add(entry);
            }
        }
        payouts.forEach(payout -> addBatch(Batch.ofPayout(payout, byPayout.getOrDefault(payout.payoutId(), List.of()))));
        List<Payout> withoutEntries = payouts.stream().filter(payout -> payout.date() != null && !byPayout.containsKey(payout.payoutId())).toList();
        unpaid.values().forEach(entries -> placeDay(Batch.ofUnpaidDay(entries), withoutEntries));
    }

    /**
     * Entries without a payout id were not paid out, or their file does not say so. In the second case they may be in a
     * payout of the report, and counting both would count the money twice. The report speaks only for the dates it covers.
     */
    private void placeDay(Batch day, List<Payout> withoutEntries) {
        LocalDate due = lastPayoutDay(day);
        LocalDate listedUntil = listedUntil(day);
        if (day.payoutKnown() && listedUntil.isAfter(due)) {
            addBatch(day);
            return;
        }
        OpenDay open = new OpenDay(day, new DateRange(day.payoutKnown() ? listedUntil : day.date(), due));
        openDays.add(open);
        Periods reported = payoutsCovered.computeIfAbsent(day.currency(), currency -> ledger.coverage().of(RecordKind.PAYOUT, currency, rules.calendar()));
        boolean inReport = day.payoutKnown()
                ? withoutEntries.stream().anyMatch(payout -> payout.currency().equals(day.currency()) && open.payoutDates().contains(payout.date()))
                : reported.overlap(open.payoutDates());
        if (!inReport) {
            addBatch(day);
            if (day.payoutKnown()) {
                expectArrivals(open);
            }
        } else if (reported.cover(open.payoutDates())) {
            leaveOut(day);
        } else {
            perhapsReported.add(open);
        }
    }

    private void leaveOut(Batch day) {
        day.entries().forEach(entry -> results.leaveOut(entry.ref()));
    }

    private void expectArrivals(OpenDay open) {
        unexplainedArrivals.computeIfAbsent(open.day().currency(), currency -> new ArrayList<>()).add(new DateRange(open.payoutDates().first(),
                rules.calendar().plus(open.payoutDates().last(), rules.settlementDays())));
    }

    private LocalDate lastPayoutDay(Batch day) {
        return rules.calendar().plus(day.date(), rules.payoutDays());
    }

    /** How far the file runs that has the latest news of this day's entries. */
    private LocalDate listedUntil(Batch day) {
        return ledger.coverage().payoutIdsListedUntil(day.date(), day.currency()).orElse(day.date());
    }

    /**
     * Whether entries of an open day may belong to this payout, so that its entries do not have to add up yet. If a file
     * with payout ids names this payout and leaves other entries blank, those are not in it.
     */
    private boolean mayLackEntries(Batch batch) {
        DateRange sent = new DateRange(batch.date(), batch.payout().date() != null ? batch.date() : lastPayoutDay(batch));
        return openDays.stream().anyMatch(open -> open.day().currency().equals(batch.currency()) && open.payoutDates().overlaps(sent)
                && (!open.day().payoutKnown() || batch.entries().stream().allMatch(entry -> entry.date().isAfter(open.payoutDates().first()))));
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
        // If several lines name one payout, which of them is shown with it must not depend on the order of the files.
        otherCurrency.entrySet().stream().sorted(Map.Entry.comparingByKey(Comparator.comparing((Deposit deposit) -> deposit.line().date())
                .thenComparing(deposit -> deposit.amount().minor()))).forEach(named -> reportOtherCurrency(named.getKey(), named.getValue()));
    }

    /**
     * A bank reference can be the shop's name on the statement and stand on every line. If one line has the exact amount of
     * the payout, others that have only that in common with it are taken for lines that name nothing.
     * Those that do not look like the processor's are left out, as other such lines are.
     */
    private List<Deposit> withoutChanceNames(List<Batch> named, List<Deposit> naming) {
        Money expected = named.getFirst().expectedDeposit();
        if (named.size() > 1 || naming.stream().noneMatch(deposit -> deposit.amount().equals(expected))
                || sum(naming.stream().map(Deposit::amount).toList(), expected.currency()).equals(expected)) {
            return naming;
        }
        Map<Boolean, List<Deposit>> byChance = naming.stream()
                .collect(Collectors.partitioningBy(deposit -> deposit.hits().onlyLoose() && !deposit.amount().equals(expected)));
        for (Deposit deposit : byChance.get(true)) {
            if (looksLikeProcessor(deposit.line())) {
                openDeposits.put(deposit.line().id(), new Deposit(deposit.line(), PayoutReferences.Hits.NONE));
            } else {
                openDeposits.remove(deposit.line().id());
                results.leaveOut(deposit.line().ref());
            }
        }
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

    /** What the payouts of the report leave over may still show that a day was paid out before or after the dates it covers. */
    private void matchDaysThatNoPayoutTook() {
        perhapsReported.forEach(open -> addBatch(open.day()));
        matchByAmount(MatchRule.AMOUNT_IN_WINDOW, this::window);
        for (OpenDay open : perhapsReported) {
            if (openBatches.remove(open.day())) {
                leaveOut(open.day());
                expectArrivals(open);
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
        Map<Batch, List<Deposit>> naming = new LinkedHashMap<>();
        for (Deposit deposit : openDeposits.values()) {
            if (deposit.hits().shortened().size() != 1) {
                continue;
            }
            Batch batch = batchByRecord.get(new RecordRef(RecordKind.PAYOUT, deposit.hits().shortened().iterator().next()));
            if (openBatches.contains(batch) && plausiblePart(batch, deposit)) {
                naming.computeIfAbsent(batch, named -> new ArrayList<>()).add(deposit);
            }
        }
        naming.forEach((batch, deposits) -> {
            if (!openBatches.contains(batch)) {
                return;
            }
            String reason = (deposits.size() == 1 ? "The bank line carries" : deposits.size() + " bank lines carry")
                    + " the start of the reference of " + batch.describe() + ", which fits no other payout.";
            Set<Batch> rivals = new LinkedHashSet<>();
            if (!sum(deposits.stream().map(Deposit::amount).toList(), batch.currency()).equals(batch.expectedDeposit())) {
                deposits.forEach(deposit -> rivals.addAll(withTheExactAmountOf(deposit)));
                rivals.remove(batch);
            }
            if (rivals.isEmpty()) {
                settle(MatchRule.PARTIAL_REFERENCE_ONLY, reason, null, List.of(batch), deposits);
            } else {
                reportContradiction(reason, List.of(batch), deposits, rivals);
            }
        });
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
        Optional<String> openQuestion = Optional.empty();
        if (surplus.minor() != 0 && rule != MatchRule.MANUAL && batches.size() == 1 && isPartialSum(batches.getFirst())) {
            openQuestion = Optional.of(" The bank received " + received + " and the entries of the payout net to " + expected + "." + NEWER_EXPORT);
        } else if (surplus.minor() != 0) {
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
        for (Batch batch : batches) {
            Optional<String> composition = checkComposition(batch, key, date);
            openQuestion = composition.isPresent() ? composition : openQuestion;
        }
        boolean settled = members.stream().map(Member::amount).reduce(Money::plus).orElseThrow().minor() == 0
                && surplus.minor() == 0;
        results.add(group(key, currency, settled ? State.MATCHED : State.DISCREPANT, rule, reason, openQuestion, members, date, link));
    }

    /** With an open question the group waits. Its discrepancies, if any, explain only a part of its balance. */
    private static MatchGroup group(String key, String currency, State state, MatchRule rule, String reason, Optional<String> openQuestion,
                                    List<Member> members, LocalDate date, Long link) {
        return new MatchGroup(key, Leg.SETTLEMENT, currency, openQuestion.isPresent() ? State.WAITING : state, rule,
                reason + openQuestion.orElse(""), members, date, link);
    }

    /** Nobody stated the amount of the payout, and some of its entries may not be known as such yet. */
    private boolean isPartialSum(Batch batch) {
        return batch.payout() != null && batch.payout().amount() == null && mayLackEntries(batch);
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
            LocalDate due = lastPayoutDay(batch);
            String entries = plural(batch.entries().size(), "processor entry") + " of " + batch.date();
            boolean unpaid;
            if (batch.payoutKnown()) {
                LocalDate listedUntil = listedUntil(batch);
                unpaid = listedUntil.isAfter(due);
                reason = entries + " had no payout " + (unpaid
                        ? rules.payoutDays() + " business days later. The processor records run to " + listedUntil + "."
                        : "at the time of the export. The file runs to " + listedUntil + ", and a payout is due by " + due + "."
                                + NEWER_EXPORT);
            } else {
                LocalDate arrival = rules.calendar().plus(due, rules.settlementDays());
                Periods bank = bankCovered(batch.currency());
                unpaid = bank.beyond(batch.date(), arrival).isPresent();
                reason = "The processor's file does not say when it paid out " + entries + ". "
                        + (bank.isEmpty() ? "No " + batch.currency() + " bank statement has been imported yet."
                        : "The imported " + batch.currency() + " bank statement covers " + bank + (unpaid ? " and has no line that fits."
                        : ", and not all of " + batch.date() + " to " + arrival + "."));
            }
            state = unpaid ? State.DISCREPANT : State.WAITING;
            if (unpaid) {
                results.add(discrepancy(DiscrepancyType.NOT_PAID_OUT, Leg.SETTLEMENT, batch.key(),
                        reason + notes.getOrDefault(batch, ""), expected, null, batch.refs(), List.of(),
                        List.of(new Effect(batch.key(), expected, date)), date));
            }
        } else if (isPartialSum(batch) && openDeposits.values().stream()
                .anyMatch(deposit -> plausiblePart(batch, deposit) && deposit.mayBelongTo(batch))) {
            state = State.WAITING;
            reason = "The entries of payout " + batch.payout().payoutId() + " net to " + expected + ". No bank line has that amount, but one without a "
                    + "match may be this payout with further entries." + NEWER_EXPORT;
        } else {
            LocalDate due = lastExpectedDay(batch);
            Periods bank = bankCovered(batch.currency());
            Optional<DateRange> covered = bank.beyond(due, due);
            state = covered.isPresent() ? State.DISCREPANT : State.WAITING;
            String statement = "The imported " + batch.currency() + " bank statement covers ";
            String undoneMatches = undoneMatches(batch);
            reason = "Payout " + batch.payout().payoutId() + " was due at the bank by " + due + ". "
                    + (bank.isEmpty() ? "No " + batch.currency() + " bank statement has been imported yet."
                    : covered.map(range -> statement + range + " and has no " + (undoneMatches.isEmpty() ? "" : "other ") + "line for it." + (rules.calendar().plus(batch.date(), 1)
                            .isBefore(range.first()) ? " It may have arrived before " + range.first() + ", when the statement starts." : ""))
                            .orElseGet(() -> statement + bank + ", which leaves " + due + " open.")) + undoneMatches;
            if (covered.isPresent()) {
                results.add(discrepancy(DiscrepancyType.MISSING_DEPOSIT, Leg.SETTLEMENT, batch.key(),
                        reason + notes.getOrDefault(batch, ""), expected, null, batch.refs(), List.of(),
                        List.of(new Effect(batch.key(), expected, date)), date));
            }
        }
        results.add(group(batch.key(), batch.currency(), state, rule, reason, checkComposition(batch, batch.key(), date), batch.members(), date, null));
    }

    private Periods bankCovered(String currency) {
        return bankCovered.computeIfAbsent(currency, of -> ledger.coverage().of(RecordKind.BANK_LINE, of, rules.calendar()));
    }

    private Periods processorCovered(String currency) {
        return processorCovered.computeIfAbsent(currency, of -> ledger.coverage().ofProcessor(of, rules.calendar()));
    }

    private Periods entriesCovered(String currency) {
        return entriesCovered.computeIfAbsent(currency, of -> ledger.coverage().of(RecordKind.ENTRY, of, rules.calendar()));
    }

    private void judgeUnmatched(Deposit deposit) {
        BankLine line = deposit.line();
        String currency = line.amount().currency();
        boolean mayBeExplainedLater = unexplainedArrivals.getOrDefault(currency, List.of()).stream()
                .anyMatch(dates -> dates.contains(line.date()));
        Periods known = mayBeExplainedLater ? payoutsCovered.get(currency) : processorCovered(currency);
        Optional<DateRange> covered = known.around(line.date());
        String reason;
        if (covered.isPresent()) {
            LocalDate first = covered.get().first();
            String undoneMatches = undoneMatches(deposit);
            reason = (deposit.hits().isEmpty() ? naming(line) + " names no payout, and no " + (undoneMatches.isEmpty() ? "" : "other ")
                    + "open payout of this amount fits the date."
                    : "Its reference fits a payout that is settled by another line, separated by hand or outside the window.")
                    + (line.date().isAfter(rules.calendar().plus(first, rules.settlementDays())) ? ""
                    : " It may settle a payout from before " + first + ", when the processor records start.")
                    + undoneMatches + notes.getOrDefault(deposit, "");
            results.add(discrepancy(DiscrepancyType.UNEXPECTED_DEPOSIT, Leg.SETTLEMENT, groupKey(deposit), reason, null,
                    line.amount(), List.of(), List.of(line.ref()),
                    List.of(new Effect(groupKey(deposit), line.amount().negated(), line.date())), line.date()));
        } else {
            reason = mayBeExplainedLater ? "It may pay out entries that have no payout id in the imported files." + NEWER_EXPORT
                    : known.isEmpty() ? "No " + currency + " processor records have been imported yet."
                    : "The imported " + currency + " processor records cover " + known + ", which leaves " + line.date() + " open.";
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
        results.add(group(batch.key(), batch.currency(), State.DISCREPANT, MatchRule.UNMATCHED, reason,
                checkComposition(batch, batch.key(), date), batch.members(), batch.lastDate(), null));
        results.add(single(deposit, State.DISCREPANT, reason));
    }

    private void reportAmbiguity(List<Batch> batches, List<Deposit> deposits, String reason) {
        String currency = batches.getFirst().currency();
        List<Effect> effects = new ArrayList<>();
        for (Batch batch : batches) {
            openBatches.remove(batch);
            effects.add(new Effect(batch.key(), batch.expectedDeposit(), batch.lastDate()));
            results.add(group(batch.key(), currency, State.DISCREPANT, MatchRule.UNMATCHED, reason,
                    checkComposition(batch, batch.key(), batch.lastDate()), batch.members(), batch.lastDate(), null));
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

    /**
     * The processor's stated payout should equal the net of the entries it assigns to that payout.
     *
     * @return what to say if that cannot be judged yet
     */
    private Optional<String> checkComposition(Batch batch, String groupKey, LocalDate date) {
        if (batch.payout() == null || batch.payout().amount() == null) {
            return Optional.empty();
        }
        Payout payout = batch.payout();
        Money stated = payout.amount();
        if (batch.entries().isEmpty()) {
            if (entriesCovered(batch.currency()).around(batch.date()).isPresent() && !withoutPayoutIds.contains(batch.currency()) && !mayLackEntries(batch)) {
                results.add(discrepancy(DiscrepancyType.PAYOUT_COMPOSITION, Leg.SETTLEMENT, batch.key(),
                        "The processor paid out " + stated + ", but no entry carries this payout id, so its make-up cannot be checked.",
                        null, stated, List.of(), List.of(payout.ref()), List.of(), date));
            }
            return Optional.empty();
        }
        Money itemised = batch.ledgerAmount();
        if (!itemised.equals(stated) && mayLackEntries(batch)) {
            return Optional.of(" The processor reports a payout of " + stated + ", and its entries net to " + itemised + ". The difference of "
                    + itemised.minus(stated).magnitude() + " may be entries that had no payout id when they were exported." + NEWER_EXPORT);
        }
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
        return Optional.empty();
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

    private String undoneMatches(Batch batch) {
        Set<RecordRef> partners = batch.refs().stream().flatMap(ref -> undone.getOrDefault(ref, Set.of()).stream()).collect(Collectors.toSet());
        return partners.isEmpty() ? "" : describeUndone(ledger.bankLines().stream().filter(line -> partners.contains(line.ref()))
                .map(line -> "the bank line of " + line.date() + " over " + line.amount()));
    }

    private String undoneMatches(Deposit deposit) {
        return describeUndone(undone.getOrDefault(deposit.line().ref(), Set.of()).stream().map(batchByRecord::get)
                .filter(Objects::nonNull).map(Batch::describe));
    }

    private static String describeUndone(Stream<String> partners) {
        String names = partners.distinct().sorted().collect(Collectors.joining(" and "));
        return names.isEmpty() ? "" : " A match with " + names + " was undone by hand.";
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
