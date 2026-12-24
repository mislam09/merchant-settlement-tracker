package io.github.mislam09.settlement.review;

import io.github.mislam09.settlement.db.LedgerLock;
import io.github.mislam09.settlement.imports.ConflictStore;
import io.github.mislam09.settlement.jobs.JobQueue;
import io.github.mislam09.settlement.matching.DiscrepancyType;
import io.github.mislam09.settlement.matching.Leg;
import io.github.mislam09.settlement.matching.RecordKind;
import io.github.mislam09.settlement.matching.RecordRef;
import io.github.mislam09.settlement.matching.Separation;
import io.github.mislam09.settlement.review.RecordView.Side;
import java.util.Collection;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.TreeSet;
import java.util.stream.Collectors;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * People's decisions. They are stored apart from what the reconciler works out, and the reconciler reads
 * them as input, so running it again never loses one.
 */
@Service
public class ReviewService {

    private record Current(DiscrepancyType type, String status, String fingerprint, String key) {
    }

    private record Match(Leg leg, Long linkId) {
    }

    private final JdbcClient jdbc;
    private final RecordQueries records;
    private final ConflictStore conflicts;
    private final JobQueue jobs;
    private final LedgerLock lock;

    ReviewService(JdbcClient jdbc, RecordQueries records, ConflictStore conflicts, JobQueue jobs, LedgerLock lock) {
        this.lock = lock;
        this.jdbc = jdbc;
        this.records = records;
        this.conflicts = conflicts;
        this.jobs = jobs;
    }

    /**
     * Closes a discrepancy with an explanation and writes its amount off in the reports.
     *
     * @param seen fingerprint of the facts the person was looking at
     */
    @Transactional
    public void accept(long id, String seen, String note, String user) {
        requireNote(note);
        Current current = lock(id);
        if (!current.status().equals("OPEN")) {
            throw new ReviewException("This discrepancy is no longer open.");
        }
        if (!current.fingerprint().equals(seen)) {
            throw new ReviewException("The records changed while you were looking at them. Check the new figures and decide again.");
        }
        if (current.type() == DiscrepancyType.CONFLICTING_RECORD) {
            conflicts.keepRecorded(conflictId(current.key()));
        }
        setStatus(id, "ACCEPTED");
        log(id, user, "ACCEPTED", note);
    }

    @Transactional
    public void reopen(long id, String note, String user) {
        requireNote(note);
        if (!lock(id).status().equals("ACCEPTED")) {
            throw new ReviewException("Only an accepted discrepancy can be reopened.");
        }
        setStatus(id, "OPEN");
        log(id, user, "REOPENED", note);
    }

    /**
     * Replaces the recorded version of a record with the one that arrived later under the same id. A link made by
     * hand ends if the new version could not have been linked, because it has another currency or is no charge any more.
     *
     * @return whether such a link has ended
     */
    @Transactional
    public boolean useNewVersion(long id, String note, String user) {
        requireNote(note);
        lock.share();
        Current current = lock(id);
        if (current.type() != DiscrepancyType.CONFLICTING_RECORD || current.status().equals("RESOLVED")) {
            throw new ReviewException("There is no newer version to use.");
        }
        RecordRef replaced = conflicts.useIncoming(conflictId(current.key()));
        setStatus(id, "RESOLVED");
        log(id, user, "REPLACED", note);
        boolean unlinked = endLinksThatNoLongerHold(replaced, user);
        if (unlinked) {
            log(id, user, "UNLINKED", "The new version does not fit the other records that it was linked to by hand.");
        }
        jobs.requestReconciliation();
        return unlinked;
    }

    private boolean endLinksThatNoLongerHold(RecordRef changed, String user) {
        return endThoseThatNoLongerHold(jdbc.sql("select leg, link_id from manual_link_records where active and record_kind = ? and record_id = ?")
                .params(changed.kind().name(), changed.id())
                .query((rs, i) -> new Match(Leg.valueOf(rs.getString(1)), rs.getLong(2))).list(), user);
    }

    /** After records were taken away. */
    void endDecisionsWithoutRecords(String user) {
        endThoseThatNoLongerHold(jdbc.sql("select leg, id from manual_links where removed_at is null")
                .query((rs, i) -> new Match(Leg.valueOf(rs.getString(1)), rs.getLong(2))).list(), user);
        String exists = """
                exists (select from sales where %1$s_kind = 'SALE' and id = %1$s_id)
                or exists (select from processor_entries where %1$s_kind = 'ENTRY' and id = %1$s_id)
                or exists (select from payouts where %1$s_kind = 'PAYOUT' and id = %1$s_id)
                or exists (select from bank_lines where %1$s_kind = 'BANK_LINE' and id = %1$s_id)""";
        jdbc.sql("delete from separations where not (" + exists.formatted("first") + ") or not (" + exists.formatted("second") + ")").update();
    }

