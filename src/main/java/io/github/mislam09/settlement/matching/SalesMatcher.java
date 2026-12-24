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
import java.time.Duration;
import java.time.LocalDate;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeSet;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.util.stream.Stream;

/** Matches the shop's sales to the processor's charges, and refunds and chargebacks to the charge they undo. */
final class SalesMatcher {

    /** Sales and charges put together, before their amounts are judged. */
    private record Order(MatchRule rule, String reason, Long link, List<Sale> sales, List<Entry> charges,
                         List<Entry> returns) {

        Order(MatchRule rule, String reason, Long link, List<Sale> sales, List<Entry> charges) {
            this(rule, reason, link, sales, charges, new ArrayList<>());
        }

        String currency() {
            return sales.isEmpty() ? charges.getFirst().currency() : sales.getFirst().amount().currency();
        }

        String describe() {
            return Stream.concat(sales.stream().map(sale -> "sale " + sale.orderId()),
                    Stream.concat(charges.stream(), returns.stream()).map(entry -> "entry " + entry.entryId())).collect(Collectors.joining(", "));
        }

        String key() {
            return sales.isEmpty() ? groupKey(charges.getFirst()) : groupKey(sales.getFirst());
        }
    }

    private record OtherCurrency(Sale sale, Entry charge) {
    }

    private static final Pattern AROUND = Pattern.compile("^[^\\p{L}\\p{N}]+|[^\\p{L}\\p{N}]+$");
    /** A window of up to 24 hours can touch a third date when a day is short because the clocks change. */
    private static final int MOST_DAYS_APART = 2;

    private final Ledger ledger;
    private final Rules rules;
    private final Results results;
    private final Map<Long, Sale> openSales = new LinkedHashMap<>();
    private final Map<Long, Entry> openCharges = new LinkedHashMap<>();
    private final List<Order> orders = new ArrayList<>();
    private final Periods salesCovered;
    private final Periods processorCovered;

    SalesMatcher(Ledger ledger, Results results) {
        this.ledger = ledger;
        this.rules = ledger.rules();
        this.results = results;
        this.salesCovered = ledger.coverage().of(RecordKind.SALE, rules.calendar());
        this.processorCovered = ledger.coverage().of(RecordKind.ENTRY, rules.calendar());
        ledger.sales().forEach(sale -> openSales.put(sale.id(), sale));
        ledger.entries().stream().filter(e -> e.type() == EntryType.CHARGE)
                .forEach(charge -> openCharges.put(charge.id(), charge));
    }

    void run() {
        applyManualLinks();
        leaveOutOfflineSales();
        List<OtherCurrency> otherCurrency = matchByReference();
        List<Pairing.Component<Sale, Entry>> ambiguous = matchByAmountAndTime();
        openCharges.values().forEach(charge ->
                orders.add(new Order(MatchRule.UNMATCHED, unmatchedReason(charge), null, List.of(), List.of(charge))));

        attachReturns();
        orders.forEach(order -> whileJudging(order::describe, () -> judge(order)));
        otherCurrency.forEach(this::reportOtherCurrency);
        ambiguous.forEach(this::reportAmbiguity);
        openSales.values().forEach(this::judgeUnmatchedSale);
        ledger.entries().forEach(this::checkArithmetic);
    }

    private void applyManualLinks() {
        for (ManualLink link : ledger.links()) {
            if (link.leg() != Leg.SALES) {
                continue;
            }
            List<Sale> sales = take(openSales, link, RecordKind.SALE);
            List<Entry> charges = take(openCharges, link, RecordKind.ENTRY);
            orders.add(new Order(MatchRule.MANUAL, link.reason(), link.id(), sales, charges));
        }
    }

    private static <T> List<T> take(Map<Long, T> open, ManualLink link, RecordKind kind) {
        return link.records().stream().filter(ref -> ref.kind() == kind).sorted()
                .map(ref -> open.remove(ref.id())).toList();
    }

    private void leaveOutOfflineSales() {
        openSales.values().removeIf(sale -> {
            boolean offline = sale.tender() != null
                    && rules.offlineTenders().contains(sale.tender().toLowerCase(Locale.ROOT));
            if (offline) {
                results.leaveOut(sale.ref());
            }
            return offline;
        });
    }

