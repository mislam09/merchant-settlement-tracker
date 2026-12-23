package io.github.mislam09.settlement.review;

import io.github.mislam09.settlement.matching.EntryType;
import io.github.mislam09.settlement.matching.Leg;
import io.github.mislam09.settlement.matching.RecordKind;
import io.github.mislam09.settlement.matching.RecordRef;
import io.github.mislam09.settlement.money.Money;
import io.github.mislam09.settlement.review.RecordView.Fact;
import io.github.mislam09.settlement.review.RecordView.Side;
import io.github.mislam09.settlement.settings.SettingsStore;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;

/** Looks up imported records of any kind for display. */
@Component
public class RecordQueries {

    private static final int CANDIDATES = 6;
    private static final int CANDIDATE_DAYS = 31;

    private final JdbcClient jdbc;
    private final SettingsStore settings;

    RecordQueries(JdbcClient jdbc, SettingsStore settings) {
        this.jdbc = jdbc;
        this.settings = settings;
    }

    public List<RecordView> find(Collection<RecordRef> refs) {
        ZoneId zone = settings.get().businessZone();
        return refs.stream().collect(Collectors.groupingBy(RecordRef::kind)).entrySet().stream()
                .flatMap(byKind -> select(byKind.getKey(), table(byKind.getKey()), "r.id = any(?)", "", zone,
                        (Object) byKind.getValue().stream().map(RecordRef::id).toArray(Long[]::new)).stream())
                .sorted(Comparator.comparing(RecordView::date).thenComparing(RecordView::ref)).toList();
    }

    /** How the record would look with the contents that a later file gave for the same id. */
    List<RecordView> asIncoming(RecordRef recorded, long conflictId) {
        String source = "(select (jsonb_populate_record(t, c.incoming || jsonb_build_object('import_id', c.import_id, 'line_no', c.line_no))).* "
                + "from " + table(recorded.kind()) + " t join record_conflicts c on c.id = " + conflictId + ")";
        return select(recorded.kind(), source, "r.id = ?", "", settings.get().businessZone(), recorded.id());
    }

    public List<RecordView> ofGroup(long groupId) {
        return find(jdbc.sql("select record_kind, record_id from match_members where group_id = ?").param(groupId)
                .query((rs, i) -> new RecordRef(RecordKind.valueOf(rs.getString(1)), rs.getLong(2))).list());
    }

    /**
     * Unsettled records on one side of a leg that a person might link, nearest in amount first and then in
     * time. Records that were left out come last, but they are included, since leaving them out may have been wrong.
     */
    List<RecordView> candidates(Leg leg, Side side, Money near, LocalDate date, Collection<RecordRef> except) {
        boolean owed = side == Side.EXPECTED;
        RecordKind kind = leg == Leg.SALES ? owed ? RecordKind.SALE : RecordKind.ENTRY : owed ? RecordKind.PAYOUT : RecordKind.BANK_LINE;
        Long[] excluded = except.stream().filter(ref -> ref.kind() == kind).map(RecordRef::id).toArray(Long[]::new);
        String amount = switch (kind) {
            case ENTRY -> "r.gross_minor";
            case PAYOUT -> "coalesce(r.amount_minor, m.amount_minor)";
            case SALE, BANK_LINE -> "r.amount_minor";
        };
        String where = "r.currency = ? and not (r.id = any(?)) and coalesce(g.state, 'WAITING') <> 'MATCHED'"
                + " and g.manual_link_id is null and abs(" + dateColumn(kind) + " - ?::date) <= " + CANDIDATE_DAYS
                + (kind == RecordKind.ENTRY ? " and r.type = 'CHARGE'" : "");
        String left = kind == RecordKind.SALE || kind == RecordKind.BANK_LINE ? "r.in_scope desc, " : "";
        return select(kind, table(kind), where, " order by " + left + "abs(" + amount + " - ?), abs(" + dateColumn(kind) + " - ?::date), r.id limit " + CANDIDATES,
                settings.get().businessZone(), near.currency(), excluded, date, near.minor(), date);
    }

    private static String dateColumn(RecordKind kind) {
        return switch (kind) {
            case SALE -> "r.sold_on";
            case ENTRY -> "r.occurred_on";
            case PAYOUT -> "coalesce(r.initiated_on, g.latest_on)";
            case BANK_LINE -> "r.booked_on";
        };
    }