    private boolean endThoseThatNoLongerHold(List<Match> links, String user) {
        List<Match> broken = links.stream().filter(link -> {
            List<RecordRef> linked = recordsOf(link.linkId());
            List<RecordView> left = records.find(linked);
            return left.size() < linked.size() || obstacle(link.leg(), left).isPresent();
        }).toList();
        broken.forEach(link -> removeLink(link.linkId(), user));
        return !broken.isEmpty();
    }

    private List<RecordRef> recordsOf(long linkId) {
        return jdbc.sql("select record_kind, record_id from manual_link_records where link_id = ?").param(linkId)
                .query((rs, i) -> new RecordRef(RecordKind.valueOf(rs.getString(1)), rs.getLong(2))).list();
    }

    private void removeLink(long linkId, String user) {
        jdbc.sql("update manual_links set removed_by = ?, removed_at = now() where id = ?").params(user, linkId).update();
        jdbc.sql("update manual_link_records set active = false where link_id = ?").param(linkId).update();
    }

    /** Why these records cannot settle each other, if that is so. */
    private static Optional<String> obstacle(Leg leg, List<RecordView> views) {
        if (views.stream().anyMatch(view -> !view.canLinkOn(leg))) {
            return Optional.of("The chosen records belong to different parts of the reconciliation.");
        }
        if (views.stream().map(view -> view.sideOn(leg)).distinct().count() < 2) {
            return Optional.of(leg == Leg.SALES ? "Choose at least one sale and one charge." : "Choose at least one payout and one bank line.");
        }
        if (views.stream().map(view -> view.amount().currency()).distinct().count() > 1) {
            return Optional.of("The chosen records are in different currencies, so they cannot settle each other.");
        }
        return Optional.empty();
    }

    /** Says that these records belong together. Any difference in their amounts stays visible as a discrepancy. */
    @Transactional
    public void link(long discrepancyId, Leg leg, Collection<RecordRef> chosen, String note, String user) {
        requireNote(note);
        lock.share();
        Set<RecordRef> refs = new TreeSet<>(chosen);
        List<RecordView> views = records.find(refs);
        if (views.size() != refs.size()) {
            throw new ReviewException("One of the chosen records no longer exists.");
        }
        obstacle(leg, views).ifPresent(reason -> {
            throw new ReviewException(reason);
        });
        long linkId = createLink(leg, false, note, user);
        try {
            for (RecordRef ref : refs) {
                jdbc.sql("insert into manual_link_records (link_id, leg, record_kind, record_id) values (?, ?, ?, ?)")
                        .params(linkId, leg.name(), ref.kind().name(), ref.id()).update();
            }
        } catch (DuplicateKeyException e) {
            throw alreadyLinked(e);
        }
        log(discrepancyId, user, "LINKED", note);
        jobs.requestReconciliation();
    }

    /**
     * Settles an ambiguity whose two sides add up to the same amount. Nothing is missing then, although nobody can
     * say which record belongs to which.
     *
     * @param seen fingerprint of the facts the person was looking at
     */
    @Transactional
    public void settleAsGroup(long id, String seen, String note, String user) {
        requireNote(note);
        lock.share();
        Current current = lock(id);
        if (!current.status().equals("OPEN") || !current.fingerprint().equals(seen)) {
            throw new ReviewException("The records changed while you were looking at them. Check the new figures and decide again.");
        }
        boolean equal = jdbc.sql("""
                        select coalesce(expected_minor = actual_minor and expected_currency = actual_currency, false)
                        from discrepancies where id = ?""")
                .param(id).query(Boolean.class).single();
        if (!canSettleAsGroup(current.type()) || !equal) {
            throw new ReviewException("Only records that add up to the same amount on both sides can be settled as a group.");
        }
        Leg leg = Leg.valueOf(jdbc.sql("select leg from discrepancies where id = ?").param(id).query(String.class).single());
        long linkId = createLink(leg, true, note, user);
        try {
            jdbc.sql("""
                            insert into manual_link_records (link_id, leg, record_kind, record_id)
                            select ?, ?, record_kind, record_id from discrepancy_records where discrepancy_id = ?""")
                    .params(linkId, leg.name(), id).update();
        } catch (DuplicateKeyException e) {
            throw alreadyLinked(e);
        }
        log(id, user, "SETTLED AS A GROUP", note);
        jobs.requestReconciliation();
    }