    private List<OtherCurrency> matchByReference() {
        Map<String, List<Sale>> byOrderId = openSales.values().stream()
                .collect(Collectors.groupingBy(Sale::orderId));
        Map<String, List<Sale>> byBareOrderId = openSales.values().stream()
                .collect(Collectors.groupingBy(sale -> bare(sale.orderId())));
        Map<String, List<Sale>> byLooseOrderId = openSales.values().stream()
                .collect(Collectors.groupingBy(sale -> PayoutReferences.normalise(sale.orderId())));
        Map<String, List<Sale>> byPaymentRef = openSales.values().stream().filter(s -> s.paymentRef() != null)
                .collect(Collectors.groupingBy(Sale::paymentRef));

        Map<Sale, List<Entry>> charged = new LinkedHashMap<>();
        List<OtherCurrency> otherCurrency = new ArrayList<>();
        for (Entry charge : openCharges.values()) {
            Stream<List<Sale>> named = charge.orderRef() == null
                    ? Stream.of(byPaymentRef.getOrDefault(charge.entryId(), List.of()))
                    : Stream.of(byOrderId.getOrDefault(charge.orderRef(), List.of()),
                            byBareOrderId.getOrDefault(bare(charge.orderRef()), List.of()),
                            // Punctuation inside a number may matter, as in 1-234 and 12-34, so the amount must agree too.
                            byLooseOrderId.getOrDefault(PayoutReferences.normalise(charge.orderRef()), List.of()).stream()
                                    .filter(sale -> sale.amount().equals(charge.gross())).toList(),
                            byPaymentRef.getOrDefault(charge.entryId(), List.of()));
            named.filter(sales -> sales.size() == 1).map(List::getFirst)
                    .filter(sale -> !separated(sale, charge)).findFirst().ifPresent(sale -> {
                        if (sale.amount().currency().equals(charge.currency())) {
                            charged.computeIfAbsent(sale, s -> new ArrayList<>()).add(charge);
                        } else {
                            otherCurrency.add(new OtherCurrency(sale, charge));
                        }
                    });
        }
        // A sale that also has a charge in its own currency is settled by that one.
        otherCurrency.removeIf(pair -> charged.containsKey(pair.sale()));
        Set<Long> paired = new HashSet<>();
        otherCurrency.removeIf(pair -> !paired.add(pair.sale().id()));
        otherCurrency.forEach(pair -> {
            openSales.remove(pair.sale().id());
            openCharges.remove(pair.charge().id());
        });
        charged.forEach((sale, charges) -> {
            openSales.remove(sale.id());
            charges.forEach(charge -> openCharges.remove(charge.id()));
            orders.add(new Order(MatchRule.REFERENCE, namedBy(sale, charges), null, List.of(sale), charges));
        });
        return otherCurrency;
    }

    private static String namedBy(Sale sale, List<Entry> charges) {
        List<String> reasons = new ArrayList<>();
        long exact = charges.stream().filter(charge -> sale.orderId().equals(charge.orderRef())).count();
        if (exact > 0) {
            reasons.add((exact == 1 ? "The charge carries" : exact + " charges carry") + " order " + sale.orderId() + ".");
        }
        for (Entry charge : charges) {
            String named = charge.orderRef();
            if (sale.orderId().equals(named)) {
                continue;
            }
            if (named != null && bare(named).equals(bare(sale.orderId()))) {
                reasons.add("Charge " + charge.entryId() + " carries order " + named + ", which is " + sale.orderId()
                        + " apart from case and surrounding symbols.");
            } else if (charge.entryId().equals(sale.paymentRef())) {
                reasons.add("The sale names charge " + charge.entryId() + " as its payment.");
            } else {
                reasons.add("Charge " + charge.entryId() + " carries order " + named + ". The sale is " + sale.orderId()
                        + ", which has the same letters and digits and the same amount.");
            }
        }
        return String.join(" ", reasons);
    }

    /** Shops and processors differ in case and in what they put around an order number, as in #1001. */
    private static String bare(String orderId) {
        String bare = AROUND.matcher(orderId).replaceAll("").toUpperCase(Locale.ROOT);
        return bare.isEmpty() ? orderId : bare;
    }

