package io.github.mislam09.settlement.matching;

import io.github.mislam09.settlement.matching.Coverage.Source;
import io.github.mislam09.settlement.money.AmountParser;
import io.github.mislam09.settlement.money.AmountParser.DecimalStyle;
import io.github.mislam09.settlement.money.Money;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.function.Function;

/** Builds small ledgers. Amounts are strings such as "45.00", in USD unless another currency is set. */
final class LedgerBuilder {

    /** Thanksgiving 2026, a Thursday. */
    static final LocalDate HOLIDAY = LocalDate.parse("2026-11-26");

    private final List<Sale> sales = new ArrayList<>();
    private final List<Entry> entries = new ArrayList<>();
    private final List<Payout> payouts = new ArrayList<>();
    private final List<BankLine> bankLines = new ArrayList<>();
    private final List<ManualLink> links = new ArrayList<>();
    private final Set<Separation> separations = new HashSet<>();
    private final List<Source> files = new ArrayList<>();
    private Set<String> descriptors = Set.of();
    private String currency = "USD";
    private boolean payoutIds = true;
    private long nextId = 1;

    static Money money(String amount, String currency) {
        return AmountParser.parse(amount, currency, DecimalStyle.POINT);
    }

    LedgerBuilder in(String currency) {
        this.currency = currency;
        return this;
    }

    /** The entries that follow come from a file without a column for the payout id. */
    LedgerBuilder withoutPayoutIds() {
        payoutIds = false;
        return this;
    }

    LedgerBuilder descriptors(String... words) {
        descriptors = Set.of(words);
        return this;
    }

    Sale sale(String orderId, String when, String amount) {
        return sale(orderId, when, amount, null, null);
    }

    Sale sale(String orderId, String when, String amount, String tender, String paymentRef) {
        Sale sale = new Sale(nextId++, orderId, date(when), instant(when), money(amount, currency), tender, paymentRef);
        sales.add(sale);
        return sale;
    }

    Entry charge(String entryId, String orderRef, String when, String gross, String fee, String payoutRef) {
        return entry(entryId, EntryType.CHARGE, orderRef, null, when, gross, fee, payoutRef);
    }

    Entry refund(String entryId, String chargeId, String when, String gross, String payoutRef) {
        return entry(entryId, EntryType.REFUND, null, chargeId, when, gross, "0", payoutRef);
    }

    Entry entry(String entryId, EntryType type, String orderRef, String parentRef, String when, String gross, String fee,
                String payoutRef) {
        Money grossMoney = money(gross, currency);
        Money feeMoney = money(fee, currency);
        Entry entry = new Entry(nextId++, entryId, type, orderRef, parentRef, grossMoney, feeMoney, grossMoney.minus(feeMoney),
                date(when), instant(when), payoutRef, payoutIds);
        entries.add(entry);
        return entry;
    }

    void add(Entry entry) {
        entries.add(entry);
    }

    Payout payout(String payoutId, String when, String amount, String bankRef) {
        Payout payout = new Payout(nextId++, payoutId, currency, amount == null ? null : money(amount, currency),
                amount == null ? null : date(when), bankRef);
        payouts.add(payout);
        return payout;
    }

    BankLine bank(String when, String amount, String description, String reference) {
        BankLine line = new BankLine(nextId++, date(when), money(amount, currency), description, reference);
        bankLines.add(line);
        return line;
    }

    void link(Leg leg, RecordRef... refs) {
        links.add(new ManualLink(nextId++, leg, Arrays.asList(refs), "pat", false));
    }

    void separate(RecordRef first, RecordRef second) {
        separations.add(new Separation(first, second));
    }

    Ledger build() {
        return new Ledger(List.copyOf(sales), List.copyOf(entries), List.copyOf(payouts), List.copyOf(bankLines),
                List.copyOf(links), Set.copyOf(separations), List.of(), coverage(), rules());
    }

    /** Says which dates one more file of this kind covers. Without that, one file of each kind covers what it holds. */
    void covered(RecordKind kind, String first, String last) {
        files.add(new Source(kind, currency, new DateRange(date(first), date(last)), kind == RecordKind.ENTRY && payoutIds));
    }

    private Coverage coverage() {
        List<Source> all = new ArrayList<>(files);
        addFile(all, RecordKind.SALE, sales, Sale::date, sale -> sale.amount().currency());
        addFile(all, RecordKind.ENTRY, entries, Entry::date, Entry::currency);
        addFile(all, RecordKind.PAYOUT, payouts.stream().filter(payout -> payout.date() != null).toList(), Payout::date, Payout::currency);
        addFile(all, RecordKind.BANK_LINE, bankLines, BankLine::date, line -> line.amount().currency());
        return new Coverage(all);
    }

    private <T> void addFile(List<Source> all, RecordKind kind, List<T> records, Function<T, LocalDate> date, Function<T, String> currency) {
        if (!records.isEmpty() && files.stream().noneMatch(file -> file.kind() == kind)) {
            DateRange dates = new DateRange(records.stream().map(date).min(LocalDate::compareTo).orElseThrow(),
                    records.stream().map(date).max(LocalDate::compareTo).orElseThrow());
            records.stream().map(currency).distinct().forEach(c -> all.add(new Source(kind, c, dates, kind == RecordKind.ENTRY && payoutIds)));
        }
    }

    Rules rules() {
        return new Rules(descriptors, Set.of("cash"), 3, 5, Duration.ofMinutes(15), new BusinessCalendar(Set.of(HOLIDAY)));
    }

    Outcome reconcile() {
        return Reconciler.reconcile(build());
    }

    private static LocalDate date(String when) {
        return LocalDate.parse(when.substring(0, 10));
    }

    private static Instant instant(String when) {
        return when.length() == 10 ? null : LocalDateTime.parse(when).toInstant(ZoneOffset.UTC);
    }
}