    private static ReviewException alreadyLinked(DuplicateKeyException e) {
        return new ReviewException("One of the chosen records is already linked by hand. Remove that link first.", e);
    }

    static boolean canSettleAsGroup(DiscrepancyType type) {
        return type == DiscrepancyType.AMBIGUOUS_CHARGE || type == DiscrepancyType.AMBIGUOUS_DEPOSIT;
    }

    private long createLink(Leg leg, boolean asGroup, String note, String user) {
        return jdbc.sql("insert into manual_links (leg, as_group, note, created_by) values (?, ?, ?, ?) returning id")
                .params(leg.name(), asGroup, note.strip(), user).query(Long.class).single();
    }

    /** Undoes a match. A link made by hand is removed; an automatic match is forbidden from now on. */
    @Transactional
    public void breakMatch(long groupId, String note, String user) {
        requireNote(note);
        lock.share();
        Match match = jdbc.sql("select leg, manual_link_id from match_groups where id = ?").param(groupId)
                .query((rs, i) -> new Match(Leg.valueOf(rs.getString(1)), rs.getObject(2, Long.class))).optional()
                .orElseThrow(() -> new ReviewException("This match no longer exists."));
        if (match.linkId() != null) {
            removeLink(match.linkId(), user);
        } else {
            separate(groupId, match.leg(), note, user);
        }
        jobs.requestReconciliation();
    }

    private void separate(long groupId, Leg leg, String note, String user) {
        var bySide = records.ofGroup(groupId).stream().collect(Collectors.groupingBy(view -> view.sideOn(leg)));
        if (bySide.size() < 2) {
            throw new ReviewException("There is nothing to separate here.");
        }
        for (RecordView owed : bySide.get(Side.EXPECTED)) {
            for (RecordView arrived : bySide.get(Side.ACTUAL)) {
                Separation pair = new Separation(owed.ref(), arrived.ref());
                jdbc.sql("""
                                insert into separations (first_kind, first_id, second_kind, second_id, note, created_by)
                                values (?, ?, ?, ?, ?, ?) on conflict do nothing""")
                        .params(pair.first().kind().name(), pair.first().id(), pair.second().kind().name(), pair.second().id(),
                                note.strip(), user).update();
            }
        }
    }

    private Current lock(long id) {
        return jdbc.sql("select type, status, fingerprint, natural_key from discrepancies where id = ? for update").param(id)
                .query((rs, i) -> new Current(DiscrepancyType.valueOf(rs.getString("type")), rs.getString("status"),
                        rs.getString("fingerprint"), rs.getString("natural_key"))).optional()
                .orElseThrow(() -> new ReviewException("There is no discrepancy " + id + "."));
    }

    private void setStatus(long id, String status) {
        jdbc.sql("update discrepancies set status = ? where id = ?").params(status, id).update();
    }

    private void log(long id, String user, String action, String note) {
        jdbc.sql("insert into review_events (discrepancy_id, actor, action, note) values (?, ?, ?, ?)")
                .params(id, user, action, note.strip()).update();
    }

    private static void requireNote(String note) {
        if (note == null || note.isBlank()) {
            throw new ReviewException("Write a short note, so that others can see why.");
        }
        if (note.length() > 1_000) {
            throw new ReviewException("The note is longer than 1,000 characters.");
        }
    }

    /** The conflict that a discrepancy of type {@link DiscrepancyType#CONFLICTING_RECORD} is about. */
    static long conflictId(String naturalKey) {
        return Long.parseLong(naturalKey.substring(naturalKey.lastIndexOf(':') + 1));
    }

    /** Whether linking records by hand can settle this type. */
    static boolean canLink(DiscrepancyType type) {
        return switch (type) {
            case SALE_NOT_CHARGED, CHARGE_WITHOUT_SALE, PARTIAL_PAYMENT, OVERCHARGED, DUPLICATE_CHARGE, AMBIGUOUS_CHARGE,
                 MISSING_DEPOSIT, UNEXPECTED_DEPOSIT, SHORT_DEPOSIT, OVER_DEPOSIT, DUPLICATE_DEPOSIT, NOT_PAID_OUT,
                 AMBIGUOUS_DEPOSIT -> true;
            case OVER_REFUNDED, RETURN_WITHOUT_CHARGE, ENTRY_INCONSISTENT, DEPOSIT_TIMING, PAYOUT_COMPOSITION,
                 CURRENCY_MISMATCH, CONFLICTING_RECORD -> false;
        };
    }
}
