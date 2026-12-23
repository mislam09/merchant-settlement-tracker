package io.github.mislam09.settlement.imports;

import java.util.List;
import java.util.Set;

/**
 * @param rows           values in the order of the target table's columns, with the external id first
 * @param ignoredColumns names of columns that stand for no known field
 * @param payoutIds      whether the file has a column for the payout id
 */
record ParsedFile(String charset, List<ParsedRow> rows, List<Note> notes, List<String> ignoredColumns, boolean payoutIds) {

    /** The same file without rows about other records. */
    ParsedFile only(Set<String> externalIds) {
        return new ParsedFile(charset, rows.stream().filter(row -> externalIds.contains(row.externalId())).toList(), notes, ignoredColumns, payoutIds);
    }

    record ParsedRow(int line, List<String> values) {

        String externalId() {
            return values.getFirst();
        }
    }

    record Note(int line, Outcome outcome, String message, String raw) {
    }

    enum Outcome {
        REJECTED, CONFLICT, REPEATED, SKIPPED
    }
}
