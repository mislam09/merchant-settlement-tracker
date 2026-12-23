package io.github.mislam09.settlement.review;

/** A decision that cannot be carried out. The message is shown to the person who made it. */
public class ReviewException extends RuntimeException {

    ReviewException(String message) {
        super(message);
    }

    ReviewException(String message, Throwable cause) {
        super(message, cause);
    }
}
