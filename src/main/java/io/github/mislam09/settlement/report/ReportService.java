package io.github.mislam09.settlement.report;

import io.github.mislam09.settlement.matching.DiscrepancyType;
import io.github.mislam09.settlement.matching.Leg;
import io.github.mislam09.settlement.matching.MatchRule;
import io.github.mislam09.settlement.money.Money;
import io.github.mislam09.settlement.report.PeriodReport.LeftOut;
import io.github.mislam09.settlement.report.PeriodReport.Line;
import io.github.mislam09.settlement.report.PeriodReport.RuleCount;
import io.github.mislam09.settlement.report.PeriodReport.Statement;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.YearMonth;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TreeMap;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

/**
 * Builds the statement for a month. Everything is counted on its own date, so a payout sent on the 31st and
 * deposited on the 2nd is open at the end of the first month and settled in the second.
 */
@Service
public class ReportService {

    public record PeriodSummary(YearMonth month, String currency, int open, int accepted) {
    }

    /**
     * Every amount on the settlement leg with its date, from the imported records alone. A payout without
     * entries stands for itself.
     */
    private static final String SETTLEMENT_RECORDS = """
            select currency, occurred_on as on_date, type as kind, gross_minor as gross, -fee_minor as fee,
                net_minor - gross_minor + fee_minor as rest from processor_entries where in_scope
            union all
            select p.currency, p.initiated_on, 'PAYOUT', p.amount_minor, 0, 0 from payouts p
            where p.amount_minor is not null and not exists (
                select from processor_entries e where e.payout_ref = p.external_id and e.currency = p.currency)
            union all
            select currency, booked_on, 'BANK', -amount_minor, 0, 0 from bank_lines where in_scope""";

    private static final String SALES_RECORDS = """
            select currency, sold_on as on_date, 'SALE' as kind, amount_minor as gross, 0 as fee, 0 as rest from sales where in_scope
            union all
            select currency, occurred_on, 'CHARGE', -gross_minor, 0, 0 from processor_entries where type = 'CHARGE'
            union all
            select e.currency, e.occurred_on, 'CORRECTION', m.amount_minor, 0, 0 from match_members m
                join processor_entries e on e.id = m.record_id
            where m.leg = 'SALES' and m.record_kind = 'ENTRY' and e.type <> 'CHARGE'""";

    /** The same amounts reached through the matches. A payout is spread over the dates of its entries. */
    private static final String SETTLEMENT_MEMBERS = """
            select m.group_id, e.occurred_on as on_date, e.net_minor as amount from match_members m
                join payouts p on p.id = m.record_id join processor_entries e on e.payout_ref = p.external_id and e.currency = p.currency
            where m.leg = 'SETTLEMENT' and m.record_kind = 'PAYOUT'
            union all
            select m.group_id, p.initiated_on, m.amount_minor from match_members m join payouts p on p.id = m.record_id
            where m.leg = 'SETTLEMENT' and m.record_kind = 'PAYOUT' and p.initiated_on is not null and not exists (
                select from processor_entries e where e.payout_ref = p.external_id and e.currency = p.currency)
            union all
            select m.group_id, e.occurred_on, m.amount_minor from match_members m join processor_entries e on e.id = m.record_id
            where m.leg = 'SETTLEMENT' and m.record_kind = 'ENTRY'
            union all
            select m.group_id, b.booked_on, m.amount_minor from match_members m join bank_lines b on b.id = m.record_id
            where m.leg = 'SETTLEMENT' and m.record_kind = 'BANK_LINE'""";

    private static final String SALES_MEMBERS = """
            select m.group_id, s.sold_on as on_date, m.amount_minor as amount from match_members m join sales s on s.id = m.record_id
            where m.leg = 'SALES' and m.record_kind = 'SALE'
            union all
            select m.group_id, e.occurred_on, m.amount_minor from match_members m join processor_entries e on e.id = m.record_id
            where m.leg = 'SALES' and m.record_kind = 'ENTRY'""";

