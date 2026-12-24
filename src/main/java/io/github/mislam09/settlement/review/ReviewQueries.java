package io.github.mislam09.settlement.review;

import io.github.mislam09.settlement.imports.ImportKind;
import io.github.mislam09.settlement.matching.DiscrepancyType;
import io.github.mislam09.settlement.matching.Leg;
import io.github.mislam09.settlement.matching.MatchGroup;
import io.github.mislam09.settlement.matching.MatchRule;
import io.github.mislam09.settlement.matching.RecordKind;
import io.github.mislam09.settlement.matching.RecordRef;
import io.github.mislam09.settlement.money.Money;
import io.github.mislam09.settlement.review.RecordView.Side;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.YearMonth;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.TreeMap;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

/** Reads the review queue, one discrepancy with its evidence, and the matches that were made. */
@Component
public class ReviewQueries {

    public static final int PAGE_SIZE = 50;
    /** A payout can hold thousands of entries. The page shows this many and says how many there are. */
    private static final int RECORDS_SHOWN = 40;
    /** Two sides of this length still fit into one form, for which the server accepts 1,000 fields. */
    private static final int RECORDS_TO_CHOOSE = 400;

    /** Any field may be null, which means no restriction. */
    public record Filter(String status, String family, String currency, YearMonth month, String text) {

        /** Whether anything besides the status restricts the list. */
        public boolean isNarrowed() {
            return family != null || currency != null || month != null || text != null;
        }
    }

    public record Item(long id, DiscrepancyType type, Leg leg, String status, String reason, Money expected, Money actual,
                       LocalDate date, String fingerprint) {

        /** Actual less expected. Null when the two are in different currencies. */
        public Money difference() {
            if (expected == null) {
                return actual;
            }
            if (actual == null) {
                return expected.negated();
            }
            return expected.currency().equals(actual.currency()) ? actual.minus(expected) : null;
        }
    }

    public record Event(OffsetDateTime at, String actor, String action, String note) {
    }

    public record Page<T>(List<T> items, int number, long total) {

        public boolean hasNext() {
            return (long) number * PAGE_SIZE < total;
        }
    }

    public record Records(List<RecordView> shown, int total) {
    }

    /**
     * @param toLinkExpected  records of this discrepancy that take part when linking by hand
     * @param canSettleAsGroup whether both sides of an ambiguity add up to the same amount
     * @param otherExpected   further unsettled records on the expected side
     * @param handLinkedGroup the group to break if these records are linked by hand, else null
     */
    public record Detail(Item item, Records expected, Records actual, List<Event> events, boolean canLink,
                         boolean canSettleAsGroup, List<RecordView> toLinkExpected, List<RecordView> toLinkActual,
                         List<RecordView> otherExpected, List<RecordView> otherActual,
                         Long handLinkedGroup) {
    }

    public record Group(long id, Leg leg, MatchGroup.State state, MatchRule rule, String reason, LocalDate date, Money expected,
                        Money actual, Long manualLinkId) {
    }

    public record GroupDetail(Group group, Records expected, Records actual, String linkNote) {
    }

    private final JdbcClient jdbc;
    private final RecordQueries records;

    ReviewQueries(JdbcClient jdbc, RecordQueries records) {
        this.jdbc = jdbc;
        this.records = records;
    }

    public Page<Item> queue(Filter filter, int page) {
        Conditions where = conditions(filter);
        long total = jdbc.sql("select count(*) from discrepancies d" + where.sql()).params(where.params()).query(Long.class).single();
        List<Object> params = new ArrayList<>(where.params());
        params.add(PAGE_SIZE);
        params.add((page - 1L) * PAGE_SIZE);
        List<Item> items = jdbc.sql("select * from discrepancies d" + where.sql()
                        + " order by occurred_on desc, id desc limit ? offset ?")
                .params(params).query(ReviewQueries::item).list();
        return new Page<>(items, page, total);
    }

    public List<Item> all(Filter filter) {
        Conditions where = conditions(filter);
        return jdbc.sql("select * from discrepancies d" + where.sql() + " order by occurred_on, id").params(where.params())
                .query(ReviewQueries::item).list();
    }

    /** Open items per family, for the filter. Families without open items are listed with zero. */
    public Map<String, Integer> openByFamily() {
        Map<String, Integer> counts = new LinkedHashMap<>();
        Arrays.stream(DiscrepancyType.values()).map(DiscrepancyType::family).distinct().forEach(f -> counts.put(f, 0));
        jdbc.sql("select type, count(*) as n from discrepancies where status = 'OPEN' group by type")
                .query(rs -> {
                    counts.merge(DiscrepancyType.valueOf(rs.getString("type")).family(), rs.getInt("n"), Integer::sum);
                });
        return counts;
    }

    public List<String> currencies() {
        return jdbc.sql("""
                        select distinct currency from (select expected_currency as currency from discrepancies
                            union select actual_currency from discrepancies) c where currency is not null order by currency""")
                .query(String.class).list();
    }