    /** Only for records without a reference. A reference that points elsewhere is never overruled by an amount. */
    private List<Pairing.Component<Sale, Entry>> matchByAmountAndTime() {
        List<Sale> sales = openSales.values().stream().filter(sale -> sale.paymentRef() == null).toList();
        List<Entry> charges = openCharges.values().stream().filter(charge -> charge.orderRef() == null).toList();
        List<Pairing.Component<Sale, Entry>> ambiguous = new ArrayList<>();
        for (var component : Pairing.components(sales, charges, Sale::amount, Entry::gross,
                sale -> new DateRange(sale.date().minusDays(MOST_DAYS_APART), sale.date().plusDays(MOST_DAYS_APART)), Entry::date,
                (sale, charge) -> closeInTime(sale, charge) && !separated(sale, charge))) {
            component.left().forEach(sale -> openSales.remove(sale.id()));
            component.right().forEach(charge -> openCharges.remove(charge.id()));
            if (component.isOnlyChoice()) {
                matchOnlyChoice(component, closeness(component.left().getFirst(), component.right().getFirst()));
                continue;
            }
            for (var tie : byDay(component)) {
                if (tie.isOnlyChoice()) {
                    matchOnlyChoice(tie, "on " + tie.left().getFirst().date());
                } else {
                    ambiguous.add(tie);
                }
            }
        }
        return ambiguous;
    }

    private void matchOnlyChoice(Pairing.Component<Sale, Entry> pair, String where) {
        String reason = "The only sale and the only charge of " + pair.left().getFirst().amount() + " " + where
                + ". The charge carries no order number.";
        orders.add(new Order(MatchRule.AMOUNT_IN_WINDOW, reason, null, pair.left(), pair.right()));
    }

    /**
     * Without times, every day is close to the next, and a price that sells daily would become one tie that never
     * ends. The same day is better evidence than the day after, so each day is judged by itself. A day is joined to
     * its neighbours if it has records on one side only, or a pair that a person has separated, because what
     * settles those can only be found there.
     */
    private List<Pairing.Component<Sale, Entry>> byDay(Pairing.Component<Sale, Entry> tie) {
        if (tie.left().stream().anyMatch(sale -> sale.at() != null) && tie.right().stream().anyMatch(charge -> charge.at() != null)) {
            return List.of(tie);
        }
        Map<LocalDate, List<Sale>> sales = tie.left().stream().collect(Collectors.groupingBy(Sale::date));
        Map<LocalDate, List<Entry>> charges = tie.right().stream().collect(Collectors.groupingBy(Entry::date));
        DisjointSets<LocalDate> days = new DisjointSets<>();
        Set<LocalDate> all = new TreeSet<>(sales.keySet());
        all.addAll(charges.keySet());
        for (LocalDate day : all) {
            days.union(day, day);
            boolean complete = sales.containsKey(day) && charges.containsKey(day) && sales.get(day).stream()
                    .noneMatch(sale -> charges.get(day).stream().anyMatch(charge -> separated(sale, charge)));
            if (!complete) {
                Stream.of(day.minusDays(1), day.plusDays(1)).filter(all::contains).forEach(next -> days.union(day, next));
            }
        }
        return all.stream().collect(Collectors.groupingBy(days::find, LinkedHashMap::new, Collectors.toList())).values().stream()
                .map(joined -> new Pairing.Component<>(
                        joined.stream().flatMap(day -> sales.getOrDefault(day, List.of()).stream()).toList(),
                        joined.stream().flatMap(day -> charges.getOrDefault(day, List.of()).stream()).toList())).toList();
    }

    private boolean closeInTime(Sale sale, Entry charge) {
        if (sale.at() == null || charge.at() == null) {
            return Math.abs(ChronoUnit.DAYS.between(sale.date(), charge.date())) <= 1;
        }
        return Duration.between(sale.at(), charge.at()).abs().compareTo(rules.saleWindow()) <= 0;
    }

    private String closeness(Sale sale, Entry charge) {
        return sale.at() == null || charge.at() == null ? "within a day of each other"
                : "within " + rules.saleWindow().toMinutes() + " minutes of each other";
    }

    private boolean separated(Sale sale, Entry charge) {
        return ledger.separations().contains(new Separation(sale.ref(), charge.ref()));
    }