    private final JdbcClient jdbc;

    ReportService(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    /** Months and currencies that have records, newest first. */
    public List<PeriodSummary> periods() {
        return jdbc.sql("""
                        with records as (
                            select to_char(sold_on, 'YYYY-MM') as month, currency from sales
                            union select to_char(occurred_on, 'YYYY-MM'), currency from processor_entries
                            union select to_char(initiated_on, 'YYYY-MM'), currency from payouts where initiated_on is not null
                            union select to_char(booked_on, 'YYYY-MM'), currency from bank_lines)
                        select month, currency,
                            count(*) filter (where d.status = 'OPEN') as open, count(*) filter (where d.status = 'ACCEPTED') as accepted
                        from records r left join discrepancies d on to_char(d.occurred_on, 'YYYY-MM') = r.month
                            and r.currency = coalesce(d.expected_currency, d.actual_currency)
                        group by month, currency order by month desc, currency""")
                .query((rs, i) -> new PeriodSummary(YearMonth.parse(rs.getString("month")), rs.getString("currency"),
                        rs.getInt("open"), rs.getInt("accepted"))).list();
    }

    /** @throws IllegalArgumentException if the currency code is unknown */
    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public PeriodReport report(YearMonth month, String currency) {
        Money.exponent(currency);
        LocalDate from = month.atDay(1);
        LocalDate to = month.plusMonths(1).atDay(1);
        Map<String, Movement> settlement = movements(SETTLEMENT_RECORDS, currency, from, to);
        Map<String, Movement> sales = movements(SALES_RECORDS, currency, from, to);
        OffsetDateTime reconciledAt = jdbc.sql("select max(finished_at) from reconciliation_runs")
                .query(OffsetDateTime.class).optional().orElse(null);
        boolean pending = jdbc.sql("select exists (select from jobs where status in ('QUEUED', 'RUNNING'))").query(Boolean.class).single();
        Cost cost = cost(currency, from, to);
        return new PeriodReport(month, currency,
                statement(Leg.SETTLEMENT, SETTLEMENT_MEMBERS, settlementActivity(settlement, currency), settlement, currency, from, to),
                statement(Leg.SALES, SALES_MEMBERS, salesActivity(sales, currency), sales, currency, from, to),
                matches(currency, from, to),
                leftOut("select count(*), coalesce(sum(amount_minor), 0) from sales where not in_scope and currency = ? and sold_on >= ? and sold_on < ?",
                        currency, from, to),
                leftOut("select count(*), coalesce(sum(net_minor), 0) from processor_entries "
                                + "where not in_scope and currency = ? and occurred_on >= ? and occurred_on < ?",
                        currency, from, to),
                leftOut("select count(*), coalesce(sum(amount_minor), 0) from bank_lines where not in_scope and currency = ? and booked_on >= ? and booked_on < ?",
                        currency, from, to),
                cost.fees(), cost.charges(), reconciledAt, pending);
    }

    private record Cost(Money fees, Money charges) {
    }

    private Cost cost(String currency, LocalDate from, LocalDate to) {
        return jdbc.sql("""
                        select coalesce(sum(fee_minor), 0), coalesce(sum(gross_minor) filter (where type = 'CHARGE'), 0)
                        from processor_entries where currency = ? and occurred_on >= ? and occurred_on < ?""")
                .params(currency, from, to)
                .query((rs, i) -> new Cost(new Money(rs.getBigDecimal(1).longValueExact(), currency),
                        new Money(rs.getBigDecimal(2).longValueExact(), currency))).single();
    }

    /** Sums for one kind of record: everything before the month, and the parts within it. */
    private record Movement(long before, long gross, long fee, long rest) {

        static final Movement NONE = new Movement(0, 0, 0, 0);

        long within() {
            return gross + fee + rest;
        }
    }

    private Map<String, Movement> movements(String records, String currency, LocalDate from, LocalDate to) {
        Map<String, Movement> movements = new TreeMap<>();
        jdbc.sql("select kind, coalesce(sum(gross + fee + rest) filter (where on_date < :from), 0) as before, "
                        + "coalesce(sum(gross) filter (where on_date >= :from), 0) as gross, coalesce(sum(fee) filter (where on_date >= :from), 0) as fee, "
                        + "coalesce(sum(rest) filter (where on_date >= :from), 0) as rest "
                        + "from (" + records + ") r where currency = :currency and on_date < :to group by kind")
                .param("from", from).param("to", to).param("currency", currency)
                .query(rs -> {
                    movements.put(rs.getString("kind"), new Movement(rs.getBigDecimal("before").longValueExact(),
                            rs.getBigDecimal("gross").longValueExact(), rs.getBigDecimal("fee").longValueExact(),
                            rs.getBigDecimal("rest").longValueExact()));
                });
        return movements;
    }

    private static List<Line> settlementActivity(Map<String, Movement> movements, String currency) {
        List<Line> lines = new ArrayList<>();
        lines.add(line("Charges, gross", gross(movements, "CHARGE"), currency));
        lines.add(line("Refunds", gross(movements, "REFUND"), currency));
        lines.add(line("Chargebacks, less reversals", gross(movements, "CHARGEBACK") + gross(movements, "CHARGEBACK_REVERSAL"), currency));
        lines.add(line("Processor fees", movements.values().stream().mapToLong(Movement::fee).sum(), currency));
        addUnlessZero(lines, "Separate fees and adjustments", gross(movements, "FEE") + gross(movements, "ADJUSTMENT"), currency);
        addUnlessZero(lines, "Net amounts that differ from gross less fee", movements.values().stream().mapToLong(Movement::rest).sum(), currency);
        addUnlessZero(lines, "Payouts without entries", gross(movements, "PAYOUT"), currency);
        lines.add(line("Received at the bank", gross(movements, "BANK"), currency));
        return lines;
    }

    private static List<Line> salesActivity(Map<String, Movement> movements, String currency) {
        List<Line> lines = new ArrayList<>();
        lines.add(line("Sales paid through the processor", gross(movements, "SALE"), currency));
        lines.add(line("Charged by the processor", gross(movements, "CHARGE"), currency));
        addUnlessZero(lines, "Overcharges given back", gross(movements, "CORRECTION"), currency);
        return lines;
    }

    private Statement statement(Leg leg, String members, List<Line> records, Map<String, Movement> movements, String currency,
                                LocalDate from, LocalDate to) {
        record WrittenOff(long before, long within) {
        }
        WrittenOff writtenOff = jdbc.sql("""
                        select coalesce(sum(e.amount_minor) filter (where e.effective_on < :from), 0) as before,
                            coalesce(sum(e.amount_minor) filter (where e.effective_on >= :from), 0) as within
                        from discrepancy_effects e join discrepancies d on d.id = e.discrepancy_id
                        where d.status = 'ACCEPTED' and e.leg = :leg and e.currency = :currency and e.effective_on < :to""")
                .param("from", from).param("to", to).param("leg", leg.name()).param("currency", currency)
                .query((rs, i) -> new WrittenOff(rs.getBigDecimal("before").longValueExact(), rs.getBigDecimal("within").longValueExact()))
                .single();
        long opening = movements.values().stream().mapToLong(Movement::before).sum() - writtenOff.before();
        List<Line> activity = new ArrayList<>(records);
        activity.add(line("Differences accepted in review", -writtenOff.within(), currency));
        long closing = opening + movements.values().stream().mapToLong(Movement::within).sum() - writtenOff.within();

        List<Line> explained = explainClosing(leg, members, currency, to);
        long openItems = explained.stream().mapToLong(line -> line.amount().minor()).sum();
        return new Statement(new Money(opening, currency), activity, new Money(closing, currency), explained, new Money(openItems, currency));
    }

    /** Splits what is left in the matches at the end of the month into timing and open discrepancies. */
    private List<Line> explainClosing(Leg leg, String members, String currency, LocalDate to) {
        record Rest(String state, long timing) {
        }
        List<Rest> rests = jdbc.sql("with balances as (select group_id, sum(amount) as balance from (" + members + """
                        ) m where on_date < :to group by group_id),
                        discussed as (
                            select e.group_key, sum(e.amount_minor) as amount from discrepancy_effects e join discrepancies d on d.id = e.discrepancy_id
                            where d.status <> 'RESOLVED' and e.leg = :leg and e.currency = :currency and e.effective_on < :to group by e.group_key)
                        select g.state, sum(b.balance - coalesce(x.amount, 0)) as timing
                        from balances b join match_groups g on g.id = b.group_id left join discussed x on x.group_key = g.natural_key
                        where g.leg = :leg and g.currency = :currency group by g.state order by g.state""")
                .param("to", to).param("leg", leg.name()).param("currency", currency)
                .query((rs, i) -> new Rest(rs.getString("state"), rs.getBigDecimal("timing").longValueExact())).list();
        List<Line> lines = new ArrayList<>();
        long settledLater = rests.stream().filter(rest -> !rest.state().equals("WAITING")).mapToLong(Rest::timing).sum();
        long waiting = rests.stream().filter(rest -> rest.state().equals("WAITING")).mapToLong(Rest::timing).sum();
        addUnlessZero(lines, leg == Leg.SETTLEMENT ? "Paid out or received after the month ended" : "Charged after the month ended",
                settledLater, currency);
        addUnlessZero(lines, leg == Leg.SETTLEMENT ? "Not yet due, or not covered by the files of the other side"
                : "Not covered by the files of the other side", waiting, currency);
        jdbc.sql("""
                        select d.type, sum(e.amount_minor) as amount from discrepancy_effects e join discrepancies d on d.id = e.discrepancy_id
                        where d.status = 'OPEN' and e.leg = :leg and e.currency = :currency and e.effective_on < :to
                        group by d.type order by d.type""")
                .param("to", to).param("leg", leg.name()).param("currency", currency)
                .query(rs -> {
                    lines.add(line("In review: " + DiscrepancyType.valueOf(rs.getString("type")).title().toLowerCase(Locale.ROOT),
                            rs.getBigDecimal("amount").longValueExact(), currency));
                });
        return lines;
    }

    private List<RuleCount> matches(String currency, LocalDate from, LocalDate to) {
        return jdbc.sql("""
                        select g.leg, g.rule, count(distinct g.id) as groups, coalesce(sum(m.amount_minor), 0) as amount
                        from match_groups g join match_members m on m.group_id = g.id
                            and (m.record_kind in ('SALE', 'PAYOUT') or g.leg = 'SETTLEMENT' and m.record_kind = 'ENTRY')
                        where g.currency = ? and g.latest_on >= ? and g.latest_on < ? and g.rule <> 'UNMATCHED' group by g.leg, g.rule""")
                .params(currency, from, to)
                .query((rs, i) -> new RuleCount(rs.getString("leg").equals("SETTLEMENT"), MatchRule.valueOf(rs.getString("rule")),
                        rs.getInt("groups"), new Money(rs.getBigDecimal("amount").longValueExact(), currency)))
                .list().stream().sorted(Comparator.comparing(RuleCount::rule)).toList();
    }

    private LeftOut leftOut(String sql, String currency, LocalDate from, LocalDate to) {
        return jdbc.sql(sql).params(currency, from, to)
                .query((rs, i) -> new LeftOut(rs.getInt(1), new Money(rs.getBigDecimal(2).longValueExact(), currency))).single();
    }

    private static long gross(Map<String, Movement> movements, String kind) {
        return movements.getOrDefault(kind, Movement.NONE).gross();
    }

    private static Line line(String label, long minor, String currency) {
        return new Line(label, new Money(minor, currency));
    }

    private static void addUnlessZero(List<Line> lines, String label, long minor, String currency) {
        if (minor != 0) {
            lines.add(line(label, minor, currency));
        }
    }
}