    /** The kinds of file of which none is imported. */
    public List<ImportKind> kindsNotImported() {
        List<String> imported = jdbc.sql("select distinct kind from imports where status = 'DONE'").query(String.class).list();
        return Arrays.stream(ImportKind.values()).filter(kind -> !imported.contains(kind.name())).toList();
    }

    public List<YearMonth> months() {
        return jdbc.sql("select distinct to_char(occurred_on, 'YYYY-MM') as month from discrepancies order by month desc")
                .query(String.class).list().stream().map(YearMonth::parse).toList();
    }

    @Transactional(readOnly = true)
    public Optional<Detail> detail(long id) {
        return jdbc.sql("select * from discrepancies where id = ?").param(id).query(ReviewQueries::item).optional()
                .map(this::detail);
    }

    private Detail detail(Item item) {
        List<RecordRef> expected = recordRefs(item.id(), "EXPECTED");
        List<RecordRef> actual = recordRefs(item.id(), "ACTUAL");
        List<RecordRef> all = new ArrayList<>(expected);
        all.addAll(actual);
        List<Event> events = jdbc.sql("select * from review_events where discrepancy_id = ? order by id").param(item.id())
                .query((rs, i) -> new Event(rs.getObject("at", OffsetDateTime.class), rs.getString("actor"),
                        rs.getString("action"), rs.getString("note"))).list();
        Long handLinked = jdbc.sql("""
                        select g.id from discrepancy_records r join match_members m using (record_kind, record_id)
                            join match_groups g on g.id = m.group_id
                        where r.discrepancy_id = ? and g.leg = ? and g.manual_link_id is not null limit 1""")
                .params(item.id(), item.leg().name()).query(Long.class).optional().orElse(null);
        boolean canLink = ReviewService.canLink(item.type()) && item.status().equals("OPEN") && handLinked == null;
        List<RecordView> otherExpected = List.of();
        List<RecordView> otherActual = List.of();
        List<RecordView> toLinkExpected = List.of();
        List<RecordView> toLinkActual = List.of();
        if (canLink) {
            toLinkExpected = toLink(item.leg(), expected);
            toLinkActual = toLink(item.leg(), actual);
            Money near = item.expected() != null ? item.expected() : item.actual();
            otherExpected = records.candidates(item.leg(), Side.EXPECTED, near, item.date(), all);
            otherActual = records.candidates(item.leg(), Side.ACTUAL, near, item.date(), all);
        }
        Records arrived = item.type() == DiscrepancyType.CONFLICTING_RECORD ? incoming(item.id(), expected.getFirst()) : shown(actual);
        boolean canSettleAsGroup = canLink && ReviewService.canSettleAsGroup(item.type()) && item.difference() != null && item.difference().minor() == 0;
        return new Detail(item, shown(expected), arrived, events, canLink, canSettleAsGroup, toLinkExpected, toLinkActual, otherExpected,
                otherActual, handLinked);
    }

    private List<RecordView> toLink(Leg leg, List<RecordRef> refs) {
        return records.find(refs.stream().limit(RECORDS_TO_CHOOSE).toList()).stream().filter(view -> view.canLinkOn(leg)).toList();
    }

    private Records incoming(long id, RecordRef recorded) {
        String key = jdbc.sql("select natural_key from discrepancies where id = ?").param(id).query(String.class).single();
        return new Records(records.asIncoming(recorded, ReviewService.conflictId(key)), 1);
    }

    private Records shown(List<RecordRef> refs) {
        return new Records(records.find(refs.stream().limit(RECORDS_SHOWN).toList()), refs.size());
    }

    private List<RecordRef> recordRefs(long discrepancyId, String side) {
        return jdbc.sql("select record_kind, record_id from discrepancy_records where discrepancy_id = ? and side = ?")
                .params(discrepancyId, side)
                .query((rs, i) -> new RecordRef(RecordKind.valueOf(rs.getString(1)), rs.getLong(2))).list().stream().sorted().toList();
    }

    private static final String GROUPS = """
            select g.*, coalesce(sum(m.amount_minor) filter (where m.record_kind in ('SALE', 'PAYOUT') or g.leg = 'SETTLEMENT' and m.record_kind = 'ENTRY'), 0) as expected,
                coalesce(-sum(m.amount_minor) filter (where m.record_kind = 'BANK_LINE' or g.leg = 'SALES' and m.record_kind = 'ENTRY'), 0) as actual
            from match_groups g join match_members m on m.group_id = g.id""";

    /** Groups in which something was matched, newest first. */
    public Page<Group> matches(Leg leg, MatchRule rule, YearMonth month, String currency, int page) {
        Conditions where = matched(leg, rule, month, currency);
        long total = jdbc.sql("select count(*) from match_groups g" + where.sql()).params(where.params()).query(Long.class).single();
        List<Object> params = new ArrayList<>(where.params());
        params.add(PAGE_SIZE);
        params.add((page - 1L) * PAGE_SIZE);
        List<Group> groups = jdbc.sql(GROUPS + where.sql() + " group by g.id order by g.latest_on desc, g.id desc limit ? offset ?")
                .params(params).query(ReviewQueries::group).list();
        return new Page<>(groups, page, total);
    }

