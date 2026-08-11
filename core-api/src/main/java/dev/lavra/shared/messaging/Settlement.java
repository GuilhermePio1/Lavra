package dev.lavra.shared.messaging;

/**
 * What should happen to a message once the dispatcher is done with it — the
 * settlement table of spec 0005, as a value.
 *
 * <p>A verdict rather than an action so that deciding is separable from doing:
 * the decision is a pure function of the message and is unit-tested without a
 * broker; applying it is three lines in the adapter that owns the SDK.
 *
 * @param disposition what to do
 * @param reason      short, stable code for a dead letter; null otherwise
 * @param description human-readable detail for the operator; null otherwise
 */
public record Settlement(Disposition disposition, String reason, String description) {

    public enum Disposition {

        /** Done with it. Includes the message that turned out to have nothing to do. */
        COMPLETE,

        /** Might work later. Back on the queue; the broker dead-letters it when deliveries run out. */
        ABANDON,

        /** Will never work. Off the queue now, with a reason a human can read. */
        DEAD_LETTER
    }

    public static Settlement complete() {
        return new Settlement(Disposition.COMPLETE, null, null);
    }

    public static Settlement abandon() {
        return new Settlement(Disposition.ABANDON, null, null);
    }

    public static Settlement deadLetter(String reason, String description) {
        return new Settlement(Disposition.DEAD_LETTER, reason, description);
    }

    public boolean isDeadLetter() {
        return disposition == Disposition.DEAD_LETTER;
    }
}