    private void attachReturns() {
        Map<String, Entry> chargeById = new HashMap<>();
        Map<String, List<Entry>> chargesByOrder = new HashMap<>();
        ledger.entries().stream().filter(e -> e.type() == EntryType.CHARGE).forEach(charge -> {
            chargeById.put(charge.entryId(), charge);
            if (charge.orderRef() != null) {
                chargesByOrder.computeIfAbsent(charge.orderRef(), order -> new ArrayList<>()).add(charge);
            }
        });
        Map<Long, Order> orderByCharge = new HashMap<>();
        orders.forEach(order -> order.charges().forEach(charge -> orderByCharge.put(charge.id(), order)));

        // An order can be paid in several charges, and a refund may name only the order. Those that name their charge go first.
        Map<Long, Long> returned = new HashMap<>();
        List<Entry> returns = ledger.entries().stream().filter(entry -> entry.type().isReturn() || entry.type() == EntryType.CHARGEBACK_REVERSAL)
                .sorted(Comparator.comparing((Entry entry) -> !chargeById.containsKey(entry.parentRef())).thenComparing(Entry::date).thenComparing(Entry::id))
                .toList();
        for (Entry entry : returns) {
            Entry charge = Optional.ofNullable(chargeById.get(entry.parentRef()))
                    .orElseGet(() -> chargeFor(entry, chargesByOrder.getOrDefault(entry.orderRef(), List.of()), returned));
            if (charge != null) {
                returned.merge(charge.id(), -entry.gross().minor(), Long::sum);
            }
            if (charge == null || !charge.currency().equals(entry.currency())) {
                reportReturnWithoutCharge(entry);
            } else if (orderByCharge.containsKey(charge.id())) {
                orderByCharge.get(charge.id()).returns().add(entry);
            }
        }
    }

    /** The first charge of the order that still has enough to return or, for a dispute that was won, enough to bring back. */
    private static Entry chargeFor(Entry entry, List<Entry> charges, Map<Long, Long> returned) {
        long amount = -entry.gross().minor();
        return charges.stream().filter(charge -> {
            long after = returned.getOrDefault(charge.id(), 0L) + amount;
            return charge.currency().equals(entry.currency()) && after >= 0 && after <= charge.gross().minor();
        }).findFirst().orElse(charges.isEmpty() ? null : charges.getFirst());
    }

    private void judge(Order order) {
        String currency = order.currency();
        Money sold = sum(order.sales().stream().map(Sale::amount).toList(), currency);
        List<Money> chargeAmounts = order.charges().stream().map(Entry::gross).toList();
        Money charged = sum(chargeAmounts, currency);

        List<Member> members = new ArrayList<>();
        order.sales().forEach(sale -> members.add(new Member(sale.ref(), sale.amount())));
        order.charges().forEach(charge -> members.add(new Member(charge.ref(), charge.gross().negated())));
        List<LocalDate> dates = new ArrayList<>();
        order.sales().forEach(sale -> dates.add(sale.date()));
        order.charges().forEach(charge -> dates.add(charge.date()));

        // A refund or chargeback first gives back whatever was charged beyond the sale. The rest is an ordinary
        // return. A dispute that the merchant wins brings the money back, and with it the surplus.
        Money surplus = charged.minus(sold);
        long disputed = 0;
        for (Entry entry : order.returns().stream().sorted(Comparator.comparing(Entry::date).thenComparing(Entry::id)).toList()) {
            long givenBack = entry.type().isReturn() ? Math.min(surplus.minor(), -entry.gross().minor())
                    : -Math.min(disputed, entry.gross().minor());
            if (entry.type().isReturn() ? givenBack > 0 : givenBack < 0) {
                members.add(new Member(entry.ref(), new Money(givenBack, currency)));
                dates.add(entry.date());
                surplus = surplus.minus(new Money(givenBack, currency));
                disputed += entry.type() == EntryType.REFUND ? 0 : givenBack;
            }
        }
        boolean corrected = members.size() > order.sales().size() + order.charges().size();
        LocalDate date = latest(dates);

        State state;
        String reason = order.reason();
        if (surplus.minor() == 0) {
            state = State.MATCHED;
            reason += corrected ? " The amount charged beyond the sale went back to the customer." : "";
        } else if (order.sales().isEmpty() && salesCovered.beyond(order.charges().getFirst().date(), order.charges().getFirst().date()).isEmpty()) {
            state = State.WAITING;
            reason = salesCovered.isEmpty() ? "No sales have been imported yet."
                    : "The imported sales cover " + salesCovered + ", which leaves " + order.charges().getFirst().date() + " open.";
        } else {
            state = State.DISCREPANT;
            DiscrepancyType type = order.sales().isEmpty() ? DiscrepancyType.CHARGE_WITHOUT_SALE
                    : surplus.minor() < 0 ? DiscrepancyType.PARTIAL_PAYMENT
                    : Results.isRepeat(chargeAmounts, surplus) ? DiscrepancyType.DUPLICATE_CHARGE
                    : DiscrepancyType.OVERCHARGED;
            results.add(discrepancy(type, Leg.SALES, order.key(), order.reason() + explain(type, sold, charged, surplus),
                    order.sales().isEmpty() ? null : sold, charged,
                    order.sales().stream().map(Sale::ref).toList(),
                    Stream.concat(order.charges().stream(), order.returns().stream()).map(Entry::ref).toList(),
                    List.of(new Effect(order.key(), surplus.negated(), date)), date));
        }
        results.add(new MatchGroup(order.key(), Leg.SALES, currency, state, order.rule(), reason, members, date,
                order.link()));
        checkReturns(order, charged);
    }