    private static String table(RecordKind kind) {
        return switch (kind) {
            case SALE -> "sales";
            case ENTRY -> "processor_entries";
            case PAYOUT -> "payouts";
            case BANK_LINE -> "bank_lines";
        };
    }

    private List<RecordView> select(RecordKind kind, String source, String where, String order, ZoneId zone, Object... params) {
        String leg = kind == RecordKind.SALE || kind == RecordKind.ENTRY ? "SALES" : "SETTLEMENT";
        return jdbc.sql("select r.*, i.filename, " + dateColumn(kind) + " as shown_on, m.amount_minor as member_minor from " + source
                        + " r join imports i on i.id = r.import_id left join match_members m on m.record_kind = '" + kind + "' and m.leg = '" + leg
                        + "' and m.record_id = r.id left join match_groups g on g.id = m.group_id where " + where + order)
                .params(Arrays.asList(params)).query((rs, i) -> view(kind, rs, zone)).list();
    }

    private static RecordView view(RecordKind kind, ResultSet rs, ZoneId zone) throws SQLException {
        String id = rs.getString("external_id");
        List<Fact> facts = new ArrayList<>();
        return switch (kind) {
            case SALE -> {
                add(facts, "Tender", rs.getString("tender"));
                add(facts, "Names charge", rs.getString("payment_ref"));
                if (!rs.getBoolean("in_scope")) {
                    add(facts, "Note", "Left out because of its tender");
                }
                yield view(kind, rs, null, "Sale", id, time(rs, "sold_at", zone), money(rs, "amount_minor"), facts);
            }
            case ENTRY -> {
                EntryType type = EntryType.valueOf(rs.getString("type"));
                add(facts, "Order", rs.getString("order_ref"));
                add(facts, "Original charge", rs.getString("parent_ref"));
                add(facts, "Fee", money(rs, "fee_minor").toString());
                add(facts, "Net", money(rs, "net_minor").toString());
                add(facts, "Payout", rs.getString("payout_ref") == null ? "none yet" : rs.getString("payout_ref"));
                yield view(kind, rs, type, sentenceCase(type.name()), id, time(rs, "occurred_at", zone), money(rs, "gross_minor"), facts);
            }
            case PAYOUT -> {
                boolean reported = rs.getObject("amount_minor") != null;
                add(facts, "Bank reference", rs.getString("bank_ref"));
                add(facts, "Amount from", reported ? "payout report" : "sum of its entries");
                yield view(kind, rs, null, "Payout", id, null,
                        money(rs, reported ? "amount_minor" : "member_minor"), facts);
            }
            case BANK_LINE -> {
                add(facts, "Description", rs.getString("description"));
                add(facts, "Reference", rs.getString("reference"));
                if (!rs.getBoolean("in_scope")) {
                    add(facts, "Note", "Left out as unrelated to the processor");
                }
                yield view(kind, rs, null, "Bank line", id.startsWith("line:") ? null : id, null,
                        money(rs, "amount_minor"), facts);
            }
        };
    }

    private static RecordView view(RecordKind kind, ResultSet rs, EntryType entryType, String label, String externalId,
                                   LocalDateTime time, Money amount, List<Fact> facts) throws SQLException {
        return new RecordView(new RecordRef(kind, rs.getLong("id")), entryType, label, externalId,
                rs.getObject("shown_on", LocalDate.class), time, amount, kind == RecordKind.ENTRY ? money(rs, "net_minor") : null,
                List.copyOf(facts), rs.getLong("import_id"),
                rs.getString("filename"), rs.getInt("line_no"));
    }

    private static void add(List<Fact> facts, String name, String value) {
        if (value != null) {
            facts.add(new Fact(name, value));
        }
    }

    private static Money money(ResultSet rs, String column) throws SQLException {
        return new Money(rs.getLong(column), rs.getString("currency"));
    }

    private static LocalDateTime time(ResultSet rs, String column, ZoneId zone) throws SQLException {
        OffsetDateTime time = rs.getObject(column, OffsetDateTime.class);
        return time == null ? null : time.atZoneSameInstant(zone).toLocalDateTime();
    }

    private static String sentenceCase(String constant) {
        String words = constant.toLowerCase(Locale.ROOT).replace('_', ' ');
        return Character.toUpperCase(words.charAt(0)) + words.substring(1);
    }
}