    /** A match counts in the month of its last record, as in the report. */
    private static Conditions matched(Leg leg, MatchRule rule, YearMonth month, String currency) {
        List<String> clauses = new ArrayList<>(List.of("g.leg = ?", "g.rule <> 'UNMATCHED'"));
        List<Object> params = new ArrayList<>(List.of(leg.name()));
        if (rule != null) {
            clauses.add("g.rule = ?");
            params.add(rule.name());
        }
        if (month != null) {
            clauses.add("g.latest_on >= ? and g.latest_on < ?");
            params.add(month.atDay(1));
            params.add(month.plusMonths(1).atDay(1));
        }
        if (currency != null) {
            clauses.add("g.currency = ?");
            params.add(currency);
        }
        return new Conditions(" where " + String.join(" and ", clauses), params);
    }

    public Map<MatchRule, Integer> matchesByRule(Leg leg, YearMonth month, String currency) {
        Map<MatchRule, Integer> counts = new TreeMap<>();
        Conditions where = matched(leg, null, month, currency);
        jdbc.sql("select g.rule, count(*) as n from match_groups g" + where.sql() + " group by g.rule").params(where.params())
                .query(rs -> {
                    counts.put(MatchRule.valueOf(rs.getString("rule")), rs.getInt("n"));
                });
        return counts;
    }

    @Transactional(readOnly = true)
    public Optional<GroupDetail> match(long id) {
        return jdbc.sql(GROUPS + " where g.id = ? group by g.id").param(id).query(ReviewQueries::group).optional().map(group -> {
            List<RecordView> views = records.ofGroup(id);
            String note = group.manualLinkId() == null ? null
                    : jdbc.sql("select note from manual_links where id = ?").param(group.manualLinkId()).query(String.class).single();
            return new GroupDetail(group, side(views, Side.EXPECTED, group), side(views, Side.ACTUAL, group), note);
        });
    }

    private static Records side(Collection<RecordView> views, Side side, Group group) {
        List<RecordView> onSide = views.stream().filter(view -> view.sideOn(group.leg()) == side).toList();
        return new Records(onSide.stream().limit(RECORDS_SHOWN).toList(), onSide.size());
    }

    private record Conditions(String sql, List<Object> params) {
    }

    private static Conditions conditions(Filter filter) {
        List<String> clauses = new ArrayList<>();
        List<Object> params = new ArrayList<>();
        if (filter.status() != null) {
            clauses.add("d.status = ?");
            params.add(filter.status());
        }
        if (filter.family() != null) {
            clauses.add("d.type = any(?)");
            params.add(Arrays.stream(DiscrepancyType.values()).filter(t -> t.family().equals(filter.family()))
                    .map(Enum::name).toArray(String[]::new));
        }
        if (filter.currency() != null) {
            clauses.add("? in (d.expected_currency, d.actual_currency)");
            params.add(filter.currency());
        }
        if (filter.month() != null) {
            clauses.add("d.occurred_on >= ? and d.occurred_on < ?");
            params.add(filter.month().atDay(1));
            params.add(filter.month().plusMonths(1).atDay(1));
        }
        if (filter.text() != null) {
            clauses.add("""
                    (position(lower(?) in lower(d.reason)) > 0 or exists (
                        select from discrepancy_records r
                            left join sales s on r.record_kind = 'SALE' and s.id = r.record_id
                            left join processor_entries e on r.record_kind = 'ENTRY' and e.id = r.record_id
                            left join payouts p on r.record_kind = 'PAYOUT' and p.id = r.record_id
                            left join bank_lines b on r.record_kind = 'BANK_LINE' and b.id = r.record_id
                        where r.discrepancy_id = d.id and position(lower(?) in lower(concat_ws(' ', s.external_id, e.external_id,
                            e.order_ref, p.external_id, b.description, b.reference))) > 0))""");
            params.add(filter.text());
            params.add(filter.text());
        }
        return new Conditions(clauses.isEmpty() ? "" : " where " + String.join(" and ", clauses), params);
    }

    private static Item item(ResultSet rs, int row) throws SQLException {
        return new Item(rs.getLong("id"), DiscrepancyType.valueOf(rs.getString("type")), Leg.valueOf(rs.getString("leg")),
                rs.getString("status"), rs.getString("reason"), money(rs, "expected_minor", "expected_currency"),
                money(rs, "actual_minor", "actual_currency"), rs.getObject("occurred_on", LocalDate.class),
                rs.getString("fingerprint"));
    }

    private static Group group(ResultSet rs, int row) throws SQLException {
        String currency = rs.getString("currency");
        return new Group(rs.getLong("id"), Leg.valueOf(rs.getString("leg")), MatchGroup.State.valueOf(rs.getString("state")),
                MatchRule.valueOf(rs.getString("rule")), rs.getString("reason"), rs.getObject("latest_on", LocalDate.class),
                new Money(rs.getLong("expected"), currency), new Money(rs.getLong("actual"), currency),
                rs.getObject("manual_link_id", Long.class));
    }

    private static Money money(ResultSet rs, String amount, String currency) throws SQLException {
        return rs.getObject(amount) == null ? null : new Money(rs.getLong(amount), rs.getString(currency));
    }
}