    private static String explain(DiscrepancyType type, Money sold, Money charged, Money surplus) {
        Money size = surplus.magnitude();
        return switch (type) {
            case PARTIAL_PAYMENT -> " The sale was " + sold + ", so " + size + " was never charged.";
            case DUPLICATE_CHARGE -> " The sale explains " + sold + " of the " + charged
                    + " charged. The remaining " + size + " repeats a charge and has not gone back to the customer.";
            case OVERCHARGED -> " The customer paid " + size + " more than the sale of " + sold
                    + ", and it has not gone back.";
            default -> "";
        };
    }

    private String unmatchedReason(Entry charge) {
        return charge.orderRef() == null
                ? "Charge " + charge.entryId() + " carries no order number, and no single sale has this amount at this time."
                : "Charge " + charge.entryId() + " names order " + charge.orderRef() + ", which is missing from the sales records or already settled by another charge.";
    }

    private void judgeUnmatchedSale(Sale sale) {
        boolean covered = processorCovered.beyond(sale.date(), sale.date()).isPresent();
        String reason;
        if (covered) {
            reason = "No charge carries order " + sale.orderId() + ", and no unreferenced charge has this amount at this time.";
            results.add(discrepancy(DiscrepancyType.SALE_NOT_CHARGED, Leg.SALES, groupKey(sale), reason,
                    sale.amount(), null, List.of(sale.ref()), List.of(),
                    List.of(new Effect(groupKey(sale), sale.amount(), sale.date())), sale.date()));
        } else {
            reason = processorCovered.isEmpty() ? "No processor records have been imported yet."
                    : "The imported processor records cover " + processorCovered + ", which leaves " + sale.date() + " open.";
        }
        results.add(single(sale, covered ? State.DISCREPANT : State.WAITING, reason));
    }

    private void reportOtherCurrency(OtherCurrency pair) {
        Sale sale = pair.sale();
        Entry charge = pair.charge();
        String reason = "Charge " + charge.entryId() + " names order " + sale.orderId() + " but is in "
                + charge.currency() + ", while the sale is in " + sale.amount().currency()
                + ". Amounts in different currencies are not compared.";
        LocalDate date = latest(List.of(sale.date(), charge.date()));
        results.add(single(sale, State.DISCREPANT, reason));
        results.add(single(charge, reason));
        results.add(discrepancy(DiscrepancyType.CURRENCY_MISMATCH, Leg.SALES, keyOf(List.of(sale.ref(), charge.ref())), reason,
                sale.amount(), charge.gross(), List.of(sale.ref()), List.of(charge.ref()),
                List.of(new Effect(groupKey(sale), sale.amount(), date),
                        new Effect(groupKey(charge), charge.gross().negated(), date)), date));
    }

