package io.github.mislam09.settlement.reconciliation;

import io.github.mislam09.settlement.Sha256;
import io.github.mislam09.settlement.db.BulkCopy;
import io.github.mislam09.settlement.matching.Discrepancy;
import io.github.mislam09.settlement.matching.MatchGroup;
import io.github.mislam09.settlement.matching.Outcome;
import io.github.mislam09.settlement.matching.RecordKind;
import io.github.mislam09.settlement.matching.RecordRef;
import io.github.mislam09.settlement.money.Money;
import java.util.Arrays;
import java.util.List;
import java.util.Set;
import java.util.stream.Stream;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

/**
 * Stores an outcome as the difference from the previous one. Running again on the same ledger changes no
 * row, and a person's decision is touched only when the facts under it have changed.
 */
@Component
class OutcomeWriter {

    record Changes(int groups, int discrepancies) {
    }

    private static final int MANY_GROUPS = 1_000;

    private final JdbcTemplate jdbc;
    private final BulkCopy bulk;

    OutcomeWriter(JdbcTemplate jdbc, BulkCopy bulk) {
        this.jdbc = jdbc;
        this.bulk = bulk;
    }

    Changes write(Outcome outcome) {
        int groups = writeGroups(outcome.groups());
        int discrepancies = writeDiscrepancies(outcome.discrepancies());
        writeScope("sales", RecordKind.SALE, outcome.outOfScope());
        writeScope("bank_lines", RecordKind.BANK_LINE, outcome.outOfScope());
        writeScope("processor_entries", RecordKind.ENTRY, outcome.outOfScope());
        return new Changes(groups, discrepancies);
    }

    private int writeGroups(List<MatchGroup> groups) {
        jdbc.execute("""
                create temporary table new_groups (natural_key text primary key, leg text, currency text, state text, rule text,
                    reason text, latest_on date, manual_link_id bigint, fingerprint text) on commit drop""");
        bulk.copy("new_groups", "natural_key, leg, currency, state, rule, reason, latest_on, manual_link_id, fingerprint",
                groups.stream().map(g -> Arrays.asList(g.key(), g.leg(), g.currency(), g.state(), g.rule(), g.reason(), g.date(),
                        g.manualLinkId(), fingerprint(g))));
        jdbc.execute("analyze new_groups");
        int removed = jdbc.update("""
                delete from match_groups g where not exists (select from new_groups n where n.natural_key = g.natural_key)""");
        // Members leave their old group before any joins a new one, since no record may be in two.
        jdbc.update("""
                delete from match_members m using match_groups g, new_groups n
                where m.group_id = g.id and n.natural_key = g.natural_key and n.fingerprint <> g.fingerprint""");
        jdbc.execute("create temporary table changed_groups (id bigint, natural_key text primary key) on commit drop");
        int written = jdbc.update("""
                with written as (
                    insert into match_groups (natural_key, leg, currency, state, rule, reason, latest_on, manual_link_id, fingerprint)
                    select n.* from new_groups n left join match_groups g using (natural_key)
                    where g.fingerprint is distinct from n.fingerprint order by n.natural_key
                    on conflict (natural_key) do update set currency = excluded.currency, state = excluded.state, rule = excluded.rule,
                        reason = excluded.reason, latest_on = excluded.latest_on, manual_link_id = excluded.manual_link_id,
                        fingerprint = excluded.fingerprint
                    returning id, natural_key)
                insert into changed_groups select id, natural_key from written""");
        if (written > 0) {
            Set<String> changed = Set.copyOf(jdbc.queryForList("select natural_key from changed_groups", String.class));
            jdbc.execute("""
                    create temporary table new_members (natural_key text, leg text, record_kind text, record_id bigint, amount_minor bigint)
                    on commit drop""");
            bulk.copy("new_members", "natural_key, leg, record_kind, record_id, amount_minor",
                    groups.stream().filter(g -> changed.contains(g.key())).flatMap(g -> g.members().stream().map(m ->
                            List.of(g.key(), g.leg(), m.ref().kind(), m.ref().id(), m.amount().minor()))));
            jdbc.update("""
                    insert into match_members (group_id, leg, record_kind, record_id, amount_minor)
                    select g.id, m.leg, m.record_kind, m.record_id, m.amount_minor
                    from new_members m join changed_groups g using (natural_key)""");
        }
        if (removed + written >= MANY_GROUPS) {
            // An automatic analyze during this transaction does not see its rows. The next run would then be planned for empty tables.
            jdbc.execute("analyze match_groups, match_members");
        }
        return removed + written;
    }

