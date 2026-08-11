package dev.lavra.shared.messaging;

/**
 * A message that will fail the same way on every delivery: an episode that does
 * not exist, a duration that cannot be debited, a payload that says something
 * impossible.
 *
 * <p>Exists to separate the two failures that look alike from inside a handler.
 * Postgres being down is worth another attempt; an {@code episodeId} nobody ever
 * created is not, and reattempting it four more times only delays the moment a
 * human sees it. Throwing this is how a handler says "dead-letter me now"
 * without knowing what a broker is.
 *
 * <p>The {@link #reason()} is short and stable — it becomes the dead-letter
 * reason on the message, which is what an operator reads first.
 */
public class EventRejectedException extends RuntimeException {

    private final String reason;

    public EventRejectedException(String reason, String description) {
        super(description);
        this.reason = reason;
    }

    /** Short, stable code for the dead-letter reason (e.g. {@code UNKNOWN_EPISODE}). */
    public String reason() {
        return reason;
    }
}