    private void reportAmbiguity(Pairing.Component<Sale, Entry> component) {
        List<Sale> sales = component.left();
        List<Entry> charges = component.right();
        Money amount = sales.getFirst().amount();
        String reason = plural(sales.size(), "sale") + " and " + plural(charges.size(), "charge") + " of " + amount
                + " lie close together in time, and no reference tells them apart.";
        List<RecordRef> saleRefs = sales.stream().map(Sale::ref).toList();
        List<RecordRef> chargeRefs = charges.stream().map(Entry::ref).toList();
        List<Effect> effects = new ArrayList<>();
        sales.forEach(sale -> {
            results.add(single(sale, State.DISCREPANT, reason));
            effects.add(new Effect(groupKey(sale), sale.amount(), sale.date()));
        });
        charges.forEach(charge -> {
            results.add(single(charge, reason));
            effects.add(new Effect(groupKey(charge), charge.gross().negated(), charge.date()));
        });
        results.add(discrepancy(DiscrepancyType.AMBIGUOUS_CHARGE, Leg.SALES,
                keyOf(Stream.concat(saleRefs.stream(), chargeRefs.stream()).toList()), reason,
                sum(sales.stream().map(Sale::amount).toList(), amount.currency()),
                sum(charges.stream().map(Entry::gross).toList(), amount.currency()), saleRefs, chargeRefs, effects,
                latest(Stream.concat(sales.stream().map(Sale::date), charges.stream().map(Entry::date)).toList())));
    }

    /** Refunding a payment that is then charged back costs the merchant twice, so returns are capped by the charge. */
    private void checkReturns(Order order, Money charged) {
        List<Entry> returns = order.returns();
        Money returned = sum(returns.stream().map(e -> e.gross().negated()).toList(), charged.currency());
        if (returned.minor() <= charged.minor()) {
            return;
        }
        boolean disputed = returns.stream().anyMatch(e -> e.type() == EntryType.CHARGEBACK);
        String reason = charged + " was charged and " + returned + " went back to the customer."
                + (disputed ? " The payment was both refunded and charged back, or charged back for too much." : "");
        results.add(discrepancy(DiscrepancyType.OVER_REFUNDED, Leg.SALES, order.key(), reason, charged, returned,
                order.charges().stream().map(Entry::ref).toList(), returns.stream().map(Entry::ref).toList(),
                List.of(), latest(returns.stream().map(Entry::date).toList())));
    }

    private void reportReturnWithoutCharge(Entry entry) {
        String named = entry.parentRef() != null ? "names charge " + entry.parentRef()
                : entry.orderRef() != null ? "names order " + entry.orderRef() : "names no charge or order";
        String reason = entry.entryId() + " " + named + ", and the imported processor records, which cover " + processorCovered
                + ", hold no such charge in " + entry.currency() + ".";
        results.add(discrepancy(DiscrepancyType.RETURN_WITHOUT_CHARGE, Leg.SALES, groupKey(entry), reason, null,
                entry.gross(), List.of(), List.of(entry.ref()), List.of(), entry.date()));
    }

    private void checkArithmetic(Entry entry) {
        Money computed = entry.gross().minus(entry.fee());
        if (!computed.equals(entry.net())) {
            String reason = "Gross " + entry.gross() + " less fee " + entry.fee() + " is " + computed
                    + ", but the processor reports a net of " + entry.net() + ". Payouts are checked against the reported net.";
            results.add(discrepancy(DiscrepancyType.ENTRY_INCONSISTENT, Leg.SALES, groupKey(entry), reason, computed,
                    entry.net(), List.of(entry.ref()), List.of(), List.of(), entry.date()));
        }
    }

    private static MatchGroup single(Sale sale, State state, String reason) {
        return new MatchGroup(groupKey(sale), Leg.SALES, sale.amount().currency(), state, MatchRule.UNMATCHED, reason,
                List.of(new Member(sale.ref(), sale.amount())), sale.date(), null);
    }

    private static MatchGroup single(Entry charge, String reason) {
        return new MatchGroup(groupKey(charge), Leg.SALES, charge.currency(), State.DISCREPANT, MatchRule.UNMATCHED,
                reason, List.of(new Member(charge.ref(), charge.gross().negated())), charge.date(), null);
    }

    private static String groupKey(Sale sale) {
        return "sale:" + sale.id();
    }

    private static String groupKey(Entry entry) {
        return "charge:" + entry.id();
    }
}