    private int writeDiscrepancies(List<Discrepancy> discrepancies) {
        jdbc.execute("""
                create temporary table found (natural_key text primary key, type text, leg text, reason text, expected_minor bigint,
                    expected_currency text, actual_minor bigint, actual_currency text, occurred_on date, fingerprint text) on commit drop""");
        bulk.copy("found", "natural_key, type, leg, reason, expected_minor, expected_currency, actual_minor, actual_currency, "
                + "occurred_on, fingerprint", discrepancies.stream().map(d -> Arrays.asList(d.key(), d.type(), d.leg(), d.reason(),
                minor(d.expected()), currency(d.expected()), minor(d.actual()), currency(d.actual()), d.date(), fingerprint(d))));
        jdbc.execute("analyze found");

        jdbc.update("""
                insert into review_events (discrepancy_id, actor, action, note)
                select d.id, 'system', 'REOPENED', case when d.status = 'RESOLVED' then 'The records show this again.'
                    else 'The records changed after this was accepted.' end
                from discrepancies d join found f using (natural_key)
                where d.status = 'RESOLVED' or d.status = 'ACCEPTED' and d.fingerprint <> f.fingerprint""");
        jdbc.update("""
                insert into review_events (discrepancy_id, actor, action, note)
                select id, 'system', 'RESOLVED', 'The latest records no longer show this.' from discrepancies d
                where status <> 'RESOLVED' and not exists (select from found f where f.natural_key = d.natural_key)""");
        int resolved = jdbc.update("""
                update discrepancies d set status = 'RESOLVED'
                where status <> 'RESOLVED' and not exists (select from found f where f.natural_key = d.natural_key)""");

        jdbc.execute("create temporary table changed (id bigint, natural_key text primary key) on commit drop");
        int written = jdbc.update("""
                with written as (
                    insert into discrepancies as d (natural_key, type, leg, status, reason, expected_minor, expected_currency,
                        actual_minor, actual_currency, occurred_on, fingerprint)
                    select f.natural_key, f.type, f.leg, 'OPEN', f.reason, f.expected_minor, f.expected_currency, f.actual_minor,
                        f.actual_currency, f.occurred_on, f.fingerprint
                    from found f left join discrepancies old using (natural_key)
                    where old.id is null or old.status = 'RESOLVED' or (old.fingerprint, old.reason, old.occurred_on) <> (f.fingerprint, f.reason, f.occurred_on)
                    order by f.occurred_on, f.natural_key
                    on conflict (natural_key) do update set
                        status = case when d.status = 'ACCEPTED' and d.fingerprint = excluded.fingerprint then 'ACCEPTED' else 'OPEN' end,
                        reason = excluded.reason, expected_minor = excluded.expected_minor, expected_currency = excluded.expected_currency,
                        actual_minor = excluded.actual_minor, actual_currency = excluded.actual_currency,
                        occurred_on = excluded.occurred_on, fingerprint = excluded.fingerprint
                    returning id, natural_key)
                insert into changed select id, natural_key from written""");
        if (written > 0) {
            replaceDetails(discrepancies);
        }
        return resolved + written;
    }

    private void replaceDetails(List<Discrepancy> discrepancies) {
        Set<String> changed = Set.copyOf(jdbc.queryForList("select natural_key from changed", String.class));
        List<Discrepancy> rewritten = discrepancies.stream().filter(d -> changed.contains(d.key())).toList();
        jdbc.execute("""
                create temporary table new_records (natural_key text, side text, record_kind text, record_id bigint) on commit drop""");
        bulk.copy("new_records", "natural_key, side, record_kind, record_id", rewritten.stream().flatMap(d -> Stream.concat(
                d.expectedRecords().stream().map(ref -> List.of(d.key(), "EXPECTED", ref.kind(), ref.id())),
                d.actualRecords().stream().map(ref -> List.of(d.key(), "ACTUAL", ref.kind(), ref.id())))));
        jdbc.execute("""
                create temporary table new_effects (natural_key text, group_key text, leg text, currency text, amount_minor bigint,
                    effective_on date) on commit drop""");
        bulk.copy("new_effects", "natural_key, group_key, leg, currency, amount_minor, effective_on",
                rewritten.stream().flatMap(d -> d.effects().stream().map(e -> List.of(d.key(), e.groupKey(), d.leg(),
                        e.amount().currency(), e.amount().minor(), e.date()))));
        jdbc.update("delete from discrepancy_records where discrepancy_id in (select id from changed)");
        jdbc.update("delete from discrepancy_effects where discrepancy_id in (select id from changed)");
        jdbc.update("""
                insert into discrepancy_records (discrepancy_id, side, record_kind, record_id)
                select c.id, side, record_kind, record_id from new_records join changed c using (natural_key)""");
        jdbc.update("""
                insert into discrepancy_effects (discrepancy_id, group_key, leg, currency, amount_minor, effective_on)
                select c.id, group_key, leg, currency, amount_minor, effective_on from new_effects join changed c using (natural_key)""");
    }

    private void writeScope(String table, RecordKind kind, Set<RecordRef> outOfScope) {
        Long[] ids = outOfScope.stream().filter(ref -> ref.kind() == kind).map(RecordRef::id).toArray(Long[]::new);
        jdbc.update("update " + table + " set in_scope = not in_scope where in_scope = (id = any(?))", (Object) ids);
    }

    private static String fingerprint(MatchGroup group) {
        return digest(group.state(), group.rule(), group.reason(), group.date(), group.manualLinkId(), group.currency(),
                group.members());
    }

    /** Covers the facts and not the wording, which mentions such things as how far the bank statement reaches. */
    private static String fingerprint(Discrepancy d) {
        return digest(d.type(), d.expected(), d.actual(), d.expectedRecords(), d.actualRecords(), d.effects());
    }

    private static String digest(Object... parts) {
        return Sha256.shortHex(Arrays.deepToString(parts));
    }

    private static Long minor(Money money) {
        return money == null ? null : money.minor();
    }

    private static String currency(Money money) {
        return money == null ? null : money.currency();
    }
}
