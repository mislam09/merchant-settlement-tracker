package io.github.mislam09.settlement.imports;

import java.util.List;

/**
 * @param rows           values in the order of the target table's columns, with the external id first
 * @param ignoredColumns names of columns that stand for no known field
 * @param payoutIds      whether the file has a column for the payout id
 */
record ParsedFile(String charset, List<ParsedRow> rows, List<Note> notes, List<String> ignoredColumns, boolean payoutIds) {

    record ParsedRow(int line, List<String> values) {
    }

    record Note(int line, Outcome outcome, String message, String raw) {
    }

    enum Outcome {
        REJECTED, CONFLICT, REPEATED, SKIPPED
    }
}
