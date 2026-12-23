package io.github.mislam09.settlement.imports;

/** The file as a whole cannot be imported, and trying again will not help. The message is shown to the user. */
class FileProblem extends RuntimeException {

    FileProblem(String message) {
        super(message);
    }
}
