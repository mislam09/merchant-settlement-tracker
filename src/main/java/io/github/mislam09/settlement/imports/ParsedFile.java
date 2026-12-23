package io.github.mislam09.settlement.imports;

import java.util.List;

/** @param rows values in the order of the target table's columns, with the external id first */
record ParsedFile(String charset, List<ParsedRow> rows, List<Note> notes) {

    record ParsedRow(int line, List<String> values) {
    }

    record Note(int line, Outcome outcome, String message, String raw) {
    }

    enum Outcome {
        REJECTED, CONFLICT, REPEATED, SKIPPED
    }
}
